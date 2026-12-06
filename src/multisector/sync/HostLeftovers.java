package multisector.sync;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.BaseCampaignEventListener;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.campaign.econ.MonthlyReport;
import com.fs.starfarer.api.campaign.listeners.EconomyTickListener;
import com.fs.starfarer.api.impl.campaign.intel.BaseIntelPlugin;
import com.fs.starfarer.api.impl.campaign.missions.CommodityProductionMission;
import com.fs.starfarer.api.impl.campaign.rulecmd.HA_CMD;
import com.fs.starfarer.api.impl.campaign.intel.FactionCommissionIntel;
import com.fs.starfarer.api.impl.campaign.intel.PerseanLeagueMembership;
import com.fs.starfarer.api.impl.campaign.intel.SindrianDiktatFuelDeal;
import com.fs.starfarer.api.impl.campaign.shared.SharedData;
import com.fs.starfarer.api.impl.campaign.tutorial.GalatianAcademyStipend;
import com.fs.starfarer.api.impl.campaign.tutorial.SpacerObligation;
import com.fs.starfarer.api.util.Misc;
import multisector.nex.Nex;
import org.apache.log4j.Logger;

import java.util.ArrayList;
import java.util.List;

/**
 * The host's money matters, taken out of a friend's fresh copy of the host's
 * save. The world in it is shared; these were the host's character's, and on
 * the copy they'd be paid to (or charged to) the friend:
 * <ul>
 * <li><b>This month's income report.</b> The game adds each day's colony
 *     income, crew wages and the like to a running report, and pays its total
 *     at the end of the month. The copy's report is the host's, so the friend
 *     was paid the host's colonies' income for the days before they joined,
 *     and charged the host's wages. Both reports (this month's, and last
 *     month's with its debt) start empty: only what the friend earns and owes
 *     from now on counts. {@link #dropIncome} also takes any other player's
 *     colony out of the running report whenever ColonySync sees one.</li>
 * <li><b>A commission:</b> ended as resigning does (the rep changes it made
 *     undone), so the friend isn't paid for it or for its bounties.</li>
 * <li><b>Monthly deals and stipends:</b> Persean League membership (dues), the
 *     Sindrian Diktat fuel accord, the Galatian Academy stipend, the spacer
 *     start's debt.</li>
 * <li><b>Custom production orders</b>: the host's queue would be built and paid
 *     for by the friend.</li>
 * <li><b>Nexerelin agents</b> and their operations under way.</li>
 * </ul>
 * Only on the copy, once, right after the friend's character is put in
 * ({@code ProfileApplier}). The host's own game never runs this.
 */
public final class HostLeftovers {

    private static final Logger log = Global.getLogger(HostLeftovers.class);

    private HostLeftovers() {
    }

    /** A friend's fresh copy, their character just applied. */
    public static void clear() {
        List<String> done = new ArrayList<String>();
        try {
            SharedData sd = SharedData.getData();
            MonthlyReport prev = sd.getPreviousReport();
            MonthlyReport fresh = new MonthlyReport();
            fresh.setTimestamp(prev.getTimestamp());
            sd.setPreviousReport(fresh);
            sd.setCurrentReport(new MonthlyReport());
            done.add("income reports");
        } catch (RuntimeException e) {
            log.warn("[MultiSector] couldn't empty the host's income report", e);
        }
        try {
            DockedTime.forgetHosts(); // the host's paused days this month, not ours
        } catch (RuntimeException e) {
            log.warn("[MultiSector] couldn't clear the host's paused days", e);
        }
        try {
            FactionCommissionIntel ci = Misc.getCommissionIntel();
            if (ci != null) {
                String f = ci.getFactionForUIColors() == null ? "?" : ci.getFactionForUIColors().getDisplayName();
                ci.endMission();
                Global.getSector().getIntelManager().removeIntel(ci);
                done.add("commission (" + f + ")");
            }
        } catch (RuntimeException e) {
            log.warn("[MultiSector] couldn't end the host's commission", e);
        }
        end(PerseanLeagueMembership.get(), "Persean League membership", done);
        end(SindrianDiktatFuelDeal.get(), "Diktat fuel accord", done);
        drop(GalatianAcademyStipend.class, "Galatian stipend", done);
        drop(SpacerObligation.class, "spacer debt", done);
        drop(CommodityProductionMission.class, "production contract payments", done);
        // Protection paid to a pirate base for the host's colonies: a listener (the payment) and a script.
        boolean paying = Global.getSector().getListenerManager().hasListenerOfClass(HA_CMD.StationKingScript.class);
        drop(HA_CMD.StationKingScript.class, "pirate protection payment", done);
        try {
            if (Global.getSector().hasScript(HA_CMD.StationKingScript.class)) {
                Global.getSector().removeScriptsOfClass(HA_CMD.StationKingScript.class);
                if (!paying) done.add("pirate protection deal");
            }
        } catch (RuntimeException e) {
            log.warn("[MultiSector] couldn't end the host's pirate protection deal", e);
        }
        try {
            if (!Global.getSector().getPlayerFaction().getProduction().getCurrent().isEmpty()) {
                Global.getSector().getPlayerFaction().getProduction().clear();
                done.add("custom production orders");
            }
        } catch (RuntimeException e) {
            log.warn("[MultiSector] couldn't clear the host's production orders", e);
        }
        String crises = Crises.dropHosts(); // the host's crisis meter and the fleets going for its colonies
        if (!crises.isEmpty()) done.add(crises);
        int agents = Nex.dropHostAgents();
        if (agents > 0) done.add(agents + " Nexerelin agent" + (agents == 1 ? "" : "s"));
        log.info("[MultiSector] the host's money matters taken out of this copy: " + (done.isEmpty() ? "none" : done));
        // For the next test: everything else that ticks with the economy (another mod's deal could pay or charge us).
        try {
            List<String> rest = new ArrayList<String>();
            for (EconomyTickListener l : Global.getSector().getListenerManager().getListeners(EconomyTickListener.class)) {
                String n = l.getClass().getName();
                if (!rest.contains(n)) rest.add(n);
            }
            log.info("[MultiSector] economy listeners left on this copy: " + rest);
        } catch (RuntimeException e) {
            log.warn("[MultiSector] couldn't list the economy listeners", e);
        }
    }

    /**
     * Month's end, for the next test: what our report pays and charges, by its top lines, so anything of the
     * host's still reaching us shows up in the log.
     */
    static void logReport() {
        try {
            // Whichever runs first at the month's end, us or the game's payout: the report just paid, or about to be.
            MonthlyReport prev = SharedData.getData().getPreviousReport();
            boolean paid = prev.getTimestamp() != 0
                    && Global.getSector().getClock().getElapsedDaysSince(prev.getTimestamp()) < 1f;
            MonthlyReport r = paid ? prev : SharedData.getData().getCurrentReport();
            r.computeTotals();
            StringBuilder sb = new StringBuilder();
            for (MonthlyReport.FDNode n : r.getRoot().getChildren().values()) {
                sb.append(n.name).append(" +").append((int) n.totalIncome).append(" -").append((int) n.totalUpkeep);
                for (MonthlyReport.FDNode c : n.getChildren().values()) {
                    sb.append(" [").append(c.name).append(" +").append((int) c.totalIncome).append(" -")
                            .append((int) c.totalUpkeep).append("]");
                }
                sb.append("; ");
            }
            log.info("[MultiSector] the month's income report: " + sb);
        } catch (RuntimeException e) {
            log.warn("[MultiSector] couldn't read the income report", e);
        }
    }

    private static void end(BaseIntelPlugin deal, String what, List<String> done) {
        if (deal == null) return;
        try {
            deal.endImmediately();
            Global.getSector().getIntelManager().removeIntel(deal);
            done.add(what);
        } catch (RuntimeException e) {
            log.warn("[MultiSector] couldn't end the host's " + what, e);
        }
    }

    private static void drop(Class<?> listener, String what, List<String> done) {
        try {
            if (!Global.getSector().getListenerManager().hasListenerOfClass(listener)) return;
            Global.getSector().getListenerManager().removeListenerOfClass(listener);
            done.add(what);
        } catch (RuntimeException e) {
            log.warn("[MultiSector] couldn't stop the host's " + what, e);
        }
    }

    /** Listens for the month's end, to log the report. Transient: never in the save. */
    public static final class MonthEnd extends BaseCampaignEventListener {
        public MonthEnd() {
            super(false);
        }

        @Override
        public void reportEconomyMonthEnd() {
            logReport();
        }
    }

    /** Another player's colony: nothing of it counts in our income this month. */
    static void dropIncome(MarketAPI m) {
        try {
            MonthlyReport.FDNode colonies = SharedData.getData().getCurrentReport().getRoot().getChildren()
                    .get(MonthlyReport.OUTPOSTS);
            if (colonies != null && colonies.getChildren().remove(m.getId()) != null) {
                log.info("[MultiSector] " + m.getName() + "'s income this month isn't ours: out of our report");
            }
        } catch (RuntimeException e) {
            log.warn("[MultiSector] couldn't take " + m.getName() + " out of our income report", e);
        }
    }
}
