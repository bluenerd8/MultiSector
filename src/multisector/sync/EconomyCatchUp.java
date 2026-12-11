package multisector.sync;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.impl.campaign.intel.events.HostileActivityEventIntel;
import com.fs.starfarer.api.campaign.econ.EconomyAPI;
import com.fs.starfarer.campaign.econ.Economy;
import com.fs.starfarer.campaign.econ.reach.ReachEconomyStepper;
import org.apache.log4j.Logger;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * The month's money for time the date jumped over.
 *
 * <p>The game splits a month's income and costs into ten economy ticks: commission stipends, colony income and
 * upkeep, salaries. Each tick adds a tenth to the monthly report, and the month's end pays what was added. Ticks
 * come from time that passes on this game's own map ({@code ReachEconomyStepper.nextFrame(days)}), not from the
 * date. The shared clock moves the date forward instead while a player is in a menu, docked, catching up, or
 * following someone's fast-forward ({@link ClockAccess}). The ticks for that time never came, but the month still
 * ended, so a 15,000 stipend paid a random number of tenths.
 *
 * <p>Now the days the date jumps go into the stepper's own count, and any tick they were due fires then. As in the
 * game, the month's last tick (and the payment) comes when the month changes. A tick fired this way reports to
 * everything that listens for ticks; the economy's own recalculation for that tick is left to the next real one.
 *
 * <p><b>Paused time</b> (docked, dialogs, battles, menus, the map paused; {@link DockedTime#takePausedTime}) ticks
 * too, so every month has its ten, but its days are counted: once the month is paid, its time-based part is scaled
 * to the share of the month the player was active. Following the host's fast-forward on the map counts as active.
 */
final class EconomyCatchUp {

    /** Was the last date jump our own paused time (battle, menu, docked)? Read by {@link RouteCatchUp} after. */
    private static boolean lastPaused;

    static boolean lastJumpWasPaused() {
        return lastPaused;
    }

    private static final Logger log = Global.getLogger(EconomyCatchUp.class);
    /** At most this many ticks in one jump: a month's worth. */
    private static final int MAX_TICKS = 10;

    private static boolean tried;
    private static MethodHandle getElapsed, setElapsed, getUntilNext, getIterLeft, setIterLeft, getState, endOfStep;

    private EconomyCatchUp() {
    }

    private static boolean ready() {
        if (tried) return getElapsed != null;
        tried = true;
        try {
            Class<?> c = ReachEconomyStepper.class;
            MethodHandles.Lookup l = MethodHandles.privateLookupIn(c, MethodHandles.lookup());
            Class<?> state = l.findClass(c.getName() + "$State");
            getElapsed = l.findGetter(c, "elapsed", float.class);
            setElapsed = l.findSetter(c, "elapsed", float.class);
            getUntilNext = l.findGetter(c, "untilNext", float.class);
            getIterLeft = l.findGetter(c, "iterLeft", int.class);
            setIterLeft = l.findSetter(c, "iterLeft", int.class);
            getState = l.findGetter(c, "state", state);
            endOfStep = l.findVirtual(c, "doEndOfStepStuff", MethodType.methodType(void.class, int.class));
        } catch (Throwable t) {
            getElapsed = null;
            log.warn("[MultiSector] the economy can't catch up on skipped days here (" + t
                    + "): monthly income may be short after time in menus");
        }
        return getElapsed != null;
    }

    /**
     * The date is about to jump forward by this many days with no frames in between. Call before the date
     * changes, so ticks still due in this month are this month's.
     */
    static void skipped(float days) {
        lastPaused = false;
        if (!(days > 0f)) return;
        lastPaused = DockedTime.takePausedTime();
        if (lastPaused) {
            DockedTime.docked(days);
            if (days >= 0.5f) {
                log.info(String.format(java.util.Locale.ROOT,
                        "[MultiSector] %.1f days paused: counted off this month's income and costs at its end", days));
            }
        }
        if (!ready()) return;
        try {
            EconomyAPI e = Global.getSector().getEconomy();
            if (!(e instanceof Economy)) return;
            ReachEconomyStepper st = ((Economy) e).getStepper();
            if (st == null) return;
            float elapsed = (float) getElapsed.invoke(st) + days;
            float until = (float) getUntilNext.invoke(st);
            int left = (int) getIterLeft.invoke(st);
            boolean waiting = "WAITING".equals(((Enum<?>) getState.invoke(st)).name());
            int perMonth = (int) Global.getSettings().getFloat("economyIterPerMonth");
            int fired = 0;
            // Our time was paused: the colony crisis meter waits with us (it gains a share of the month on each
            // tick). Capped where it is while those ticks run, so it can't climb or set off a stage; it can fall.
            HostileActivityEventIntel ha = lastPaused ? HostileActivityEventIntel.get() : null;
            int cap = -1, max = -1;
            if (ha != null && !ha.isEnded()) {
                max = ha.getMaxProgress();
                cap = ha.getProgress();
                ha.setMaxProgress(Math.max(cap, 1));
            }
            try {
                // While it's working on a tick (a few frames), the elapsed days just wait for the next one.
                while (waiting && until > 0f && elapsed >= until && left > 1 && fired < MAX_TICKS) {
                    elapsed -= until;
                    left--;
                    setIterLeft.invoke(st, left);
                    endOfStep.invoke(st, perMonth - left - 1);
                    fired++;
                }
            } finally {
                if (max >= 0) {
                    ha.setMaxProgress(max);
                    if (fired > 0) {
                        log.info("[MultiSector] colony crisis meter held at " + cap + " for the " + fired
                                + " tick(s) of paused time (now " + ha.getProgress() + ")");
                    }
                }
            }
            setElapsed.invoke(st, elapsed);
            if (fired > 0) {
                log.info(String.format(java.util.Locale.ROOT,
                        "[MultiSector] the date jumped %.1f days: %d economy tick(s) it skipped counted now (%d left this month)",
                        days, fired, left));
            }
        } catch (Throwable t) {
            log.warn("[MultiSector] couldn't count the economy's skipped days", t);
            getElapsed = null; // once is enough
        }
    }
}
