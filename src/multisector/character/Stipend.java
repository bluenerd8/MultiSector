package multisector.character;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignClockAPI;
import com.fs.starfarer.api.impl.campaign.tutorial.GalatianAcademyStipend;
import org.apache.log4j.Logger;

/**
 * A friend's own Galatia Academy stipend (15,000 a month for about three years, as the game gives a new
 * character who skips the tutorial).
 *
 * <p>A friend's copy of the host's world never keeps anything between sessions, and the host's own stipend is
 * taken out of it ({@code HostLeftovers}). So a friend's stipend travels with their character as the days it has
 * left ({@code gaStipendDaysLeft}), and is started again on the copy each time the character is brought in. It
 * pays exactly as the game's: into the month's income report, ending when its time is up or Ancyra is gone.
 */
public final class Stipend extends GalatianAcademyStipend {

    private static final Logger log = Global.getLogger(Stipend.class);
    static final String KEY = "gaStipendDaysLeft";

    private Stipend(float daysLeft) {
        super(); // listens for the month's end, as the game's does
        startTime = startFor(daysLeft);
    }

    private float daysLeft() {
        return DURATION - Global.getSector().getClock().getElapsedDaysSince(startTime);
    }

    /** The start time that leaves {@code daysLeft} days, in the clock's own units. */
    private static long startFor(float daysLeft) {
        CampaignClockAPI clock = Global.getSector().getClock();
        long now = clock.getTimestamp();
        long probe = 1_000_000_000L;
        float probeDays = clock.getElapsedDaysSince(now - probe);
        if (probeDays <= 0f) return now;
        double unitsPerDay = probe / (double) probeDays;
        float used = Math.max(0f, DURATION - daysLeft);
        return now - (long) (used * unitsPerDay);
    }

    /** Our stipend's days left on this game, or 0 if none. */
    static float current() {
        float left = 0f;
        for (Object o : Global.getSector().getListenerManager().getListeners(GalatianAcademyStipend.class)) {
            if (o instanceof Stipend) left = Math.max(left, ((Stipend) o).daysLeft());
        }
        return Math.max(0f, left);
    }

    /** A new character's stipend, as the game starts one when the tutorial is skipped. */
    static void startNew() {
        start(DURATION);
    }

    /** The character's stipend, if it has days left: started on this copy. */
    static void startFrom(org.json.JSONObject export) {
        float left = (float) export.optDouble(KEY, 0);
        if (left > 1f) start(left);
    }

    private static void start(float daysLeft) {
        try {
            Global.getSector().getListenerManager().removeListenerOfClass(Stipend.class);
            new Stipend(daysLeft);
            log.info("[MultiSector] our Galatia Academy stipend: " + (int) daysLeft + " days left");
        } catch (RuntimeException e) {
            log.warn("[MultiSector] couldn't start our Galatia Academy stipend", e);
        }
    }
}
