package multisector.nex;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import exerelin.campaign.CovertOpsManager;
import exerelin.campaign.SectorManager;
import exerelin.campaign.intel.agents.AgentIntel;
import exerelin.campaign.intel.agents.CovertActionIntel;
import exerelin.utilities.NexConfig;
import org.apache.log4j.Logger;

import java.util.ArrayList;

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
}
