package multisector.nex;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.fleet.FleetGoal;
import exerelin.campaign.battle.NexFleetInteractionDialogPluginImpl;

/**
 * Nexerelin's fleet dialog, never starting a battle without goals (see {@code multisector.sync.GoalSafeFleetDialog}).
 * Loaded by name, only when Nexerelin is enabled.
 */
public class NexGoalSafeFleetDialog extends NexFleetInteractionDialogPluginImpl {

    @Override
    public void optionSelected(String text, Object optionData) {
        if (optionData == OptionId.CONTINUE_INTO_BATTLE && (playerGoal == null || otherGoal == null)) {
            Global.getLogger(NexGoalSafeFleetDialog.class).info("[MultiSector] a battle was starting without goals ("
                    + playerGoal + " / " + otherGoal + "): both sides attack, as the game's own fallback");
            if (playerGoal == null) playerGoal = FleetGoal.ATTACK;
            if (otherGoal == null) otherGoal = FleetGoal.ATTACK;
        }
        super.optionSelected(text, optionData);
    }
}
