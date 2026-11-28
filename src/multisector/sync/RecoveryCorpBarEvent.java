package multisector.sync;

import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.impl.campaign.intel.bar.events.BaseBarEventWithPerson;
import com.fs.starfarer.api.util.Misc;

import java.util.List;
import java.util.Map;

/**
 * The Recovery Corp's agent, at every bar while the company holds anything
 * of ours ({@link RecoveryCorp}). They say what they pulled out of the wreck
 * and what it costs, and take you on as a client: from then on their stock
 * is a "Recovery Corp" tab at the market of any port you dock at.
 */
public class RecoveryCorpBarEvent extends BaseBarEventWithPerson {

    private enum OptionId { INIT, HIRE, LEAVE }

    private static final int NAMES_SHOWN = 8;

    @Override
    public boolean isAlwaysShow() {
        return true;
    }

    @Override
    public boolean shouldShowAtMarket(MarketAPI market) {
        return market != null && !RecoveryCorp.holdEmpty();
    }

    @Override
    public boolean shouldRemoveEvent() {
        return false;
    }

    @Override
    public String getBarEventId() {
        return "multisector_recovery_corp";
    }

    @Override
    protected String getPersonFaction() {
        return Factions.INDEPENDENT;
    }

    @Override
    public void addPromptAndOption(InteractionDialogAPI dialog, Map<String, MemoryAPI> memoryMap) {
        super.addPromptAndOption(dialog, memoryMap);
        regen(dialog.getInteractionTarget().getMarket());
        dialog.getTextPanel().addPara("A " + getManOrWoman() + " in a stained salvager's jacket sits alone in a back "
                + "booth, scrolling through a datapad. You catch a glimpse of a ship's name on it: one of yours.");
        dialog.getOptionPanel().addOption("Sit down with the salvager", this, null);
    }

    @Override
    public void init(InteractionDialogAPI dialog, Map<String, MemoryAPI> memoryMap) {
        super.init(dialog, memoryMap);
        done = false;
        noContinue = false;
        dialog.getVisualPanel().showPersonInfo(person, true);
        optionSelected(null, OptionId.INIT);
    }

    @Override
    public void optionSelected(String optionText, Object optionData) {
        if (!(optionData instanceof OptionId)) return;
        options.clearOptions();
        switch ((OptionId) optionData) {
            case INIT:
                describe();
                if (RecoveryCorp.hired()) {
                    text.addPara("\"You're already on our books. Check the market at any port you dock at, under "
                            + "Recovery Corp. Pay up and it's yours again.\"");
                    options.addOption("Leave", OptionId.LEAVE);
                } else {
                    options.addOption("Ask for their services", OptionId.HIRE);
                    options.addOption("Leave", OptionId.LEAVE);
                }
                break;
            case HIRE:
                RecoveryCorp.hire();
                text.addPara("\"Smart.\" " + Misc.ucFirst(getHeOrShe()) + " taps the datapad a few times. \"Done. Dock "
                        + "at any port and check the market: we'll be there, under Recovery Corp. Cargo or hulls, "
                        + "take what you want, when you can afford it. We don't buy, and we don't haggle.\"");
                options.addOption("Continue", OptionId.LEAVE);
                break;
            case LEAVE:
                noContinue = true;
                done = true;
                break;
        }
    }

    private void describe() {
        List<FleetMemberAPI> ships = RecoveryCorp.hold().getMothballedShips().getMembersListCopy();
        float cargo = RecoveryCorp.cargoWorth();
        float shipsWorth = 0f;
        for (FleetMemberAPI m : ships) shipsWorth += m.getBaseBuyValue();
        float fee = 1f + RecoveryCorp.FEE;

        text.addPara("\"Recovery Corp,\" " + getHeOrShe() + " says, without looking up. \"We got to your wreck "
                + "before the scavengers did. Everything that could still be pulled out of it, we pulled.\"");
        if (!ships.isEmpty()) {
            StringBuilder names = new StringBuilder();
            for (int i = 0; i < ships.size() && i < NAMES_SHOWN; i++) {
                if (i > 0) names.append(", ");
                FleetMemberAPI m = ships.get(i);
                names.append(m.getShipName()).append(" (").append(m.getHullSpec().getHullName()).append(")");
            }
            if (ships.size() > NAMES_SHOWN) names.append(", and ").append(ships.size() - NAMES_SHOWN).append(" more");
            text.addPara("Hulls: " + names + ". Each took a little more damage on the way out (one more d-mod). "
                    + "All of them back would run you about %s.", Misc.getHighlightColor(),
                    Misc.getDGSCredits(shipsWorth * fee));
        }
        if (cargo > 0f) {
            text.addPara("Cargo worth about %s. With the company's %s service fee, that's %s.",
                    Misc.getHighlightColor(), Misc.getDGSCredits(cargo), Math.round(RecoveryCorp.FEE * 100f) + "%",
                    Misc.getDGSCredits(cargo * fee));
        }
        text.addPara("\"What it's worth, plus our fee. Fair's fair.\"");
    }
}
