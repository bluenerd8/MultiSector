package multisector.sync;

import com.fs.starfarer.api.EveryFrameScript;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.BaseCampaignEventListener;
import com.fs.starfarer.api.campaign.BattleAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.CargoStackAPI;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.combat.ShipVariantAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.fleet.FleetMemberType;
import com.fs.starfarer.api.impl.campaign.DModManager;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.impl.campaign.ids.Submarkets;
import com.fs.starfarer.api.impl.campaign.intel.bar.PortsideBarData;
import com.fs.starfarer.api.impl.campaign.intel.bar.PortsideBarEvent;
import com.fs.starfarer.api.util.Misc;
import multisector.net.Session;
import org.apache.log4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * The Recovery Corp: a shady salvage outfit that pulls what's left of a
 * wiped-out fleet out of the wreck and sells it back.
 *
 * <ul>
 * <li>Losing every ship (our {@link Respawn}): the ships lost in that battle
 *     and all the cargo it had going in (crew too; but mission items, which you keep) go into
 *     the company's hold. Each ship comes back with one more d-mod, of the
 *     kind a destroyed ship gets.</li>
 * <li>While the hold has anything, the company's agent is at every bar
 *     ({@link RecoveryCorpBarEvent}). Ask for their services, and that port's
 *     market has a "Recovery Corp" tab ({@link RecoveryCorpSubmarket}) in its
 *     trade and fleet screens: the hold's cargo and ships, at their worth
 *     plus a 50% service fee, buy only. It's not for good: the offer ends
 *     when you leave that planet or after {@link #SERVICE_DAYS} days,
 *     whichever comes first, and then it's back to a bar for another.</li>
 * </ul>
 *
 * The hold is one cargo (with its ships as the cargo's mothballed ships), kept
 * in the save's persistent data with the service's market and start: game types only, so
 * nothing of ours is written into the save. The bar event and the tab are put
 * back each session and taken out before every save.
 */
public final class RecoveryCorp extends BaseCampaignEventListener implements EveryFrameScript {

    private static final Logger log = Global.getLogger(RecoveryCorp.class);
    static final String SUBMARKET = "multisector_recovery";
    static final float FEE = 0.5f;
    private static final String HOLD_KEY = "multisector_recovery_hold";
    /** The always-on flag of the first version, dropped on load. */
    private static final String OLD_HIRED_KEY = "multisector_recovery_hired";
    /** The service in hand: the market it's at, and when it started (clock timestamp). */
    private static final String HIRED_MARKET_KEY = "multisector_recovery_market";
    private static final String HIRED_SINCE_KEY = "multisector_recovery_since";
    /** How long the tab stays at that market. */
    static final float SERVICE_DAYS = 3f;
    /** Further than this from the market's planet or station (beyond its radius) is leaving it. */
    private static final float LEAVE_DISTANCE = 1000f;

    /** Ships lost in the battle that just wiped out our fleet, for the respawn to hand over. */
    private static final List<FleetMemberAPI> justLost = new ArrayList<FleetMemberAPI>();
    private static RecoveryCorpBarEvent barEvent;
    /** The market we added the tab to (docked there now). */
    private static MarketAPI tabAt;
    /** Our cargo as it was out of battle (refreshed every second), and the fleet it's from. */
    private static CargoAPI before;
    private static CampaignFleetAPI beforeOf;
    private static long beforeAt;
    private static final long BEFORE_NANOS = 1_000_000_000L;

    public RecoveryCorp() {
        super(false);
    }

    /** A save loaded: nothing pending from the last world, no tab left anywhere. */
    public static void forget() {
        justLost.clear();
        barEvent = null;
        tabAt = null;
        before = null;
        beforeOf = null;
        beforeAt = 0L;
        try {
            Global.getSector().getPersistentData().remove(OLD_HIRED_KEY);
            for (MarketAPI m : Global.getSector().getEconomy().getMarketsCopy()) {
                if (m.hasSubmarket(SUBMARKET)) m.removeSubmarket(SUBMARKET);
            }
        } catch (RuntimeException e) {
            log.warn("[MultiSector] couldn't clear Recovery Corp tabs", e);
        }
    }

    // ---- the hold ----

    static CargoAPI hold() {
        Map<String, Object> data = Global.getSector().getPersistentData();
        Object o = data.get(HOLD_KEY);
        if (o instanceof CargoAPI) return (CargoAPI) o;
        CargoAPI c = Global.getFactory().createCargo(true);
        c.initMothballedShips(Factions.PLAYER);
        data.put(HOLD_KEY, c);
        return c;
    }

    static boolean holdEmpty() {
        CargoAPI c = hold();
        boolean ships = c.getMothballedShips() != null && !c.getMothballedShips().getMembersListCopy().isEmpty();
        return !ships && c.isEmpty();
    }

    static int shipCount() {
        CargoAPI c = hold();
        return c.getMothballedShips() == null ? 0 : c.getMothballedShips().getMembersListCopy().size();
    }

    /** What the hold's cargo is worth at base prices (the service fee comes on top). */
    static float cargoWorth() {
        float worth = 0f;
        for (CargoStackAPI st : hold().getStacksCopy()) {
            if (!st.isNull()) worth += st.getBaseValuePerUnit() * st.getSize();
        }
        return worth;
    }

    /** The market the service is at right now, or null. */
    static MarketAPI hiredAt() {
        Object id = Global.getSector().getPersistentData().get(HIRED_MARKET_KEY);
        return id instanceof String ? Global.getSector().getEconomy().getMarket((String) id) : null;
    }

    static boolean hiredHere(MarketAPI m) {
        return m != null && m == hiredAt();
    }

    /** Days the service has left, or 0. */
    static float daysLeft() {
        Object since = Global.getSector().getPersistentData().get(HIRED_SINCE_KEY);
        if (!(since instanceof Long) || hiredAt() == null) return 0f;
        return Math.max(0f, SERVICE_DAYS - Global.getSector().getClock().getElapsedDaysSince((Long) since));
    }

    /**
     * Hired at this market (from its bar): the tab is there at once, until we
     * leave the planet or {@link #SERVICE_DAYS} pass, whichever comes first.
     */
    static void hire(MarketAPI m) {
        Map<String, Object> data = Global.getSector().getPersistentData();
        removeTab(); // hired somewhere else before: that one's over
        data.put(HIRED_MARKET_KEY, m.getId());
        data.put(HIRED_SINCE_KEY, Global.getSector().getClock().getTimestamp());
        if (hasShops(m) && !m.hasSubmarket(SUBMARKET)) m.addSubmarket(SUBMARKET);
        tabAt = m;
        log.info("[MultiSector] hired the Recovery Corp at " + m.getName());
    }

    /** The service ends: no more tab until their agent is found at a bar again. */
    private static void endService(String why) {
        MarketAPI m = hiredAt();
        Map<String, Object> data = Global.getSector().getPersistentData();
        data.remove(HIRED_MARKET_KEY);
        data.remove(HIRED_SINCE_KEY);
        removeTab();
        log.info("[MultiSector] Recovery Corp service ended: " + why);
        if (!holdEmpty()) {
            Session.get().notice("The Recovery Corp's offer" + (m == null ? "" : " at " + m.getName())
                    + " has ended (" + why + "). Find their agent at a bar to deal with them again.");
        }
    }

    /**
     * The respawn: the wrecked fleet's cargo from before the battle (all of it but mission items) and
     * the ships lost in its last battle go into the hold. Returns whether
     * anything did.
     */
    static boolean takeIn(CampaignFleetAPI wreck) {
        CargoAPI h = hold();
        boolean any = false;
        if (wreck != null) {
            // The game has already taken most of it: losing every ship loses all the fuel, supplies,
            // weapons and goods aboard (FleetEncounterContext.handleCargoLooting), and the crew died
            // with the ships. So it's the cargo as it was before the battle, plus anything the wreck
            // has more of.
            CargoAPI was = before != null && beforeOf == wreck ? before : null;
            CargoAPI now = wreck.getCargo();
            List<CargoStackAPI> stacks = new ArrayList<CargoStackAPI>();
            if (was != null) stacks.addAll(was.getStacksCopy());
            stacks.addAll(now.getStacksCopy());
            CargoAPI seen = Global.getFactory().createCargo(true);
            for (CargoStackAPI st : stacks) {
                if (st.isNull() || st.getSize() <= 0) continue;
                if (isMissionItem(st)) continue; // the respawn keeps those
                if (seen.getQuantity(st.getType(), st.getData()) > 0) continue;
                float n = now.getQuantity(st.getType(), st.getData());
                if (was != null) n = Math.max(n, was.getQuantity(st.getType(), st.getData()));
                if (n <= 0) continue;
                seen.addItems(st.getType(), st.getData(), 1);
                h.addItems(st.getType(), st.getData(), n);
                any = true;
            }
            log.info("[MultiSector] Recovery Corp: the wreck's cargo " + (was != null ? "from before the battle" : "as left (no copy from before the battle)"));
        }
        before = null;
        beforeOf = null;
        Random r = new Random();
        for (FleetMemberAPI lost : justLost) {
            try {
                FleetMemberAPI m = recovered(lost, r);
                if (m == null) continue;
                h.getMothballedShips().addFleetMember(m);
                any = true;
            } catch (RuntimeException e) {
                log.warn("[MultiSector] Recovery Corp couldn't take " + lost.getShipName(), e);
            }
        }
        log.info("[MultiSector] Recovery Corp took " + justLost.size() + " lost ships and the cargo; hold now "
                + shipCount() + " ships, cargo worth " + (int) cargoWorth());
        justLost.clear();
        return any;
    }

    static boolean isMissionItem(CargoStackAPI st) {
        return (st.isCommodityStack() && st.getResourceIfResource() != null
                && st.getResourceIfResource().hasTag("mission_item"))
                || (st.isSpecialStack() && st.getSpecialItemSpecIfSpecial() != null
                && st.getSpecialItemSpecIfSpecial().hasTag("mission_item"));
    }

    /** A copy of a lost ship as pulled from the wreck: its own loadout, one more d-mod, no captain. */
    private static FleetMemberAPI recovered(FleetMemberAPI lost, Random r) {
        if (lost == null || lost.isFighterWing() || lost.getVariant() == null) return null;
        ShipVariantAPI v = lost.getVariant().clone();
        DModManager.setDHull(v); // also makes it a refit variant, so the d-mod sticks
        DModManager.addDMods(v, true, 1, r);
        FleetMemberAPI m = Global.getFactory().createFleetMember(FleetMemberType.SHIP, v);
        m.setShipName(lost.getShipName());
        m.getStatus().repairFully();
        m.getRepairTracker().setCR(m.getRepairTracker().getMaxCR() * 0.5f);
        return m;
    }

    // ---- listening ----

    @Override
    public void reportBattleOccurred(CampaignFleetAPI primaryWinner, BattleAPI battle) {
        try {
            CampaignFleetAPI me = Global.getSector().getPlayerFleet();
            if (battle == null || !battle.isPlayerInvolved() || me == null || me.isValidPlayerFleet()) return;
            // Our fleet is gone: what it had at the start of this battle and doesn't now.
            justLost.clear();
            justLost.addAll(Misc.getSnapshotMembersLost(me));
            log.info("[MultiSector] fleet wiped out: " + justLost.size() + " ships lost");
        } catch (RuntimeException e) {
            log.warn("[MultiSector] couldn't note the lost ships", e);
        }
    }

    /** A dialog opened (a battle starts from one): our cargo as it is now, if we're not in a battle yet. */
    @Override
    public void reportShownInteractionDialog(InteractionDialogAPI dialog) {
        noteCargo(true);
    }

    /** Copies our cargo while we're out of battle, so a wipe-out can hand over what we had. */
    private static void noteCargo(boolean now) {
        try {
            long t = System.nanoTime();
            if (!now && t - beforeAt < BEFORE_NANOS) return;
            CampaignFleetAPI me = Global.getSector().getPlayerFleet();
            if (me == null || !me.isValidPlayerFleet() || me.getBattle() != null) return;
            beforeAt = t;
            before = me.getCargo().createCopy();
            beforeOf = me;
        } catch (RuntimeException e) {
            log.warn("[MultiSector] couldn't copy our cargo", e);
        }
    }

    @Override
    public void reportPlayerOpenedMarket(MarketAPI market) {
        try {
            if (market == null || !hiredHere(market) || holdEmpty() || !hasShops(market)) return;
            if (!market.hasSubmarket(SUBMARKET)) market.addSubmarket(SUBMARKET);
            tabAt = market;
        } catch (RuntimeException e) {
            log.warn("[MultiSector] couldn't open the Recovery Corp tab", e);
        }
    }

    @Override
    public void reportPlayerClosedMarket(MarketAPI market) {
        removeTab();
    }

    /** Markets with a trade screen of their own. */
    private static boolean hasShops(MarketAPI m) {
        if (m.isPlanetConditionMarketOnly()) return false;
        return m.hasSubmarket(Submarkets.SUBMARKET_OPEN) || m.hasSubmarket(Submarkets.SUBMARKET_BLACK)
                || m.hasSubmarket(Submarkets.GENERIC_MILITARY) || m.hasSubmarket(Submarkets.LOCAL_RESOURCES);
    }

    private static void removeTab() {
        MarketAPI m = tabAt;
        tabAt = null;
        if (m != null && m.hasSubmarket(SUBMARKET)) m.removeSubmarket(SUBMARKET);
    }

    /** Before a save: the bar event and the tab are ours, and never go into it. */
    public static void beforeSave() {
        removeTab();
        PortsideBarData bar = PortsideBarData.getInstance();
        if (bar != null && barEvent != null) bar.removeEvent(barEvent);
        barEvent = null; // put back next frame
    }

    // ---- every frame: the agent at the bars ----

    public void advance(float amount) {
        noteCargo(false);
        try {
            checkService();
        } catch (RuntimeException e) {
            log.warn("[MultiSector] Recovery Corp service check", e);
        }
        if (barEvent != null) return;
        PortsideBarData bar = PortsideBarData.getInstance();
        if (bar == null) return;
        for (PortsideBarEvent e : new ArrayList<PortsideBarEvent>(bar.getEvents())) {
            if (e instanceof RecoveryCorpBarEvent) bar.removeEvent(e);
        }
        barEvent = new RecoveryCorpBarEvent();
        bar.addEvent(barEvent);
    }

    /** The service ends when we leave its planet, or after {@link #SERVICE_DAYS}. */
    private static void checkService() {
        Map<String, Object> data = Global.getSector().getPersistentData();
        if (!data.containsKey(HIRED_MARKET_KEY)) return;
        MarketAPI m = hiredAt();
        SectorEntityToken at = m == null ? null : m.getPrimaryEntity();
        if (at == null) {
            endService("that port is gone");
            return;
        }
        if (daysLeft() <= 0f) {
            endService((int) SERVICE_DAYS + " days passed");
            return;
        }
        CampaignFleetAPI me = Global.getSector().getPlayerFleet();
        if (me == null) return;
        boolean away = me.getContainingLocation() != at.getContainingLocation()
                || Misc.getDistance(me.getLocation(), at.getLocation()) > at.getRadius() + LEAVE_DISTANCE;
        if (away) endService("you left " + at.getName());
    }

    public boolean isDone() {
        return false;
    }

    public boolean runWhilePaused() {
        return true;
    }
}
