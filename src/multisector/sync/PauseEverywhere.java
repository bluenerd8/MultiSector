package multisector.sync;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import multisector.net.ClockState;
import multisector.net.Session;
import multisector.net.SharedClock;
import org.apache.log4j.Logger;
import org.lwjgl.input.Keyboard;

import java.awt.Color;

/**
 * The pause-everywhere key, Ctrl+Space: anyone, anywhere (the map, a menu or dialog, a battle) stops the shared
 * game for everyone, and anyone presses it again to resume.
 *
 * <p>It's the shared clock's pause with a flag on it ({@link ClockState#EVERYWHERE}), so everything that follows
 * the shared pause on the map stops. Battles go on (from 0.1.62): a battle under way is never paused by it, ours,
 * a joint one, or our view of a friend's. In a battle the key still works, and says so when it changes.
 */
public final class PauseEverywhere {

    private static final Logger log = Global.getLogger(PauseEverywhere.class);
    private static final Color GRAY = new Color(170, 170, 170);
    private static final Color GOLD = new Color(255, 200, 80);

    private static boolean keyWasDown;
    private static boolean wasOn;
    /** Just pressed: what we asked for counts until the host's clock says so (or a few seconds pass). */
    private static boolean pendingOn;
    private static long pendingUntil;

    private PauseEverywhere() {
    }

    /** Pause everywhere, or resume if it already is. True if it's now paused. */
    static boolean toggle(Session s) {
        boolean on = isOn(s);
        if (s.getState() == Session.State.HOSTING) {
            SharedClock clock = s.getSharedClock();
            if (on) clock.setPaused(false, s.getMyId(), System.nanoTime());
            else clock.setPausedEverywhere(s.getMyId(), System.nanoTime());
        } else if (s.getState() == Session.State.CONNECTED) {
            if (on) s.requestPause(false);
            else s.requestPauseEverywhere();
        } else {
            return false;
        }
        log.info("[MultiSector] pause-everywhere key: " + (on ? "resume" : "pause") + " for everyone");
        return !on;
    }

    /** True while the game is paused everywhere (the map; battles go on). */
    static boolean isOn(Session s) {
        if (s.getState() == Session.State.HOSTING) return s.getSharedClock().isPausedEverywhere();
        if (s.getState() == Session.State.CONNECTED) {
            ClockState.Received r = s.getRemoteClock();
            return r != null && r.state.isEverywhere();
        }
        return false;
    }

    private static String who(Session s) {
        int by;
        if (s.getState() == Session.State.HOSTING) by = s.getSharedClock().getChangedBy();
        else {
            ClockState.Received r = s.getRemoteClock();
            by = r == null ? -1 : r.state.changedBy;
        }
        if (by < 0 || by == s.getMyId()) return by == s.getMyId() ? "You" : "Someone";
        return s.playerName(by);
    }

    /** Every battle frame during a session: the key, and a word when the pause starts or ends (the battle goes on). */
    static void combatFrame(CombatEngineAPI engine) {
        Session s = Session.get();
        if (s.getState() != Session.State.HOSTING && s.getState() != Session.State.CONNECTED) return;
        boolean ctrl = Keyboard.isKeyDown(Keyboard.KEY_LCONTROL) || Keyboard.isKeyDown(Keyboard.KEY_RCONTROL);
        boolean down = ctrl && Keyboard.isKeyDown(Keyboard.KEY_SPACE);
        boolean pressed = down && !keyWasDown;
        keyWasDown = down;
        if (pressed) {
            boolean now = toggle(s);
            say(engine, now ? "Paused the map for everyone; battles go on (Ctrl+Space resumes)" : "Resuming the game for everyone", GOLD);
            pendingOn = now;
            pendingUntil = System.nanoTime() + 3_000_000_000L;
            wasOn = now;
            return;
        }
        boolean on = isOn(s);
        if (System.nanoTime() - pendingUntil < 0) {
            if (on == pendingOn) pendingUntil = 0; // the host's clock agrees
            else on = pendingOn;
        }
        if (on && !wasOn) say(engine, who(s) + " paused the map everywhere; this battle goes on (Ctrl+Space resumes)", GOLD);
        if (!on && wasOn) say(engine, "The game goes on", GRAY);
        wasOn = on;
    }

    private static void say(CombatEngineAPI engine, String text, Color c) {
        try {
            if (engine.getCombatUI() != null) engine.getCombatUI().addMessage(1, c, text);
        } catch (RuntimeException ignored) {
            // the log has it
        }
        log.info("[MultiSector] " + text);
    }
}
