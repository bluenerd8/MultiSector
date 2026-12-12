package multisector.sync;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.listeners.ObjectiveEventListener;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import org.apache.log4j.Logger;

import java.util.HashSet;
import java.util.Set;

/**
 * Players don't take each other's comm relays, nav buoys and sensor arrays. Another player's colony here belongs to
 * their colour's faction ({@link ColonySync}), whose patrols, as the game's AI does, take over any objective in the
 * system that a faction with no colony there owns: ours, or a third player's. Our own colonies' patrols ("player")
 * do the same to theirs. That take-over is undone at once; a player taking one by hand, in its dialog, still can.
 *
 * <p>Transient: added on each load.
 */
public final class ObjectiveGuard implements ObjectiveEventListener {

    private static final Logger log = Global.getLogger(ObjectiveGuard.class);
    /** Logged once per objective: a patrol keeps trying. */
    private final Set<String> told = new HashSet<String>();

    @Override
    public void reportObjectiveChangedHands(SectorEntityToken objective, FactionAPI from, FactionAPI to) {
        if (objective == null || from == null || to == null || from == to) return;
        if (!isPlayers(to.getId()) || !isPlayers(from.getId())) return;
        if (Factions.PLAYER.equals(to.getId()) && byHand(objective)) {
            log.info("[MultiSector] we took over " + objective.getName() + where(objective) + " from " + from.getId() + " by hand");
            return; // the player, in its dialog: their call
        }
        objective.setFaction(from.getId());
        if (told.add(objective.getId() == null ? String.valueOf(objective.getName()) : objective.getId())) {
            log.info("[MultiSector] " + to.getId() + " tried to take over " + objective.getName() + where(objective) + " from "
                    + from.getId() + ": players don't take each other's objectives, left as it was");
        }
    }

    @Override
    public void reportObjectiveDestroyed(SectorEntityToken objective, SectorEntityToken stableLocation, FactionAPI enemy) {
    }

    /** We're in the objective's own dialog: the take-over is the player's, not a patrol's. */
    private static boolean byHand(SectorEntityToken objective) {
        try {
            InteractionDialogAPI d = Global.getSector().getCampaignUI().getCurrentInteractionDialog();
            return d != null && d.getInteractionTarget() == objective;
        } catch (RuntimeException e) {
            return true;
        }
    }

    private static String where(SectorEntityToken o) {
        return o.getContainingLocation() == null ? "" : " in " + o.getContainingLocation().getName();
    }

    private static boolean isPlayers(String factionId) {
        return Factions.PLAYER.equals(factionId) || ColonySync.isPlayersFaction(factionId);
    }
}
