package multisector.sync;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.BattleObjectiveAPI;
import org.apache.log4j.Logger;
import org.json.JSONObject;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;

/**
 * An objective's capture in progress (who is taking it, how far along, which way), which the API doesn't
 * expose: the game's own {@code BattleObjective} keeps it in fields named {@code capOwner}, {@code capProgress} and
 * {@code capDir}. Read on the leader's game and copied onto the view's, through method handles (allowed; the
 * game refuses mod classes that use java.lang.reflect). If that's not possible, only who holds each objective is
 * shown, which the API covers.
 */
final class Capture {

    private static final Logger log = Global.getLogger(Capture.class);
    private static final String[] NAMES = {"capOwner", "capProgress", "capDir"};
    private static final Class<?>[] TYPES = {int.class, float.class, float.class};
    private static final String[] KEYS = {"co", "cp", "cd"};

    private static MethodHandle[] get;
    private static MethodHandle[] set;
    private static boolean tried;

    private Capture() {
    }

    private static synchronized boolean ready() {
        if (tried) return get != null;
        tried = true;
        try {
            Class<?> c = com.fs.starfarer.combat.entities.BattleObjective.class;
            MethodHandles.Lookup l = MethodHandles.privateLookupIn(c, MethodHandles.lookup());
            MethodHandle[] g = new MethodHandle[NAMES.length];
            MethodHandle[] s = new MethodHandle[NAMES.length];
            for (int i = 0; i < NAMES.length; i++) {
                g[i] = l.findGetter(c, NAMES[i], TYPES[i]);
                s[i] = l.findSetter(c, NAMES[i], TYPES[i]);
            }
            get = g;
            set = s;
        } catch (Throwable t) {
            log.info("[MultiSector] battle view: objectives' capture bars can't be copied (" + t + "); who holds them is");
        }
        return get != null;
    }

    /** Leader: the capture in progress, into the objective's message. */
    static void read(BattleObjectiveAPI o, JSONObject into) {
        if (!(o instanceof com.fs.starfarer.combat.entities.BattleObjective) || !ready()) return;
        try {
            into.put(KEYS[0], (int) get[0].invoke(o));
            into.put(KEYS[1], (double) (float) get[1].invoke(o));
            into.put(KEYS[2], (double) (float) get[2].invoke(o));
        } catch (Throwable ignored) {
            // owner only
        }
    }

    /** View: the leader's capture in progress, onto our objective. */
    static void write(BattleObjectiveAPI o, JSONObject from) {
        if (!from.has(KEYS[1]) || !(o instanceof com.fs.starfarer.combat.entities.BattleObjective) || !ready()) return;
        try {
            set[0].invoke(o, from.optInt(KEYS[0], o.getOwner()));
            set[1].invoke(o, (float) from.optDouble(KEYS[1], 0));
            set[2].invoke(o, (float) from.optDouble(KEYS[2], 0));
        } catch (Throwable ignored) {
            // owner only
        }
    }
}
