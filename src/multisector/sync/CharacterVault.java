package multisector.sync;

import com.fs.starfarer.api.Global;
import multisector.character.CharacterExporter;
import multisector.net.Session;
import org.apache.log4j.Logger;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Every friend's character, kept inside the host's save, so the world and
 * its players go back together when the host loads an older save.
 *
 * <ul>
 * <li><b>Which character is which:</b> each has its own id
 *     ({@code characterId}), made once when it's made and carried in every
 *     export. Nothing about the player or their PC is needed: on joining,
 *     they pick their character from the ones the host's save has
 *     ({@code CharacterChooser}).</li>
 * <li><b>A friend's game</b> exports its character every 30 seconds (on the
 *     map) and on every save, and sends it to the host when it changed:
 *     {@code {"k":"chr","id":...,"d":...}}.</li>
 * <li><b>The host</b> keeps the newest of each in the save's persistent data,
 *     by character id, noting who played it last. Its next save has them all.
 *     A character another connected player is playing is refused
 *     ({@code {"k":"chrno","by":...,"name":...}}): two players can't be the
 *     same captain at once. That player is told, and disconnected, to pick
 *     another.</li>
 * </ul>
 */
public final class CharacterVault {

    private static final Logger log = Global.getLogger(CharacterVault.class);
    static final String KEY = "multisector_characters";
    /** How often our character is checked and, if it changed, sent: the host's saves have it this fresh. */
    private static final long EVERY_NANOS = 30_000_000_000L;

    private static long next;
    private static String lastSent = "";
    /** Host: character id -> the player id playing it this session. */
    private static final Map<String, Integer> playing = new HashMap<String, Integer>();

    private CharacterVault() {
    }

    static void forget() {
        playing.clear();
        lastSent = "";
        next = 0;
    }

    /** Friend: every 30 s, our character to the host if it changed (the first time as soon as we've joined). */
    static void frame(Session s) {
        if (s.getState() != Session.State.CONNECTED || !SessionGuard.joinedWorld()) {
            lastSent = ""; // a new connection sends it again, whatever got through before
            next = 0;
            return;
        }
        if (multisector.ui.CharacterChooser.isPending()) return; // no character of ours in this copy yet
        if (!ClockSync.isMapView()) return; // not mid-battle or mid-dialog
        long now = System.nanoTime();
        if (next != 0 && now - next < 0) return;
        next = now + EVERY_NANOS;
        SessionGuard.exportCharacter("for the host's save"); // sends it, below
    }

    /** Friend: our character file was just written; the host gets it if it changed. */
    public static void exported() {
        Session s = Session.get();
        if (s.getState() != Session.State.CONNECTED || !SessionGuard.joinedWorld()) return;
        try {
            String text = Global.getSettings().readTextFileFromCommon(
                    CharacterExporter.worldFile(Global.getSector().getSeedString()));
            if (text == null || text.isEmpty()) return;
            JSONObject d = new JSONObject(text);
            String id = d.optString("characterId", "");
            if (id.isEmpty()) return;
            String withoutTime = strip(d);
            if (withoutTime.equals(lastSent)) return;
            s.sendSocialTo(Session.hostId(), new JSONObject().put("k", "chr").put("id", id).put("d", text).toString());
            lastSent = withoutTime;
            log.info("[MultiSector] sent our character to the host's save (" + text.length() / 1024 + " KB)");
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't send our character to the host", e);
        }
    }

    /** Host: a friend's character, kept for the next save. */
    static void received(Session s, Session.PlayerMessage m, JSONObject j) {
        if (s.getState() != Session.State.HOSTING) return;
        try {
            String text = j.optString("d", "");
            JSONObject d = new JSONObject(text);
            String id = d.optString("characterId", "");
            if (id.isEmpty() || !id.equals(j.optString("id"))) return;
            if (!Global.getSector().getSeedString().equals(d.optString("sourceWorld"))) return;
            Integer other = playing.get(id);
            if (other != null && other != m.from && s.isPlayerHere(other)) {
                String by = s.playerName(other);
                log.info("[MultiSector] " + m.fromName + " picked " + name(d) + ", whom " + by + " is playing: refused");
                s.sendSocialTo(m.from, new JSONObject().put("k", "chrno").put("by", by).put("name", name(d)).toString());
                return;
            }
            playing.put(id, m.from);
            Map<String, String> all = all(true);
            String had = all.get(id);
            if (had != null && new JSONObject(had).optLong("exportedAt") > d.optLong("exportedAt")) return;
            d.put("lastPlayer", m.fromName == null ? "" : m.fromName.trim());
            all.put(id, d.toString());
            Ledger.noteCharacter(m.fromName); // for the host's join check
            if (had == null) log.info("[MultiSector] keeping " + m.fromName + "'s character " + name(d) + " in our save");
        } catch (Exception e) {
            log.warn("[MultiSector] bad character from " + m.fromName + ": " + e);
        }
    }

    /**
     * Host, just before every save (before the players' fleets are taken off the map): where each friend who's
     * on is right now goes into their character, from their fleet on our map. Their own copy is sent every two
     * minutes at most, so without this a save could keep them where they were a while ago.
     */
    public static void beforeSave() {
        Session s = Session.get();
        if (s.getState() != Session.State.HOSTING || playing.isEmpty()) return;
        Map<String, String> all = all(false);
        if (all == null) return;
        for (Map.Entry<String, Integer> e : playing.entrySet()) {
            int pid = e.getValue();
            if (!s.isPlayerHere(pid)) continue;
            com.fs.starfarer.api.campaign.CampaignFleetAPI f = PuppetManager.fleetOf(pid);
            String text = all.get(e.getKey());
            if (f == null || f.getContainingLocation() == null || text == null) continue;
            try {
                JSONObject d = new JSONObject(text);
                com.fs.starfarer.api.campaign.LocationAPI loc = f.getContainingLocation();
                d.put("where", new JSONObject()
                        .put("loc", loc.isHyperspace() ? multisector.net.FleetState.HYPERSPACE : loc.getId())
                        .put("x", f.getLocation().x).put("y", f.getLocation().y));
                all.put(e.getKey(), d.toString());
            } catch (Exception ex) {
                log.warn("[MultiSector] couldn't note where " + s.playerName(pid) + " is for the save", ex);
            }
        }
    }

    /** Friend: the host refused our character: someone else is playing it. */
    static void refused(Session s, Session.PlayerMessage m, JSONObject j) {
        if (s.getState() != Session.State.CONNECTED || m.from != Session.hostId()) return;
        String msg = j.optString("by") + " is already playing " + j.optString("name") + " in this session. "
                + "Two players can't be the same captain at once: you've been disconnected. Get a fresh copy (F8) "
                + "and pick another character, or a new one.";
        log.warn("[MultiSector] " + msg);
        s.notice(msg);
        s.stop();
    }

    /** Every character the host's save has, most recently played first. */
    public static List<JSONObject> characters() {
        List<JSONObject> out = new ArrayList<JSONObject>();
        Map<String, String> all = all(false);
        if (all == null) return out;
        for (String text : all.values()) {
            try {
                JSONObject d = new JSONObject(text);
                if (!d.optString("characterId", "").isEmpty()) out.add(d);
            } catch (Exception ignored) {
                // a damaged entry is left out, never shown half-read
            }
        }
        Collections.sort(out, new Comparator<JSONObject>() {
            public int compare(JSONObject a, JSONObject b) {
                return Long.compare(b.optLong("exportedAt"), a.optLong("exportedAt"));
            }
        });
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> all(boolean create) {
        Object o = Global.getSector().getPersistentData().get(KEY);
        if (o instanceof Map) return (Map<String, String>) o;
        if (!create) return null;
        Map<String, String> m = new HashMap<String, String>();
        Global.getSector().getPersistentData().put(KEY, m);
        return m;
    }

    static String name(JSONObject d) {
        JSONObject ch = d.optJSONObject("character");
        return ch == null ? "" : (ch.optString("first", "") + " " + ch.optString("last", "")).trim();
    }

    private static String strip(JSONObject d) throws Exception {
        JSONObject c = new JSONObject(d.toString());
        c.remove("exportedAt");
        return c.toString();
    }
}
