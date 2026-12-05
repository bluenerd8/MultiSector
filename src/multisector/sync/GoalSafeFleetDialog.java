package multisector.sync;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.fleet.FleetGoal;
import com.fs.starfarer.api.impl.campaign.FleetInteractionDialogPluginImpl;

/**
 * The game's fleet dialog, never starting a battle without goals.
 *
 * <p>Joining a battle already going on goes straight to "continue into battle", and the dialog clears both sides'
 * goals each time it lists its options: only "Engage" sets them again. Combat then starts with no goal for our side,
 * and the full retreat button reads it ({@code CombatState.showFullRetreatDialog}): a crash (a friend who joined an
 * NPC battle, 4 Dec). The game only patches the goals afterwards ({@code backFromEngagement}). Here they're filled
 * in before, as that patch does: both sides attack.
 */
public class GoalSafeFleetDialog extends FleetInteractionDialogPluginImpl {

    @Override
    public void optionSelected(String text, Object optionData) {
        if (optionData == OptionId.CONTINUE_INTO_BATTLE && (playerGoal == null || otherGoal == null)) {
            Global.getLogger(GoalSafeFleetDialog.class).info("[MultiSector] a battle was starting without goals ("
                    + playerGoal + " / " + otherGoal + "): both sides attack, as the game's own fallback");
            if (playerGoal == null) playerGoal = FleetGoal.ATTACK;
            if (otherGoal == null) otherGoal = FleetGoal.ATTACK;
        }
        super.optionSelected(text, optionData);
    }
}
