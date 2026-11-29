package com.fs.starfarer.api.impl.campaign.rulecmd;

import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.rules.MemKeys;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.util.Misc;
import multisector.ui.StartOptionsDialog;

import java.util.List;
import java.util.Map;

/**
 * MultiSector's rule command (data/campaign/rules.csv), in the game's own
 * rule-command package so the rules find it.
 *
 * <p>A paginated option list (the game's {@code PaginatedOptions}, which
 * Nexerelin's faction list uses) sends a pick to the new-game rules only at
 * the title screen ({@code isNewGameDialog}). In a joining player's new-
 * character dialog, which runs in the campaign, it fires
 * {@code DialogOptionSelected} instead, which no new-game rule answers, so
 * every option did nothing. Our rule answers it there and hands the pick to
 * the dialog, which fires the new-game rules.
 *
 * <p>As a condition (no arguments): true only in that dialog. With
 * {@code fire}: passes the picked option on.
 */
public class MultiSector_JoinCreationOption extends BaseCommandPlugin {

    @Override
    public boolean execute(String ruleId, InteractionDialogAPI dialog, List<Misc.Token> params,
                           Map<String, MemoryAPI> memoryMap) {
        if (dialog == null || !(dialog.getPlugin() instanceof StartOptionsDialog)) return false;
        if (!((StartOptionsDialog) dialog.getPlugin()).passesPaginatedPicks()) return false;
        boolean fire = !params.isEmpty() && "fire".equals(params.get(0).getString(memoryMap));
        if (!fire) return true;
        Object option = memoryMap.get(MemKeys.LOCAL).get("$option");
        if (!(option instanceof String)) return false;
        ((StartOptionsDialog) dialog.getPlugin()).fromPaginated((String) option);
        return true;
    }
}
