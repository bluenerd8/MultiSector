package multisector;

import com.fs.starfarer.api.GameState;
import com.fs.starfarer.api.Global;
import multisector.net.Session;
import org.apache.log4j.Logger;

/**
 * Why the game closed, for crash reports: a closing game says so in its log, with what it was doing; one that
 * crashes in native code (graphics driver, sound, out of memory in the JVM itself) or is killed doesn't. So a log
 * that ends without "[MultiSector] the game is closing" points at an hs_err_pid file in the Starsector folder.
 *
 * <p>Also logs any exception that ends a thread without being caught, with the thread's name, before the
 * game's own handler (kept and called) sees it.
 *
 * <p>Its own class, loaded in a try: if the game doesn't let mods use these, only this is skipped.
 */
final class ShutdownNote {

    private static final Logger log = Global.getLogger(ShutdownNote.class);
    private static boolean installed;

    private ShutdownNote() {
    }

    static void install() {
        if (installed) return;
        installed = true;
        Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
            public void run() {
                try {
                    Session s = Session.get();
                    GameState st = Global.getCurrentState();
                    log.info("[MultiSector] the game is closing (" + st + (s.isActive() ? ", in a session as "
                            + s.getState() : ", not in a session") + "). A log without this line ended in a crash or kill.");
                } catch (Throwable t) {
                    log.info("[MultiSector] the game is closing");
                }
            }
        }, "MultiSector-shutdown-note"));
        final Thread.UncaughtExceptionHandler before = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            public void uncaughtException(Thread t, Throwable e) {
                try {
                    log.error("[MultiSector] uncaught in thread " + t.getName() + ": " + e, e);
                } catch (Throwable ignored) {
                    // the game's own handler still runs
                }
                if (before != null) before.uncaughtException(t, e);
            }
        });
        log.info("[MultiSector] watching for the game closing (for crash reports)");
    }
}
