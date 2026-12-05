package multisector.nex;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import org.apache.log4j.Logger;

/**
 * Nexerelin, if it's there. Safe to call without it: {@link NexBridge}
 * (the only class that touches Nexerelin's own) is only loaded when
 * Nexerelin is enabled.
 */
public final class Nex {

    private static final Logger log = Global.getLogger(Nex.class);
    private static Boolean enabled;

    private Nex() {
    }

    public static boolean enabled() {
        if (enabled == null) {
            try {
                enabled = Global.getSettings().getModManager().isModEnabled("nexerelin");
            } catch (RuntimeException e) {
                enabled = false;
            }
        }
        return enabled;
    }

    /** A friend's game: Nexerelin's world decisions are the host's while connected (or its own again). */
    public static void followHost(boolean on) {
        if (!enabled()) return;
        try {
            NexBridge.followHost(on);
        } catch (Throwable t) { // a Nexerelin version without these settings
            log.warn("[MultiSector] couldn't switch Nexerelin's planners " + (on ? "off" : "back on"), t);
        }
    }

    /** A new commission as Nexerelin makes them (its own kind), or null without Nexerelin. */
    public static com.fs.starfarer.api.impl.campaign.intel.FactionCommissionIntel newCommission(
            com.fs.starfarer.api.campaign.FactionAPI f) {
        if (!enabled()) return null;
        try {
            return NexBridge.newCommission(f);
        } catch (Throwable t) {
            log.warn("[MultiSector] couldn't make Nexerelin's kind of commission; the game's instead", t);
            return null;
        }
    }

    // ---- war fleets (phase 2): Nexerelin's invasions, raids and the like, shown and fought everywhere

    private static boolean warBroken;

    private static void warFailed(String what, Throwable t) {
        if (!warBroken) log.warn("[MultiSector] Nexerelin's war fleets: couldn't " + what + "; not trying again", t);
        warBroken = true;
    }

    /** Host: war routes near a friend become real fleets now, and stay while they're near. */
    public static void forceWarNear(java.util.List<org.lwjgl.util.vector.Vector2f> friends, float nearLy, float farLy) {
        if (!enabled() || warBroken) return;
        try {
            NexBridge.forceNear(friends, nearLy, farLy);
        } catch (Throwable t) {
            warFailed("spawn them near friends", t);
        }
    }

    /** Before a save or when the session ends: no route stays forced by us. */
    public static void unforceWar() {
        if (!enabled()) return;
        try {
            NexBridge.unforceAll();
        } catch (Throwable t) {
            log.warn("[MultiSector] couldn't hand Nexerelin's war routes back", t);
        }
    }

    /** Host: the war fleets out right now. */
    public static java.util.List<com.fs.starfarer.api.campaign.CampaignFleetAPI> warFleets() {
        if (!enabled() || warBroken) return java.util.Collections.emptyList();
        try {
            return NexBridge.warFleets();
        } catch (Throwable t) {
            warFailed("list them", t);
            return java.util.Collections.emptyList();
        }
    }

    public static boolean isWarFleet(com.fs.starfarer.api.campaign.CampaignFleetAPI f) {
        if (!enabled() || warBroken) return false;
        try {
            return NexBridge.isWarFleet(f);
        } catch (Throwable t) {
            return false;
        }
    }

    /** Host: a friend's battle took ships from this war fleet; its operation's strength follows. */
    public static void warLosses(com.fs.starfarer.api.campaign.CampaignFleetAPI f) {
        if (!enabled()) return;
        try {
            NexBridge.noteLosses(f);
        } catch (Throwable t) {
            log.warn("[MultiSector] couldn't tell Nexerelin what " + f.getName() + " lost", t);
        }
    }

    /** Friend following the host's Nexerelin: the copy's own war operations hold still. */
    public static int pauseLocalWar() {
        if (!enabled() || warBroken) return 0;
        try {
            return NexBridge.pauseLocal();
        } catch (Throwable t) {
            warFailed("pause this copy's own", t);
            return 0;
        }
    }

    /** Friend: one of our own agents just worked at this market. */
    public static boolean ourAgentActedAt(MarketAPI m) {
        if (!enabled()) return false;
        try {
            return NexBridge.agentActedAt(m);
        } catch (Throwable t) {
            return false;
        }
    }

    /** A friend's fresh copy: the host's Nexerelin agents and their operations go. Returns how many agents. */
    public static int dropHostAgents() {
        if (!enabled()) return 0;
        try {
            return NexBridge.dropAgents();
        } catch (Throwable t) {
            log.warn("[MultiSector] couldn't remove the host's Nexerelin agents", t);
            return 0;
        }
    }

    /** A market changes hands: Nexerelin's way if it's there, else plainly. */
    public static void transfer(MarketAPI m, FactionAPI to, boolean capture) {
        FactionAPI from = m.getFaction();
        if (enabled()) {
            try {
                NexBridge.transfer(m, to, from, capture);
                return;
            } catch (Throwable t) {
                log.warn("[MultiSector] Nexerelin couldn't transfer " + m.getName() + "; doing it plainly", t);
            }
        }
        m.setFactionId(to.getId());
        for (SectorEntityToken e : m.getConnectedEntities()) e.setFaction(to.getId());
        if (m.getPrimaryEntity() != null) m.getPrimaryEntity().setFaction(to.getId());
    }

    // ---- a joining player's new character

    /** Sets up Nexerelin's new-game values for its character steps. False if that failed (or no Nexerelin). */
    public static boolean ngcDefaults(com.fs.starfarer.api.campaign.InteractionDialogAPI dialog,
                                      java.util.Map<String, com.fs.starfarer.api.campaign.rules.MemoryAPI> memoryMap) {
        if (!enabled()) return false;
        try {
            NexBridge.ngcDefaults(dialog, memoryMap);
            return true;
        } catch (Throwable t) {
            log.warn("[MultiSector] couldn't set up Nexerelin's new-game values", t);
            return false;
        }
    }

    /** Officers Nexerelin's chosen start comes with, or 0. */
    public static int ngcStartingOfficers() {
        if (!enabled()) return 0;
        try {
            return Math.max(0, NexBridge.ngcStartingOfficers());
        } catch (Throwable t) {
            return 0;
        }
    }

    /** Where Nexerelin starts a new game for that faction (an entity id), or null. */
    public static String spawnEntityId(String factionId) {
        if (!enabled()) return null;
        try {
            return NexBridge.spawnEntityId(factionId);
        } catch (Throwable t) {
            return null;
        }
    }
}
