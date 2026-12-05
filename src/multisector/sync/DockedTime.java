package multisector.sync;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignClockAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.econ.MonthlyReport;
import com.fs.starfarer.api.campaign.listeners.EconomyTickListener;
import com.fs.starfarer.api.impl.campaign.shared.SharedData;
import com.fs.starfarer.api.impl.campaign.tutorial.TutorialMissionIntel;
import com.fs.starfarer.api.util.Misc;
import org.apache.log4j.Logger;
import org.json.JSONObject;

import java.util.Arrays;
import java.util.Calendar;
import java.util.GregorianCalendar;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * A month's income and costs, counted for the time the player was active in it.
 *
 * <p>Docked at a planet or station, in any dialog, in a battle, in a menu (unless our fleet is flying its course
 * there, {@link Escort#flyingInMenu}), or with the map paused, a player's time is paused, as in single player: no
 * supplies used, nothing repaired. The shared date goes on, so the month's money was paid for those days too (0.1.56), or, skipping the
 * economy's ticks for them (0.1.58), in uneven tenths: a tick every three active days, and the month's last always.
 *
 * <p>Now every tick comes as the date passes ({@link EconomyCatchUp}), and the days spent docked are counted, per
 * month, kept in the save. When the game has paid the month ({@code CoreScript.reportEconomyMonthEnd}, before any
 * listener of ours), the month's time-based lines (salaries, stipends, colony income and upkeep, storage...) are
 * scaled to the active share of the month, and the credits put right. One-off lines stay whole: combat and jump
 * pay, hazard pay, custom production, stockpiling, restocking, corruption, last month's debt, retirement.
 */
public final class DockedTime implements EconomyTickListener {

    private static final Logger log = Global.getLogger(DockedTime.class);
    private static final String KEY = "multisector_docked_time";
    private static final float DAY_MILLIS = 86_400_000f;

    /** Lines that aren't paid for time: kept whole, with everything under them. */
    private static final Set<String> ONE_OFF = new HashSet<String>(Arrays.asList(
            MonthlyReport.COMBAT_PAY, MonthlyReport.JUMP_PAY, MonthlyReport.INCENTIVES, MonthlyReport.PRODUCTION,
            MonthlyReport.PRODUCTION_WEAPONS, MonthlyReport.STOCKPILING, MonthlyReport.RESTOCKING,
            MonthlyReport.CORRUPTION, MonthlyReport.LAST_MONTH_DEBT, MonthlyReport.POSTPONE_RETIREMENT));

    // ---------------------------------------------------------------- is our time paused?

    /** Within this long after a pause, the date's jump is still that pause's catch-up. */
    private static final long KEEP_NANOS = 5_000_000_000L;
    private static long pausedSeen;
    private static boolean pausedDue;

    /** Every campaign frame (paused too). */
    static void frame() {
        if (pausedNow()) inBattle();
    }

    /** Every battle frame: our campaign stands still while we fight (or watch someone's battle). */
    static void inBattle() {
        pausedSeen = System.nanoTime();
        pausedDue = true;
    }

    /**
     * Is the date's jump right now time our game stood still? True while paused, and for the catch-up right after
     * (once, within a few seconds).
     */
    static boolean takePausedTime() {
        if (pausedNow()) {
            inBattle();
            return true;
        }
        boolean due = pausedDue && System.nanoTime() - pausedSeen <= KEEP_NANOS;
        pausedDue = false;
        return due;
    }

    private static boolean pausedNow() {
        try {
            if (Global.getSector().getCampaignUI() == null) return false;
            if (ClockSync.isMapView()) return Global.getSector().isPaused(); // our own pause on the map
            return !Escort.flyingInMenu(); // docked, a dialog, a menu
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ---------------------------------------------------------------- counting the days

    /** The date is about to jump this many days while our time is paused (before the date changes). */
    static void docked(float days) {
        if (!(days > 0f)) return;
        try {
            CampaignClockAPI c = Global.getSector().getClock();
            long now = c.getTimestamp();
            GregorianCalendar end = (GregorianCalendar) c.getCal().clone();
            end.setTimeInMillis(now);
            startOfMonth(end);
            end.add(Calendar.MONTH, 1);
            float toEnd = Math.max(0f, (end.getTimeInMillis() - now) / DAY_MILLIS);
            JSONObject st = state(monthKey(now));
            float here = Math.min(days, toEnd);
            st.put("days", st.optDouble("days", 0) + here);
            if (days > here) st.put("next", st.optDouble("next", 0) + (days - here)); // over the month's end
            save(st);
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't count time docked", e);
        }
    }

    /** This month's record: {month, days docked, days carried into the next}. */
    private static JSONObject state(String month) throws Exception {
        Object o = Global.getSector().getPersistentData().get(KEY);
        JSONObject st = o instanceof String ? new JSONObject((String) o) : new JSONObject();
        if (!month.equals(st.optString("month"))) {
            boolean next = !st.optString("month").isEmpty() && month.equals(st.optString("nextMonth"));
            double carried = next ? st.optDouble("next", 0) : 0;
            st = new JSONObject().put("month", month).put("days", carried);
        }
        st.put("nextMonth", monthKey(nextMonthStart(month)));
        return st;
    }

    private static void save(JSONObject st) {
        Global.getSector().getPersistentData().put(KEY, st.toString());
    }

    private static String monthKey(long millis) {
        GregorianCalendar g = (GregorianCalendar) Global.getSector().getClock().getCal().clone();
        g.setTimeInMillis(millis);
        return g.get(Calendar.YEAR) + "-" + g.get(Calendar.MONTH);
    }

    private static long nextMonthStart(String month) {
        String[] p = month.split("-");
        GregorianCalendar g = (GregorianCalendar) Global.getSector().getClock().getCal().clone();
        g.setTimeInMillis(Global.getSector().getClock().getTimestamp());
        g.set(Calendar.YEAR, Integer.parseInt(p[0]));
        g.set(Calendar.DAY_OF_MONTH, 1);
        g.set(Calendar.MONTH, Integer.parseInt(p[1]));
        startOfMonth(g);
        g.add(Calendar.MONTH, 1);
        return g.getTimeInMillis();
    }

    private static void startOfMonth(GregorianCalendar g) {
        g.set(Calendar.DAY_OF_MONTH, 1);
        g.set(Calendar.HOUR_OF_DAY, 0);
        g.set(Calendar.MINUTE, 0);
        g.set(Calendar.SECOND, 0);
        g.set(Calendar.MILLISECOND, 0);
    }

    // ---------------------------------------------------------------- the month's end

    @Override
    public void reportEconomyTick(int iterIndex) {
    }

    /** After the game paid the month: the time-based part of it, for the active share only. */
    @Override
    public void reportEconomyMonthEnd() {
        try {
            if (TutorialMissionIntel.isTutorialInProgress()) return; // the game paid nothing either
            CampaignClockAPI c = Global.getSector().getClock();
            GregorianCalendar last = (GregorianCalendar) c.getCal().clone();
            last.setTimeInMillis(c.getTimestamp());
            last.add(Calendar.MONTH, -1);
            String ended = monthKey(last.getTimeInMillis());
            Object o = Global.getSector().getPersistentData().get(KEY);
            JSONObject st = o instanceof String ? new JSONObject((String) o) : new JSONObject();
            float docked = ended.equals(st.optString("month")) ? (float) st.optDouble("days", 0) : 0f;
            // What we kept goes on into this month (days over its start), and the rest is done with.
            save(state(monthKey(c.getTimestamp())));
            if (docked < 0.05f) return;
            float monthDays = last.getActualMaximum(Calendar.DAY_OF_MONTH);
            float keep = Math.max(0f, 1f - Math.min(docked, monthDays) / monthDays);
            prorate(keep, docked, monthDays);
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't count last month's money for the time docked", e);
        }
    }

    private static void prorate(float keep, float docked, float monthDays) {
        MonthlyReport report = SharedData.getData().getPreviousReport(); // the month just paid
        CampaignFleetAPI me = Global.getSector().getPlayerFleet();
        if (report == null || me == null) return;
        report.computeTotals();
        int before = (int) (report.getRoot().totalIncome - report.getRoot().totalUpkeep);
        scale(report.getRoot(), null, keep);
        report.computeTotals();
        int after = (int) (report.getRoot().totalIncome - report.getRoot().totalUpkeep);
        if (after == before) return;
        // As CoreScript paid it, again with the new total: the credits we had before, plus the month.
        float credits = me.getCargo().getCredits().get();
        float had = report.getDebt() > 0 ? -report.getDebt() - before : credits - before;
        float now = had + after;
        if (now < 0) {
            report.setDebt((int) Math.abs(now));
            now = 0;
        } else {
            report.setDebt(0);
        }
        me.getCargo().getCredits().set(now);
        String text = String.format(Locale.ROOT, "Paused %.0f of %.0f days last month (docked, menus, battles): income and costs counted for %.0f%% of it (%s%s).",
                docked, monthDays, keep * 100f, after > before ? "+" : "-", Misc.getDGSCredits(Math.abs(after - before)));
        log.info("[MultiSector] " + text + " Month's total " + before + " -> " + after);
        try {
            Global.getSector().getCampaignUI().addMessage(text, Misc.getHighlightColor());
        } catch (RuntimeException ignored) {
            // just the log, then
        }
    }

    private static void scale(MonthlyReport.FDNode n, String id, float keep) {
        if ((id != null && ONE_OFF.contains(id)) || (n.custom instanceof String && ONE_OFF.contains(n.custom))) return;
        n.income *= keep;
        n.upkeep *= keep;
        for (Map.Entry<String, MonthlyReport.FDNode> e : n.getChildren().entrySet()) scale(e.getValue(), e.getKey(), keep);
    }
}
