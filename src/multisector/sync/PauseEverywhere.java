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
 * The pause-everywhere key, Ctrl+Space: anyone, anywhere (the map, a menu or dialog, a battle) stops the whole
 * game for everyone, battles included, and anyone presses it again to resume.
 *
 * <p>It's the shared clock's pause with a flag on it ({@link ClockState#EVERYWHERE}), so everything that follows
 * the shared pause on the map already stops. Battles don't follow the clock, so in every battle during a session
 * (our own, a joint one, or our view of a friend's) the game is held paused while the flag is on, and let go
 * when it's off. A pause from the map's own pause key stays a map pause: battles go on.
 */
public final class PauseEverywhere {

    private static final Logger log = Global.getLogger(PauseEverywhere.class);
    private static final Color GRAY = new Color(170, 170, 170);
    private static final Color GOLD = new Color(255, 200, 80);

    private static boolean keyWasDown;
    /** We paused this battle for it (so we let it go again, and only then). */
    private static CombatEngineAPI pausedEngine;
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

    /** True while the game is paused everywhere, battles included. */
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

    /** Every battle frame during a session: the key, and holding the battle paused while it's on. */
    static void combatFrame(CombatEngineAPI engine) {
        Session s = Session.get();
        if (s.getState() != Session.State.HOSTING && s.getState() != Session.State.CONNECTED) return;
        boolean ctrl = Keyboard.isKeyDown(Keyboard.KEY_LCONTROL) || Keyboard.isKeyDown(Keyboard.KEY_RCONTROL);
        boolean down = ctrl && Keyboard.isKeyDown(Keyboard.KEY_SPACE);
        boolean pressed = down && !keyWasDown;
        keyWasDown = down;
        if (pressed) {
            boolean now = toggle(s);
            say(engine, now ? "Paused everything for everyone (Ctrl+Space resumes)" : "Resuming the game for everyone", GOLD);
            pendingOn = now;
            pendingUntil = System.nanoTime() + 3_000_000_000L;
            wasOn = now;
            if (now) hold(engine); // at once, not when the host's word comes back
            else release(engine);
            return;
        }
        boolean on = isOn(s);
        if (System.nanoTime() - pendingUntil < 0) {
            if (on == pendingOn) pendingUntil = 0; // the host's clock agrees
            else on = pendingOn;
        }
        if (on) {
            if (!wasOn) say(engine, who(s) + " paused the game everywhere (Ctrl+Space resumes)", GOLD);
            hold(engine);
        } else {
            if (wasOn) say(engine, "The game goes on", GRAY);
            release(engine);
        }
        wasOn = on;
    }

    private static void hold(CombatEngineAPI engine) {
        if (!engine.isPaused()) engine.setPaused(true);
        pausedEngine = engine;
    }

    private static void release(CombatEngineAPI engine) {
        if (pausedEngine != engine) return;
        pausedEngine = null;
        if (engine.isPaused()) engine.setPaused(false);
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
