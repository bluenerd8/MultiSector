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
                if (RecoveryCorp.hiredHere(market)) {
                    text.addPara("\"We're already set up here. Check this port's market, under Recovery Corp. "
                            + "We're gone in %s, or as soon as you leave.\"", Misc.getHighlightColor(),
                            days(RecoveryCorp.daysLeft()));
                    options.addOption("Leave", OptionId.LEAVE);
                } else {
                    options.addOption("Ask for their services", OptionId.HIRE);
                    options.addOption("Leave", OptionId.LEAVE);
                }
                break;
            case HIRE:
                RecoveryCorp.hire(market);
                text.addPara("\"Smart.\" " + Misc.ucFirst(getHeOrShe()) + " taps the datapad a few times. \"Done. "
                        + "Check this port's market: we're there, under Recovery Corp. Cargo or hulls, take what you "
                        + "want. We don't buy, and we don't haggle. And we don't wait around: %s, or the moment you "
                        + "leave this planet, and we're gone.\"", Misc.getHighlightColor(),
                        days(RecoveryCorp.SERVICE_DAYS));
                options.addOption("Continue", OptionId.LEAVE);
                break;
            case LEAVE:
                noContinue = true;
                done = true;
                break;
        }
    }

    private static String days(float d) {
        int n = Math.max(1, (int) Math.ceil(d));
        return n + (n == 1 ? " day" : " days");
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
