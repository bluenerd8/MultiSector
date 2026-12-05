package multisector.sync;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import multisector.net.Session;
import multisector.ui.MultiSectorConfig;
import org.apache.log4j.Logger;
import org.json.JSONObject;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One story for everyone ({@code shareStoryProgress}): the sector memory flags that the game's story quests run on
 * are kept the same on every game. A quest stage reached on any player's game is reached on every game that has the
 * quest, and a quest finished by anyone is finished for everyone (the game won't offer it again).
 *
 * <p>Flags only ever get set, never taken away, so progress can't go backwards. Each game sends the story flags it
 * set or changed ("storyflags"); the host relays them, and every game sets them. The host sends all of them now and
 * then, for anyone who missed some.
 *
 * <p>Not shared: "can use gates" ({@code $gatesActive}, {@code $playerCanUseGates}), which in the game means "has a
 * working Janus Device", each player's own.
 */
final class StoryFlags {

    private static final Logger log = Global.getLogger(StoryFlags.class);
    private static final long SCAN_NANOS = 2_000_000_000L;
    private static final long ALL_NANOS = 60_000_000_000L;

    /** The game's story lines, by the start of their flags. */
    private static final List<String> PREFIXES = Arrays.asList(
            "$ga", "$GAATG", // Galatia Academy
            "$sd", "$askonia", "$sindrianDiktat", // the Sindrian Diktat
            "$bffi_", "$lke_", "$lpp_", "$locr", "$anh_", // Luddic stories, A New Hope
            "$pk_", "$affk_", "$soe_", // the planetkiller, Kanta, the Sword of Eventide
            "$canScanGates", "$numGatesScanned");
    private static final Set<String> NOT_SHARED = new HashSet<String>(Arrays.asList("$gatesActive", "$playerCanUseGates"));

    /** What we last saw or set, by key. */
    private static final Map<String, String> known = new HashMap<String, String>();
    private static boolean started;
    private static long nextScan, nextAll;

    private StoryFlags() {
    }

    static void forget() {
        known.clear();
        started = false;
    }

    static boolean handles(String w) {
        return "storyflags".equals(w);
    }

    static boolean isStory(String key) {
        if (key == null || NOT_SHARED.contains(key)) return false;
        for (String p : PREFIXES) if (key.startsWith(p)) return true;
        return false;
    }

    static void frame(Session s, long now) throws Exception {
        if (!MultiSectorConfig.isShareStoryProgress() || now - nextScan < 0) return;
        nextScan = now + SCAN_NANOS;
        MemoryAPI g = Global.getSector().getMemoryWithoutUpdate();
        JSONObject changed = new JSONObject();
        JSONObject all = new JSONObject();
        for (String key : g.getKeys()) {
            if (!isStory(key)) continue;
            JSONObject v = encode(g.get(key));
            if (v == null) continue;
            all.put(key, v);
            String text = v.toString();
            String old = known.put(key, text);
            if (started && !text.equals(old)) changed.put(key, v);
        }
        boolean first = !started;
        started = true;
        if (first) return; // what came with this world: not news
        boolean host = s.getState() == Session.State.HOSTING;
        if (changed.length() > 0) {
            s.sendWorldEvent(new JSONObject().put("e", "world").put("w", "storyflags").put("f", changed).toString());
            log.info("[MultiSector] story progress here, sent to everyone: " + changed.names());
        } else if (host && now - nextAll > 0 && all.length() > 0) {
            s.sendWorldEvent(new JSONObject().put("e", "world").put("w", "storyflags").put("f", all).put("all", true).toString());
        }
        if (host && now - nextAll > 0) nextAll = now + ALL_NANOS;
    }

    static void apply(JSONObject j) throws Exception {
        if (!MultiSectorConfig.isShareStoryProgress()) return;
        JSONObject f = j.optJSONObject("f");
        if (f == null) return;
        MemoryAPI g = Global.getSector().getMemoryWithoutUpdate();
        int n = 0;
        StringBuilder keys = new StringBuilder();
        for (Iterator<?> it = f.keys(); it.hasNext(); ) {
            String key = (String) it.next();
            if (!isStory(key)) continue;
            JSONObject v = f.optJSONObject(key);
            Object value = decode(v);
            if (value == null) continue;
            WorldStory.flagArrived(key); // someone else's progress, not ours
            StoryRewards.remoteFlag(key); // nor is what we gain while it lands
            JSONObject mine = encode(g.get(key));
            if (mine != null && mine.toString().equals(v.toString())) continue;
            g.set(key, value);
            known.put(key, v.toString());
            n++;
            if (keys.length() < 300) keys.append(keys.length() == 0 ? "" : ", ").append(key);
        }
        if (n > 0) log.info("[MultiSector] story progress from another player: " + n + " flag(s) set here (" + keys + ")");
    }

    private static JSONObject encode(Object o) throws Exception {
        if (o instanceof Boolean) return new JSONObject().put("t", "b").put("v", o);
        if (o instanceof Integer) return new JSONObject().put("t", "i").put("v", o);
        if (o instanceof Long) return new JSONObject().put("t", "l").put("v", o);
        if (o instanceof Float || o instanceof Double) return new JSONObject().put("t", "f").put("v", ((Number) o).doubleValue());
        if (o instanceof String) return new JSONObject().put("t", "s").put("v", o);
        return null; // objects (people, fleets...) aren't shared
    }

    private static Object decode(JSONObject v) {
        if (v == null) return null;
        String t = v.optString("t");
        if ("b".equals(t)) return v.optBoolean("v");
        if ("i".equals(t)) return v.optInt("v");
        if ("l".equals(t)) return v.optLong("v");
        if ("f".equals(t)) return (float) v.optDouble("v");
        if ("s".equals(t)) return v.optString("v");
        return null;
    }
}
