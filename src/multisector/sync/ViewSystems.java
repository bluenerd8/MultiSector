package multisector.sync;

import com.fs.starfarer.api.Global;
import org.apache.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Which mods' ship systems the battle view may switch on, learnt from crashes.
 *
 * <p>A mod's system script can't be checked before it runs. The view switches on the self-contained kinds
 * (stat, engine, shield and reload systems), and the first time each one runs it's written down as "trying" in a
 * common file. Three seconds later it's "ok". A game that crashed in between starts with that system still
 * "trying": it goes on the "bad" list, and the view shows it without switching it on from then on (the ship
 * still moves with the leader's stream). Deleting the file forgets all of it.
 */
public final class ViewSystems {

    private static final Logger log = Global.getLogger(ViewSystems.class);
    static final String FILE = "multisector_view_systems";
    private static final long SETTLE_MS = 3000L;

    private static final Set<String> bad = new HashSet<String>();
    private static final Set<String> ok = new HashSet<String>();
    private static final Map<String, Long> trying = new HashMap<String, Long>();
    private static boolean loaded;

    private ViewSystems() {
    }

    /** Game start: a system still "trying" from last time was running when the game crashed. */
    public static synchronized void load() {
        loaded = true;
        try {
            String t = Global.getSettings().readTextFileFromCommon(FILE);
            if (t == null || t.trim().isEmpty()) return;
            JSONObject j = new JSONObject(t);
            addAll(j.optJSONArray("bad"), bad);
            addAll(j.optJSONArray("ok"), ok);
            Set<String> crashed = new HashSet<String>();
            addAll(j.optJSONArray("trying"), crashed);
            crashed.removeAll(ok);
            if (!crashed.isEmpty()) {
                bad.addAll(crashed);
                log.warn("[MultiSector] battle view: the game closed while it first showed ship system(s) " + crashed
                        + "; they're shown without switching on from now on (delete " + FILE + " in saves/common to retry)");
                save();
            }
        } catch (Exception e) {
            log.info("[MultiSector] battle view: couldn't read " + FILE + ": " + e);
        }
    }

    static synchronized boolean isBad(String id) {
        if (!loaded) load();
        return bad.contains(id);
    }

    /** About to switch a mod's system on in the view: noted first, in case it takes the game down. */
    static synchronized void switchingOn(String id) {
        if (ok.contains(id) || trying.containsKey(id)) return;
        trying.put(id, System.currentTimeMillis());
        log.info("[MultiSector] battle view: switching on mod ship system " + id + " for the first time");
        save();
    }

    /** Every view frame: systems that have run a while without trouble are fine. */
    static synchronized void tick() {
        if (trying.isEmpty()) return;
        long now = System.currentTimeMillis();
        boolean changed = false;
        for (java.util.Iterator<Map.Entry<String, Long>> it = trying.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, Long> e = it.next();
            if (now - e.getValue() < SETTLE_MS) continue;
            ok.add(e.getKey());
            it.remove();
            changed = true;
            log.info("[MultiSector] battle view: mod ship system " + e.getKey() + " runs fine in the view");
        }
        if (changed) save();
    }

    private static void save() {
        try {
            JSONObject j = new JSONObject();
            j.put("bad", new JSONArray(bad));
            j.put("ok", new JSONArray(ok));
            j.put("trying", new JSONArray(trying.keySet()));
            Global.getSettings().writeTextFileToCommon(FILE, j.toString());
        } catch (Exception e) {
            log.info("[MultiSector] battle view: couldn't write " + FILE + ": " + e);
        }
    }

    private static void addAll(JSONArray a, Set<String> into) {
        if (a == null) return;
        for (int i = 0; i < a.length(); i++) {
            String s = a.optString(i, "");
            if (!s.isEmpty()) into.add(s);
        }
    }
}
