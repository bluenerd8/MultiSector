package multisector.nex;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.impl.campaign.fleets.RouteManager;
import com.fs.starfarer.api.util.Misc;
import exerelin.campaign.CovertOpsManager;
import exerelin.campaign.SectorManager;
import exerelin.campaign.fleets.NexRouteManager;
import exerelin.campaign.intel.agents.AgentIntel;
import exerelin.campaign.intel.agents.CovertActionIntel;
import exerelin.campaign.intel.fleets.OffensiveFleetIntel;
import exerelin.utilities.NexUtilsFleet;
import org.lwjgl.util.vector.Vector2f;
import exerelin.utilities.NexConfig;
import org.apache.log4j.Logger;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Every use of Nexerelin's own classes, in one place. Only ever loaded
 * through {@link Nex}, and only when Nexerelin is enabled, so MultiSector
 * still loads without it.
 */
final class NexBridge {

    private static final Logger log = Global.getLogger(NexBridge.class);

    /** Nexerelin's own settings before we changed them: put back when we stop following the host. */
    private static boolean saved;
    private static boolean invasions, diplomacy, alliances, allianceOffers, agents, expeditions, strategicAI,
            colonyGrowth, satBomb, victory;

    private NexBridge() {
    }

    static com.fs.starfarer.api.impl.campaign.intel.FactionCommissionIntel newCommission(FactionAPI f) {
        return new exerelin.campaign.intel.Nex_FactionCommissionIntel(f);
    }

    /**
     * A friend's game, connected: Nexerelin's world decisions are the host's. Its planners here stand down
     * (invasions and raids, diplomacy and alliances, NPC agents, colony expeditions, the strategic AI, NPC
     * colony growth, victory); what's personal stays on (vengeance fleets, your own colonies' crises,
     * punitive expeditions against you, your followers' own moves). Off again: back as Nexerelin had them.
     */
    static void followHost(boolean on) {
        if (on && !saved) {
            invasions = NexConfig.enableInvasions;
            diplomacy = NexConfig.enableDiplomacy;
            alliances = NexConfig.enableAlliances;
            allianceOffers = NexConfig.npcAllianceOffers;
            agents = NexConfig.npcAgentActivity;
            expeditions = NexConfig.enableColonyExpeditions;
            strategicAI = NexConfig.enableStrategicAI;
            colonyGrowth = NexConfig.allowNPCColonyGrowth;
            satBomb = NexConfig.allowNPCSatBomb;
            victory = NexConfig.enableVictory;
            saved = true;
            NexConfig.enableInvasions = false;
            NexConfig.enableDiplomacy = false;
            NexConfig.enableAlliances = false;
            NexConfig.npcAllianceOffers = false;
            NexConfig.npcAgentActivity = false;
            NexConfig.enableColonyExpeditions = false;
            NexConfig.enableStrategicAI = false;
            NexConfig.allowNPCColonyGrowth = false;
            NexConfig.allowNPCSatBomb = false;
            NexConfig.enableVictory = false;
            log.info("[MultiSector] Nexerelin's world decisions are the host's while we're connected: invasions, raids,"
                    + " diplomacy, alliances, agents, colony expeditions, strategic AI and NPC growth stand down here");
        } else if (!on && saved) {
            NexConfig.enableInvasions = invasions;
            NexConfig.enableDiplomacy = diplomacy;
            NexConfig.enableAlliances = alliances;
            NexConfig.npcAllianceOffers = allianceOffers;
            NexConfig.npcAgentActivity = agents;
            NexConfig.enableColonyExpeditions = expeditions;
            NexConfig.enableStrategicAI = strategicAI;
            NexConfig.allowNPCColonyGrowth = colonyGrowth;
            NexConfig.allowNPCSatBomb = satBomb;
            NexConfig.enableVictory = victory;
            saved = false;
            log.info("[MultiSector] Nexerelin runs its own world here again");
        }
    }

    /** A market changes hands the way Nexerelin does it (its own bookkeeping, intel and side effects included). */
    static void transfer(MarketAPI m, FactionAPI to, FactionAPI from, boolean capture) {
        SectorManager.transferMarket(m, to, from, false, capture, null, 0f);
    }

    // ================================================================ war fleets (phase 2)

    /** Routes we made spawn (a friend is near), with the fleet's own no-despawn setting to put back. */
    private static final Map<RouteManager.RouteData, Boolean> forced =
            new java.util.IdentityHashMap<RouteManager.RouteData, Boolean>();
    private static boolean warnedPlain;

    private static boolean isWar(RouteManager.RouteData r) {
        return r != null && r.getSpawner() instanceof OffensiveFleetIntel;
    }

    /** Where a route is, in hyperspace: its fleet if it has one, else where the route says it is. */
    private static Vector2f at(RouteManager.RouteData r) {
        CampaignFleetAPI f = r.getActiveFleet();
        return f != null ? f.getLocationInHyperspace() : r.getInterpolatedHyperLocation();
    }

    private static float nearestLy(Vector2f p, List<Vector2f> players) {
        float best = Float.MAX_VALUE;
        for (Vector2f q : players) best = Math.min(best, Misc.getDistanceLY(p, q));
        return best;
    }

    /**
     * Host: a Nexerelin invasion, raid, sat bomb, base strike, colony expedition or defence fleet within
     * {@code nearLy} of a friend is made a real fleet now (Nexerelin's own force-spawn), as it would be near
     * the host, and kept from despawning while they're near. Beyond {@code farLy} of every friend it's
     * Nexerelin's again: it despawns the usual way once the host is far too.
     */
    static void forceNear(List<Vector2f> friends, float nearLy, float farLy) {
        RouteManager rm = RouteManager.getInstance();
        for (RouteManager.RouteData r : new ArrayList<RouteManager.RouteData>(rm.getRoutes())) {
            if (!isWar(r)) continue;
            if (!(r instanceof NexRouteManager.NexRouteData)) {
                if (!warnedPlain) {
                    warnedPlain = true;
                    log.warn("[MultiSector] the route manager isn't Nexerelin's (" + rm.getClass().getName()
                            + "): war fleets far from the host stay abstract until this save is loaded again");
                }
                continue;
            }
            NexRouteManager.NexRouteData nr = (NexRouteManager.NexRouteData) r;
            float ly = friends.isEmpty() ? Float.MAX_VALUE : nearestLy(at(r), friends);
            boolean ours = forced.containsKey(r);
            if (!ours && ly < nearLy && !nr.getForceSpawn()) {
                CampaignFleetAPI f = r.getActiveFleet();
                forced.put(r, f != null && f.isNoAutoDespawn());
                nr.setForceSpawn(true); // spawned on the route manager's next pass if it isn't yet
                nr.setDaysSinceSeenByPlayer(0f);
            } else if (ours && ly > farLy) {
                unforce(nr, forced.remove(r));
            } else if (ours) {
                nr.setDaysSinceSeenByPlayer(0f);
                CampaignFleetAPI f = r.getActiveFleet();
                if (f != null && !f.isNoAutoDespawn()) f.setNoAutoDespawn(true);
            }
        }
        // Routes that ended meanwhile.
        java.util.Set<RouteManager.RouteData> live = java.util.Collections.newSetFromMap(
                new java.util.IdentityHashMap<RouteManager.RouteData, Boolean>());
        live.addAll(rm.getRoutes());
        forced.keySet().retainAll(live);
    }

    private static void unforce(NexRouteManager.NexRouteData nr, Boolean noAutoDespawn) {
        nr.setForceSpawn(false);
        CampaignFleetAPI f = nr.getActiveFleet();
        if (f != null) f.setNoAutoDespawn(noAutoDespawn != null && noAutoDespawn);
    }

    /** Before a save, or the session ended: every route we forced is Nexerelin's again. */
    static void unforceAll() {
        for (Map.Entry<RouteManager.RouteData, Boolean> e : forced.entrySet()) {
            if (e.getKey() instanceof NexRouteManager.NexRouteData) {
                unforce((NexRouteManager.NexRouteData) e.getKey(), e.getValue());
            }
        }
        forced.clear();
    }

    /** Host: the war fleets that exist as fleets right now (spawned near a player), with ships. */
    static List<CampaignFleetAPI> warFleets() {
        List<CampaignFleetAPI> out = new ArrayList<CampaignFleetAPI>();
        for (RouteManager.RouteData r : RouteManager.getInstance().getRoutes()) {
            if (!isWar(r)) continue;
            CampaignFleetAPI f = r.getActiveFleet();
            if (f == null || !f.isAlive() || f.getContainingLocation() == null) continue;
            if (f.getFleetData() == null || f.getFleetData().getNumMembers() <= 0) continue;
            out.add(f);
        }
        return out;
    }

    /**
     * The route a fleet is out on, or null. Nexerelin's route manager keeps that map; only invasions also tag
     * the fleet itself ($nex_routeData), so raids, sat bombs and the rest are found through the map.
     */
    private static RouteManager.RouteData routeOf(CampaignFleetAPI f) {
        if (f == null) return null;
        RouteManager rm = RouteManager.getInstance();
        if (rm instanceof NexRouteManager) {
            RouteManager.RouteData r = ((NexRouteManager) rm).getFleetToRoute().get(f);
            if (r != null && r.getActiveFleet() == f) return r;
        }
        Object o = f.getMemoryWithoutUpdate().get("$nex_routeData");
        if (o instanceof RouteManager.RouteData && ((RouteManager.RouteData) o).getActiveFleet() == f) {
            return (RouteManager.RouteData) o;
        }
        return null;
    }

    /** Host: is this fleet one of Nexerelin's war fleets? */
    static boolean isWarFleet(CampaignFleetAPI f) {
        return isWar(routeOf(f));
    }

    /**
     * Host: a friend's battle took ships from a war fleet. Its route is told, the way Nexerelin's route
     * manager counts a battle: damage is the share of its starting strength gone, so the operation's
     * strength (and whether it carries on) follows.
     */
    static void noteLosses(CampaignFleetAPI f) {
        RouteManager.RouteData route = routeOf(f);
        if (route == null) return;
        RouteManager.OptionalFleetData extra = route.getExtra();
        if (extra == null) return;
        float start = NexUtilsFleet.getStartingFP(f);
        if (start <= 0f) return;
        float left = Math.max(0f, Math.min(1f, f.getFleetPoints() / start));
        float dmg = extra.damage == null ? 0f : extra.damage;
        extra.damage = Math.min(1f, Math.max(dmg, 1f - left));
        log.info("[MultiSector] " + f.getName() + "'s operation is at " + Math.round(100f * (1f - extra.damage))
                + "% strength after a player's battle");
    }

    /**
     * Friend, following the host's Nexerelin: the copy's own war operations (under way when it was downloaded)
     * are the host's, and the host shows them. Here they hold still: no fleet of theirs is out, and their
     * routes don't move on. Returns how many fleets were taken in.
     */
    static int pauseLocal() {
        RouteManager rm = RouteManager.getInstance();
        int n = 0;
        for (RouteManager.RouteData r : new ArrayList<RouteManager.RouteData>(rm.getRoutes())) {
            if (!isWar(r)) continue;
            if (r.getDelay() < 1f) r.setDelay(1f); // a day: it carries on a day after we stop following
            if (r.getActiveFleet() != null && rm instanceof NexRouteManager) {
                CampaignFleetAPI f = r.getActiveFleet();
                com.fs.starfarer.api.campaign.InteractionDialogAPI d = Global.getSector().getCampaignUI().getCurrentInteractionDialog();
                if (f.getBattle() != null || (d != null && d.getInteractionTarget() == f)) continue; // never mid-encounter
                ((NexRouteManager) rm).despawnRoute(r);
                n++;
            }
        }
        return n;
    }

    /** Friend: did one of our own agents just work at this market (an operation finishing or finished there)? */
    static boolean agentActedAt(MarketAPI m) {
        for (IntelInfoPlugin i : Global.getSector().getIntelManager().getIntel()) {
            if (!(i instanceof CovertActionIntel)) continue;
            CovertActionIntel a = (CovertActionIntel) i;
            if (a.getAgent() == null || a.getMarket() != m) continue;
            if (a.isEnding() || a.isEnded()) return true;
        }
        return false;
    }

    /**
     * A friend's fresh copy: the agents in it are the host's, so they go, and their operations under way with
     * them (on this copy only: they'd draw their salary from us, take our orders, and do their work again here).
     * Ended, not aborted: an abort refunds part of the cost. NPC factions' operations stay. Returns how many agents.
     */
    static int dropAgents() {
        CovertOpsManager mgr = CovertOpsManager.getManager();
        if (mgr == null) return 0;
        for (IntelInfoPlugin i : new ArrayList<IntelInfoPlugin>(Global.getSector().getIntelManager().getIntel())) {
            if (!(i instanceof CovertActionIntel) || i.isEnded()) continue;
            CovertActionIntel a = (CovertActionIntel) i;
            if (a.getAgent() == null) continue; // an NPC faction's
            try {
                a.endImmediately();
            } catch (RuntimeException e) {
                log.warn("[MultiSector] couldn't end the host's agent operation " + a.getClass().getSimpleName(), e);
            }
        }
        int n = 0;
        for (AgentIntel agent : new ArrayList<AgentIntel>(mgr.getAgents())) {
            try {
                mgr.removeAgent(agent);
                agent.endImmediately();
                Global.getSector().getIntelManager().removeIntel(agent);
                n++;
            } catch (RuntimeException e) {
                log.warn("[MultiSector] couldn't remove the host's agent", e);
            }
        }
        return n;
    }

    // ---- a joining player's new character (StartOptionsDialog)

    /** Nexerelin's new-game values into the dialog's memory, as its "Configure the Sector" step does first. */
    static void ngcDefaults(InteractionDialogAPI dialog, Map<String, MemoryAPI> memoryMap) {
        new com.fs.starfarer.api.impl.campaign.rulecmd.newgame.NGCGetExerelinDefaults()
                .execute("multisector_join", dialog, new ArrayList<Misc.Token>(), memoryMap);
    }

    /** How many officers the chosen start comes with (Nexerelin makes them when a new world starts). */
    static int ngcStartingOfficers() {
        return exerelin.campaign.ExerelinSetupData.getInstance().numStartingOfficers;
    }

    /** Nexerelin's start spawn point for a faction (an entity id, e.g. Avesta for the Association), or null. */
    static String spawnEntityId(String factionId) {
        exerelin.world.ExerelinCorvusLocations.SpawnPointEntry e =
                exerelin.world.ExerelinCorvusLocations.getFactionSpawnPoint(factionId);
        return e == null ? null : e.entityId;
    }
}
