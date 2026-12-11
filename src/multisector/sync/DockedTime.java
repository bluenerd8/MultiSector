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
import org.json.JSONArray;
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

    /** Fought (or watched a battle) since we were last playing on the map; when that ended. */
    private static boolean fought;
    private static long foughtEnded;

    /** Every campaign frame (paused too). */
    static void frame() {
        if (pausedNow()) inBattle();
        else if (fought) {
            fought = false; // back on the map: the battle's catch-up comes now or within a few seconds
            foughtEnded = System.nanoTime();
        }
    }

    /** Every combat frame: our time is paused, and it's a battle (not a menu or docking). */
    static void fighting() {
        fought = true;
        inBattle();
    }

    /** Is the date's jump right now our battle's time (the battle and its dialogs until we're back on the map)? */
    static boolean justFought() {
        return fought || (foughtEnded != 0 && System.nanoTime() - foughtEnded <= KEEP_NANOS);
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

    /**
     * The date is about to jump this many days while our time is paused (before the date changes). Kept as the
     * stretch of dates it covers ({@code iv}: [from, to] in game time), so each month's end counts only the part of
     * it inside that month. The game pays the months a long jump skips one at a time, well after the date has moved
     * on (0.2.8_3 charged a month the player spent flying as "39 of 31 days paused"): counting by dates, not by when
     * the month's end comes, keeps each month to what really happened in it.
     */
    static void docked(float days) {
        if (!(days > 0f)) return;
        try {
            long now = Global.getSector().getClock().getTimestamp();
            JSONObject st = state();
            JSONArray iv = st.getJSONArray("iv");
            iv.put(new JSONArray().put(now).put(now + (long) (days * DAY_MILLIS)));
            save(st);
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't count time paused", e);
        }
    }

    /** {iv: paused stretches not yet paid for, last: where the last month paid ended (0: not known yet)}. */
    private static JSONObject state() throws Exception {
        Object o = Global.getSector().getPersistentData().get(KEY);
        JSONObject old = o instanceof String ? new JSONObject((String) o) : new JSONObject();
        JSONArray iv = old.optJSONArray("iv");
        return new JSONObject().put("iv", iv == null ? new JSONArray() : iv).put("last", old.optLong("last", 0));
    }

    private static void save(JSONObject st) {
        Global.getSector().getPersistentData().put(KEY, st.toString());
    }

    private static void startOfMonth(GregorianCalendar g) {
        g.set(Calendar.DAY_OF_MONTH, 1);
        g.set(Calendar.HOUR_OF_DAY, 0);
        g.set(Calendar.MINUTE, 0);
        g.set(Calendar.SECOND, 0);
        g.set(Calendar.MILLISECOND, 0);
    }

    /** A friend's fresh copy: the paused days in it were the host's. */
    static void forgetHosts() {
        Global.getSector().getPersistentData().remove(KEY);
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
            JSONObject st = state();
            // The month just paid: the one after the last we paid, or, the first time, the one before today's.
            GregorianCalendar from = (GregorianCalendar) c.getCal().clone();
            long lastEnd = st.optLong("last", 0);
            long now = c.getTimestamp();
            // Out of step (a fresh copy's date, the host's date nudged a long way): start again from today's month.
            if (lastEnd > now + (long) DAY_MILLIS || now - lastEnd > 200L * (long) DAY_MILLIS) lastEnd = 0;
            if (lastEnd > 0) {
                from.setTimeInMillis(lastEnd);
            } else {
                // Not known yet: the month our oldest unpaid pause began in (the date may already be months past
                // it, if this month's end comes late after a long jump), or else the one before today's.
                long oldest = Long.MAX_VALUE;
                JSONArray pending = st.getJSONArray("iv");
                for (int i = 0; i < pending.length(); i++) oldest = Math.min(oldest, pending.getJSONArray(i).getLong(0));
                from.setTimeInMillis(Math.min(oldest, now));
                startOfMonth(from);
                if (oldest == Long.MAX_VALUE || oldest >= now) from.add(Calendar.MONTH, -1);
            }
            long start = from.getTimeInMillis();
            float monthDays = from.getActualMaximum(Calendar.DAY_OF_MONTH);
            from.add(Calendar.MONTH, 1);
            long end = from.getTimeInMillis();
            // Paused stretches inside it; what runs past its end waits for the next month's.
            JSONArray iv = st.getJSONArray("iv");
            JSONArray rest = new JSONArray();
            long paused = 0;
            for (int i = 0; i < iv.length(); i++) {
                JSONArray r = iv.getJSONArray(i);
                long a0 = r.getLong(0), b0 = r.getLong(1);
                paused += Math.max(0L, Math.min(b0, end) - Math.max(a0, start));
                if (b0 > end) rest.put(new JSONArray().put(Math.max(a0, end)).put(b0));
            }
            save(new JSONObject().put("iv", rest).put("last", end));
            float docked = paused / DAY_MILLIS;
            log.info(String.format(Locale.ROOT, "[MultiSector] month's end: %.1f days paused last month", docked));
            if (docked < 0.05f) return;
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
