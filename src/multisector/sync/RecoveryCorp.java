package multisector.sync;

import com.fs.starfarer.api.EveryFrameScript;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.BaseCampaignEventListener;
import com.fs.starfarer.api.campaign.BattleAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.CargoStackAPI;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.combat.ShipVariantAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.fleet.FleetMemberType;
import com.fs.starfarer.api.impl.campaign.DModManager;
import com.fs.starfarer.api.impl.campaign.ids.Commodities;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.impl.campaign.ids.Submarkets;
import com.fs.starfarer.api.impl.campaign.intel.bar.PortsideBarData;
import com.fs.starfarer.api.impl.campaign.intel.bar.PortsideBarEvent;
import com.fs.starfarer.api.util.Misc;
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
 *     and all the cargo (but crew, and mission items, which you keep) go into
 *     the company's hold. Each ship comes back with one more d-mod, of the
 *     kind a destroyed ship gets.</li>
 * <li>While the hold has anything, the company's agent is at every bar
 *     ({@link RecoveryCorpBarEvent}). Ask for their services, and from then
 *     on every market you dock at has a "Recovery Corp" tab
 *     ({@link RecoveryCorpSubmarket}) in its trade and fleet screens: the
 *     hold's cargo and ships, at their worth plus a 50% service fee, buy
 *     only.</li>
 * </ul>
 *
 * The hold is one cargo (with its ships as the cargo's mothballed ships), kept
 * in the save's persistent data with the "hired" flag: game types only, so
 * nothing of ours is written into the save. The bar event and the tab are put
 * back each session and taken out before every save.
 */
public final class RecoveryCorp extends BaseCampaignEventListener implements EveryFrameScript {

    private static final Logger log = Global.getLogger(RecoveryCorp.class);
    static final String SUBMARKET = "multisector_recovery";
    static final float FEE = 0.5f;
    private static final String HOLD_KEY = "multisector_recovery_hold";
    private static final String HIRED_KEY = "multisector_recovery_hired";

    /** Ships lost in the battle that just wiped out our fleet, for the respawn to hand over. */
    private static final List<FleetMemberAPI> justLost = new ArrayList<FleetMemberAPI>();
    private static RecoveryCorpBarEvent barEvent;
    /** The market we added the tab to (docked there now). */
    private static MarketAPI tabAt;

    public RecoveryCorp() {
        super(false);
    }

    /** A save loaded: nothing pending from the last world, no tab left anywhere. */
    public static void forget() {
        justLost.clear();
        barEvent = null;
        tabAt = null;
        try {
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

    static boolean hired() {
        return Boolean.TRUE.equals(Global.getSector().getPersistentData().get(HIRED_KEY));
    }

    static void hire() {
        Global.getSector().getPersistentData().put(HIRED_KEY, Boolean.TRUE);
        log.info("[MultiSector] hired the Recovery Corp");
    }

    /**
     * The respawn: the wrecked fleet's cargo (but crew and mission items) and
     * the ships lost in its last battle go into the hold. Returns whether
     * anything did.
     */
    static boolean takeIn(CampaignFleetAPI wreck) {
        CargoAPI h = hold();
        boolean any = false;
        if (wreck != null) {
            for (CargoStackAPI st : wreck.getCargo().getStacksCopy()) {
                if (st.isNull() || st.getSize() <= 0) continue;
                if (st.isCommodityStack() && Commodities.CREW.equals(st.getCommodityId())) continue;
                if (isMissionItem(st)) continue; // the respawn keeps those
                h.addItems(st.getType(), st.getData(), st.getSize());
                any = true;
            }
        }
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

    @Override
    public void reportPlayerOpenedMarket(MarketAPI market) {
        try {
            if (market == null || !hired() || holdEmpty() || !hasShops(market)) return;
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
        if (barEvent != null) return;
        PortsideBarData bar = PortsideBarData.getInstance();
        if (bar == null) return;
        for (PortsideBarEvent e : new ArrayList<PortsideBarEvent>(bar.getEvents())) {
            if (e instanceof RecoveryCorpBarEvent) bar.removeEvent(e);
        }
        barEvent = new RecoveryCorpBarEvent();
        bar.addEvent(barEvent);
    }

    public boolean isDone() {
        return false;
    }

    public boolean runWhilePaused() {
        return true;
    }
}
