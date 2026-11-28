package multisector.sync;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.CargoStackAPI;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.InteractionDialogPlugin;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.OptionPanelAPI;
import com.fs.starfarer.api.campaign.PlanetAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.StarSystemAPI;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.characters.OfficerDataAPI;
import com.fs.starfarer.api.combat.EngagementResultAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.fleet.FleetMemberType;
import com.fs.starfarer.api.impl.campaign.ids.Abilities;
import com.fs.starfarer.api.impl.campaign.ids.Commodities;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.util.Misc;
import multisector.net.FleetState;
import multisector.net.Session;
import org.apache.log4j.Logger;
import org.lwjgl.util.vector.Vector2f;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Losing every ship in a multiplayer world. The game asks campaign plugins
 * for a respawn dialog (pickRespawnPlugin) once, when the fleet is gone,
 * before falling back to its own "picked up by a salvage fleet" (a lone Kite
 * in Extended mode). Ours gives a new start (a Hound and a Kite, their
 * skeleton crews, 100 supplies and 100 fuel; credits, officers and mission
 * items kept). The lost ships and the rest of the cargo go to the
 * {@link RecoveryCorp}, to buy back. You choose where it starts:
 *
 * <ul>
 * <li>the system of the closest other player (at a friendly port there, or
 *     next to them; a player in hyperspace counts as being in the nearest
 *     system);</li>
 * <li>the closest system of a faction you pick (at its nearest port; only
 *     factions not hostile to you);</li>
 * <li>your closest colony.</li>
 * </ul>
 *
 * "Closest" is measured from where you went down. The respawn is done the
 * way the game's own is: the wrecked fleet is dropped and a fresh one placed
 * straight into the chosen spot (no jump, which left the old fleet stuck
 * mid-transition). It's offered in any world we joined, even while we're
 * reconnecting to the host; the player option turns on once another player's
 * fleet is known.
 *
 * Nothing else needs syncing: other games see the new ships and position
 * through the normal fleet updates.
 */
final class Respawn implements InteractionDialogPlugin {

    private static final Logger log = Global.getLogger(Respawn.class);
    /** One Hound (the flagship) and one Kite: each the first of its variants this game has. */
    private static final String[][] START_SHIPS = {{"hound_Standard", "hound_Starting"}, {"kite_Standard", "kite_Starting"}};
    private static final float START_SUPPLIES = 100f, START_FUEL = 100f;
    private static final String NO_RESPAWN_TAG = "do_not_respawn_player_in";
    private static final String PLAYER = "player", FACTIONS = "factions", COLONY = "colony", BACK = "back",
            FACTION_PREFIX = "faction:";
    private static final float REFRESH_SECONDS = 1f;
    private static long loggedAt = Long.MIN_VALUE / 2;

    private InteractionDialogAPI dialog;
    private boolean done;
    private boolean factionPage;
    private float sinceRefresh;
    /** What the main options were built from, to rebuild them when it changes. */
    private String shownKey;
    private boolean waitingSaid;
    /** Where we went down, in hyperspace coordinates: "closest" is from here. */
    private Vector2f origin = new Vector2f();

    /** A place to start again: a location, a point in it, and how to say it. */
    private static final class Spot {
        final LocationAPI loc;
        final Vector2f at;
        final String label;
        final float ly;

        Spot(LocationAPI loc, Vector2f at, String label, float ly) {
            this.loc = loc;
            this.at = at;
            this.label = label;
            this.ly = ly;
        }
    }

    /** In a multiplayer world (hosting, joined, or joined and reconnecting); otherwise the game's own respawn. */
    static boolean wanted() {
        Session s = Session.get();
        boolean others = false;
        for (Session.Player p : s.getPlayers()) if (p.id != s.getMyId()) others = true;
        boolean want = (s.isActive() && others) || SessionGuard.joinedWorld();
        long now = System.nanoTime();
        if (now - loggedAt < 10_000_000_000L) return want; // the game asks again every frame it can't open one
        loggedAt = now;
        log.info("[MultiSector] fleet lost: " + (want ? "our respawn" : "the game's respawn") + " (session "
                + s.getState() + ", others " + others + ", joined " + SessionGuard.joinedWorld() + ")");
        return want;
    }

    public void init(InteractionDialogAPI dialog) {
        this.dialog = dialog;
        CampaignFleetAPI old = Global.getSector().getPlayerFleet();
        if (old != null && old.getLocationInHyperspace() != null) origin = new Vector2f(old.getLocationInHyperspace());
        dialog.getTextPanel().addPara("Your fleet is scattered, and you yourself barely escape in the command pod.");
        dialog.getTextPanel().addPara("A passing salvage fleet picks you up, and offers to drop you off on its way. "
                + "Where do you start again?");
        mainMenu();
    }

    // ---- the choices ----

    private static float ly(Vector2f a, Vector2f b) {
        return Misc.getDistanceLY(a, b);
    }

    private static String lyText(float ly) {
        return ly < 0.1f ? "here" : String.format(Locale.ROOT, "%.1f ly", ly);
    }

    private static boolean usable(MarketAPI m) {
        if (m == null || m.isHidden() || m.getPrimaryEntity() == null) return false;
        LocationAPI loc = m.getContainingLocation();
        return loc != null && !loc.hasTag(NO_RESPAWN_TAG);
    }

    private static Spot atMarket(MarketAPI m, float ly) {
        SectorEntityToken e = m.getPrimaryEntity();
        Vector2f at = Misc.getPointAtRadius(e.getLocation(), e.getRadius() + 150f);
        return new Spot(e.getContainingLocation(), at, m.getName() + " (" + e.getContainingLocation().getName() + ")", ly);
    }

    /** The other players whose fleets we know, with where they are. */
    private static Map<Integer, FleetState> others() {
        Session s = Session.get();
        Map<Integer, FleetState> out = new HashMap<Integer, FleetState>();
        if (s.getState() != Session.State.CONNECTED && s.getState() != Session.State.HOSTING) return out;
        for (Session.Player p : s.getPlayers()) {
            if (p.id == s.getMyId()) continue;
            FleetState.Received r = s.getRemoteFleets().get(p.id);
            FleetState st = r == null ? null : r.state;
            if (st == null || FleetSync.findLocation(st.location) == null) continue;
            out.put(p.id, st);
        }
        return out;
    }

    /** The star system nearest a point in hyperspace. */
    private static StarSystemAPI nearestSystem(Vector2f hyper) {
        StarSystemAPI best = null;
        float bestD = Float.MAX_VALUE;
        for (StarSystemAPI sys : Global.getSector().getStarSystems()) {
            if (sys.hasTag(NO_RESPAWN_TAG) || sys.getLocation() == null) continue;
            float d = Misc.getDistance(hyper, sys.getLocation());
            if (d < bestD) {
                bestD = d;
                best = sys;
            }
        }
        return best;
    }

    /** The system of the closest other player: at a friendly port there, or next to them, or by its star. */
    private Spot closestPlayer() {
        Session s = Session.get();
        Spot best = null;
        for (Map.Entry<Integer, FleetState> e : others().entrySet()) {
            FleetState st = e.getValue();
            LocationAPI loc = FleetSync.findLocation(st.location);
            StarSystemAPI sys = loc instanceof StarSystemAPI ? (StarSystemAPI) loc
                    : loc != null && loc.isHyperspace() ? nearestSystem(new Vector2f(st.x, st.y)) : null;
            if (sys == null || sys.hasTag(NO_RESPAWN_TAG)) continue;
            float d = ly(origin, sys.getLocation());
            if (best != null && d >= best.ly) continue;
            String who = s.playerName(e.getKey());
            String label = sys.getName() + (sys == loc ? " (" + who + " is there)" : " (nearest to " + who + ")");
            MarketAPI port = null;
            float portD = Float.MAX_VALUE;
            Vector2f near = sys == loc ? new Vector2f(st.x, st.y) : new Vector2f();
            for (MarketAPI m : Global.getSector().getEconomy().getMarkets(sys)) {
                if (!usable(m) || !m.hasSpaceport() || hostile(m)) continue;
                float pd = Misc.getDistance(near, m.getPrimaryEntity().getLocation());
                if (pd < portD) {
                    portD = pd;
                    port = m;
                }
            }
            if (port != null) {
                Spot p = atMarket(port, d);
                best = new Spot(p.loc, p.at, label + ", at " + port.getName(), d);
            } else if (sys == loc) {
                best = new Spot(sys, new Vector2f(st.x + 250f, st.y + 250f), label, d);
            } else {
                PlanetAPI star = sys.getStar();
                Vector2f at = star != null ? Misc.getPointAtRadius(star.getLocation(), star.getRadius() + 1000f)
                        : new Vector2f(1000f, 0f);
                best = new Spot(sys, at, label, d);
            }
        }
        return best;
    }

    private static boolean hostile(MarketAPI m) {
        FactionAPI f = m.getFaction();
        return f != null && f.isHostileTo(Factions.PLAYER);
    }

    private static boolean ours(MarketAPI m) {
        return m.isPlayerOwned() || Factions.PLAYER.equals(m.getFactionId());
    }

    /** Our colony closest to where we went down. */
    private Spot closestColony() {
        MarketAPI best = null;
        float bestD = Float.MAX_VALUE;
        for (MarketAPI m : Global.getSector().getEconomy().getMarketsCopy()) {
            if (!usable(m) || !ours(m)) continue;
            float d = ly(origin, m.getLocationInHyperspace());
            if (d < bestD) {
                bestD = d;
                best = m;
            }
        }
        return best == null ? null : atMarket(best, bestD);
    }

    /** For each faction not hostile to us: its port closest to where we went down, nearest first. */
    private List<Map.Entry<FactionAPI, Spot>> factionPorts() {
        Map<FactionAPI, Spot> best = new HashMap<FactionAPI, Spot>();
        for (MarketAPI m : Global.getSector().getEconomy().getMarketsCopy()) {
            if (!usable(m) || !m.hasSpaceport() || ours(m) || hostile(m) || m.getFaction() == null) continue;
            float d = ly(origin, m.getLocationInHyperspace());
            Spot had = best.get(m.getFaction());
            if (had == null || d < had.ly) best.put(m.getFaction(), atMarket(m, d));
        }
        List<Map.Entry<FactionAPI, Spot>> out = new ArrayList<Map.Entry<FactionAPI, Spot>>(best.entrySet());
        Collections.sort(out, new Comparator<Map.Entry<FactionAPI, Spot>>() {
            public int compare(Map.Entry<FactionAPI, Spot> a, Map.Entry<FactionAPI, Spot> b) {
                return Float.compare(a.getValue().ly, b.getValue().ly);
            }
        });
        return out;
    }

    // ---- the dialog ----

    private void mainMenu() {
        factionPage = false;
        shownKey = null;
        refresh();
    }

    private void refresh() {
        if (done || factionPage) return;
        Session s = Session.get();
        boolean connected = s.getState() == Session.State.CONNECTED || s.getState() == Session.State.HOSTING;
        Spot player = closestPlayer();
        String key = connected + ":" + (player == null ? "" : player.label);
        if (key.equals(shownKey)) return;
        shownKey = key;
        if (!connected && !waitingSaid) {
            waitingSaid = true;
            dialog.getTextPanel().addPara("You're out of touch with the host for now. The other players' systems "
                    + "can be chosen once you're back in contact.");
        }
        Spot colony = closestColony();
        boolean anyFaction = !factionPorts().isEmpty();

        OptionPanelAPI op = dialog.getOptionPanel();
        op.clearOptions();
        if (player != null) {
            op.addOption("The closest player's system: " + player.label + ", " + lyText(player.ly), PLAYER);
        } else {
            op.addOption("The closest player's system", PLAYER);
            op.setEnabled(PLAYER, false);
            op.setTooltip(PLAYER, connected ? "No other player's fleet is known yet." : "Not in contact with the host.");
        }
        op.addOption("The closest system of a faction you choose...", FACTIONS);
        if (!anyFaction) {
            op.setEnabled(FACTIONS, false);
            op.setTooltip(FACTIONS, "No faction that isn't hostile to you has a port.");
        }
        if (colony != null) {
            op.addOption("Your closest colony: " + colony.label + ", " + lyText(colony.ly), COLONY);
        } else {
            op.addOption("Your closest colony", COLONY);
            op.setEnabled(COLONY, false);
            op.setTooltip(COLONY, "You have no colonies.");
        }
        if (player == null && colony == null && !anyFaction) {
            op.addOption("Stay where you went down", "here"); // nowhere else to go
        }
    }

    private void factionMenu() {
        factionPage = true;
        OptionPanelAPI op = dialog.getOptionPanel();
        op.clearOptions();
        for (Map.Entry<FactionAPI, Spot> e : factionPorts()) {
            Spot sp = e.getValue();
            String id = FACTION_PREFIX + e.getKey().getId();
            op.addOption(e.getKey().getDisplayName() + ": " + sp.label + ", " + lyText(sp.ly), id);
        }
        op.addOption("Back", BACK);
        dialog.setOptionOnEscape("Back", BACK);
    }

    public void optionSelected(String optionText, Object optionData) {
        if (done) return;
        String id = String.valueOf(optionData);
        if (FACTIONS.equals(id)) {
            factionMenu();
            return;
        }
        if (BACK.equals(id)) {
            mainMenu();
            return;
        }
        Spot spot = null;
        if (PLAYER.equals(id)) {
            spot = closestPlayer();
        } else if (COLONY.equals(id)) {
            spot = closestColony();
        } else if (id.startsWith(FACTION_PREFIX)) {
            String fid = id.substring(FACTION_PREFIX.length());
            for (Map.Entry<FactionAPI, Spot> e : factionPorts()) {
                if (e.getKey().getId().equals(fid)) spot = e.getValue();
            }
        }
        CampaignFleetAPI old = Global.getSector().getPlayerFleet();
        if (spot == null) {
            if (!"here".equals(id)) {
                // Gone since the menu was shown (a player left, a port changed hands): choose again.
                dialog.getTextPanel().addPara("That's no longer possible. Choose again.");
                mainMenu();
                return;
            }
            LocationAPI loc = old != null && old.getContainingLocation() != null
                    ? old.getContainingLocation() : Global.getSector().getHyperspace();
            Vector2f at = old != null ? new Vector2f(old.getLocation()) : new Vector2f();
            spot = new Spot(loc, at, loc.getName(), 0f);
        }
        done = true;
        try {
            newFleet(old, spot.loc, spot.at);
            String text = "The salvage fleet drops you off: " + spot.label + ".";
            Session.get().notice(text);
            log.info("[MultiSector] respawned in " + spot.loc.getName() + ": " + spot.label);
        } catch (RuntimeException e) {
            log.warn("[MultiSector] respawn failed", e);
        }
        dialog.dismiss();
    }

    /**
     * What the game does after losing everything, with our ships: the wrecked
     * fleet is removed and a fresh one (two starting ships, crew, supplies,
     * fuel; the old one's credits, officers and mission items) is placed at
     * {@code at} in {@code loc} and becomes the player's fleet.
     */
    private static void newFleet(CampaignFleetAPI old, LocationAPI loc, Vector2f at) {
        SectorAPI sector = Global.getSector();
        String name = old == null || old.getName() == null ? "Your fleet" : old.getName();
        CampaignFleetAPI fleet = Global.getFactory().createEmptyFleet(Factions.PLAYER, name, false);
        boolean transponder = old == null || old.isTransponderOn();

        List<FleetMemberAPI> added = new ArrayList<FleetMemberAPI>();
        for (String[] tries : START_SHIPS) {
            for (String v : tries) {
                if (!Global.getSettings().doesVariantExist(v)) continue;
                FleetMemberAPI m = Global.getFactory().createFleetMember(FleetMemberType.SHIP, v);
                fleet.getFleetData().addFleetMember(m);
                added.add(m);
                break;
            }
        }
        if (added.isEmpty()) {
            FleetMemberAPI m = Global.getFactory().createFleetMember(FleetMemberType.SHIP, "kite_original_Stock");
            fleet.getFleetData().addFleetMember(m);
            added.add(m);
        }
        fleet.getFleetData().setFlagship(added.get(0));

        CargoAPI cargo = fleet.getCargo();
        if (old != null) {
            cargo.getCredits().set(old.getCargo().getCredits().get());
            // Mission items stay with you; the rest of the cargo and the lost ships go to the Recovery Corp.
            for (CargoStackAPI st : old.getCargo().getStacksCopy()) {
                if (RecoveryCorp.isMissionItem(st) && !st.isNull() && st.getSize() > 0) {
                    cargo.addItems(st.getType(), st.getData(), st.getSize());
                }
            }
            for (OfficerDataAPI o : old.getFleetData().getOfficersCopy()) fleet.getFleetData().addOfficer(o);
        }
        try {
            if (RecoveryCorp.takeIn(old)) {
                Session.get().notice("A salvage outfit, the Recovery Corp, pulled your lost ships and cargo out of "
                        + "the wreck. Their agent is at any bar.");
            }
        } catch (RuntimeException e) {
            log.warn("[MultiSector] Recovery Corp hand-over failed", e);
        }
        // Enough crew to keep the ships running (their skeleton crews), and a fixed stock of supplies and fuel.
        float crew = 0f;
        for (FleetMemberAPI m : added) crew += m.getMinCrew();
        cargo.addCommodity(Commodities.CREW, (float) Math.ceil(crew));
        cargo.addCommodity(Commodities.SUPPLIES, START_SUPPLIES);
        cargo.addCommodity(Commodities.FUEL, START_FUEL);

        // Out with the wreck, in with the new fleet, as the game's own respawn does.
        if (old != null && old.getContainingLocation() != null) old.getContainingLocation().removeEntity(old);
        if (sector.getCurrentLocation() != loc) sector.setCurrentLocation(loc);
        loc.spawnFleet(loc.createToken(at.x, at.y), 0f, 0f, fleet);
        sector.setPlayerFleet(fleet); // the commander captains the flagship
        sector.setLastPlayerBattleTimestamp(Long.MIN_VALUE);
        sector.setLastPlayerBattleWon(false);

        fleet.getFleetData().setSyncNeeded();
        fleet.getFleetData().syncIfNeeded();
        for (FleetMemberAPI m : fleet.getFleetData().getMembersListCopy()) {
            m.getRepairTracker().setCR(m.getRepairTracker().getMaxCR());
        }
        for (String id : sector.getCharacterData().getAbilities()) fleet.addAbility(id);
        if (transponder && fleet.getAbility(Abilities.TRANSPONDER) != null) {
            fleet.getAbility(Abilities.TRANSPONDER).activate();
        }
        fleet.setNoEngaging(5f);
        fleet.forceSync();
        if (sector.getCampaignUI() != null) sector.getCampaignUI().resetViewOffset();
    }

    public void optionMousedOver(String optionText, Object optionData) {
    }

    public void advance(float amount) {
        // Runs while the dialog is open: the player option follows reconnects and fleets coming into view.
        sinceRefresh += Math.max(amount, 0.016f);
        if (sinceRefresh < REFRESH_SECONDS) return;
        sinceRefresh = 0f;
        try {
            refresh();
        } catch (RuntimeException e) {
            log.warn("[MultiSector] respawn options", e);
        }
    }

    public void backFromEngagement(EngagementResultAPI battleResult) {
    }

    public Object getContext() {
        return null;
    }

    public Map<String, MemoryAPI> getMemoryMap() {
        return null;
    }
}
