package multisector.sync;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import multisector.net.Session;
import org.apache.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The host's join check: each friend's progress as the host keeps it, compared before they left and after they
 * came back. Built only from what already reaches the host, so it checks the real restore paths:
 * <ul>
 * <li>their <b>character file</b> ({@link CharacterVault}, every 30 s when it changes): character, level, story
 *     points, credits, ships, officers, AI cores and special items carried, standing, where they are, their
 *     colony crisis meter;</li>
 * <li>their <b>colony reports</b> ({@link ColonySync}, the record the host keeps on each colony): size, buildings,
 *     build queue, storage, stockpile, comm directory, admin, AI cores, items, improvements, free port, hazard pay;</li>
 * <li>their <b>world-bound record</b> ({@link WorldBound}): contacts and blueprints.</li>
 * </ul>
 * Every 15 s on the host, for each friend on: what the host has for them. Once a fresh character file has come
 * since they joined and a minute has passed, check 1 compares it with what the host had when they left; check 2,
 * five minutes in, compares what comes back late (colonies, crisis meter, faction). Differences are logged
 * ("join check N &lt;player&gt;: ...") and said in the host's chat. What the host has when they leave is kept in
 * the save ({@code multisector_ledger}), for the next join. Nothing here changes a game: it only tells.
 */
public final class Ledger {

    private static final Logger log = Global.getLogger(Ledger.class);
    private static final String KEY = "multisector_ledger";
    private static final long SCAN_NANOS = 15_000_000_000L;
    private static final long FIRST_CHECK_NANOS = 60_000_000_000L;
    private static final long SECOND_CHECK_NANOS = 300_000_000_000L;

    private static long nextScan;
    /** Friends on at the last scan, and when each joined. */
    private static final Map<String, Long> joinedAt = new HashMap<String, Long>();
    /** What the host had for each friend when they joined: the one to compare with. */
    private static final Map<String, JSONObject> leftWith = new HashMap<String, JSONObject>();
    private static final Map<String, Integer> checksDone = new HashMap<String, Integer>();
    /** When each record last arrived from a friend's game (host's clock). */
    private static final Map<String, Long> charAt = new HashMap<String, Long>();
    private static final Map<String, Long> coloniesAt = new HashMap<String, Long>();
    private static final Map<String, Long> recordAt = new HashMap<String, Long>();
    private static final Map<String, String> lastLogged = new HashMap<String, String>();
    /** Newest record time already in each friend's kept progress. */
    private static final Map<String, Long> storedAt = new HashMap<String, Long>();
    /** Friends whose contacts and blueprints this join's checks have already compared. */
    private static final Set<String> recordChecked = new HashSet<String>();

    private Ledger() {
    }

    public static void forget() {
        nextScan = 0;
        joinedAt.clear();
        leftWith.clear();
        checksDone.clear();
        charAt.clear();
        coloniesAt.clear();
        recordAt.clear();
        lastLogged.clear();
        recordChecked.clear();
        storedAt.clear();
    }

    // ---------------------------------------------------------------- records arriving (host)

    /** A friend's character file just reached the host. */
    static void noteCharacter(String who) {
        if (who != null && !who.isEmpty()) charAt.put(who.trim(), System.nanoTime());
    }

    /** A colony report from its owner's game just reached the host. */
    static void noteColonies(String owner) {
        if (owner != null && !owner.isEmpty() && Session.get().getState() == Session.State.HOSTING) {
            coloniesAt.put(owner.trim(), System.nanoTime());
        }
    }

    /** A friend's contacts and blueprints record just reached the host. */
    static void noteRecord(String who) {
        if (who != null && !who.isEmpty()) recordAt.put(who.trim(), System.nanoTime());
    }

    // ---------------------------------------------------------------- the host's scan

    static void frame(Session s, long now) {
        if (s.getState() != Session.State.HOSTING) return;
        if (now - nextScan < 0) return;
        nextScan = now + SCAN_NANOS;
        try {
            Set<String> on = new HashSet<String>();
            for (Session.Player p : new ArrayList<Session.Player>(s.getPlayers())) {
                if (p.isHost || p.name == null || p.name.trim().isEmpty()) continue;
                on.add(p.name.trim());
            }
            joinedAt.keySet().retainAll(on); // left: their next join starts again
            JSONObject all = all();
            boolean changed = false;
            for (String who : on) {
                if (!joinedAt.containsKey(who)) {
                    joinedAt.put(who, now);
                    checksDone.put(who, 0);
                    recordChecked.remove(who);
                    JSONObject was = all.optJSONObject(who);
                    if (was != null && was.optJSONObject("last") != null) leftWith.put(who, was.optJSONObject("last"));
                    else leftWith.remove(who);
                }
                long since = joinedAt.get(who);
                boolean fresh = after(charAt, who, since);
                int done = checksDone.get(who);
                boolean due = (done == 0 && fresh && now - since >= FIRST_CHECK_NANOS)
                        || (done == 1 && now - since >= SECOND_CHECK_NANOS);
                long newest = Math.max(at(charAt, who), Math.max(at(coloniesAt, who), at(recordAt, who)));
                Long stored = storedAt.get(who);
                boolean news = fresh && (stored == null || newest - stored > 0);
                if (!due && !news) continue; // nothing new: the character files are big, not read for nothing
                JSONObject v = view(who);
                if (done == 0 && fresh && now - since >= FIRST_CHECK_NANOS) {
                    joinCheck(s, who, 1, leftWith.get(who), v, since);
                    checksDone.put(who, done = 1);
                }
                if (done == 1 && now - since >= SECOND_CHECK_NANOS) {
                    joinCheck(s, who, 2, leftWith.get(who), v, since);
                    checksDone.put(who, 2);
                }
                // Only what their game has sent since joining is theirs to keep: before that it's the old record.
                if (fresh) {
                    String text = describe(v);
                    if (!text.equals(lastLogged.get(who))) {
                        lastLogged.put(who, text);
                        log.info("[MultiSector] ledger " + who + ": " + text);
                    }
                    all.put(who, new JSONObject().put("last", v).put("day", Global.getSector().getClock().getDateString()));
                    storedAt.put(who, newest);
                    changed = true;
                }
            }
            if (changed) Global.getSector().getPersistentData().put(KEY, all.toString());
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't keep the players' progress for the join check", e);
        }
    }

    private static long at(Map<String, Long> at, String who) {
        Long t = at.get(who);
        return t == null ? Long.MIN_VALUE / 2 : t;
    }

    private static boolean after(Map<String, Long> at, String who, long since) {
        Long t = at.get(who);
        return t != null && t - since > 0;
    }

    private static JSONObject all() {
        try {
            Object o = Global.getSector().getPersistentData().get(KEY);
            return o instanceof String ? new JSONObject((String) o) : new JSONObject();
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    // ---------------------------------------------------------------- what the host has for one friend

    private static JSONObject view(String who) throws Exception {
        JSONObject d = new JSONObject();
        JSONObject ch = null;
        for (JSONObject c : CharacterVault.characters()) { // most recently played first
            if (who.equals(c.optString("lastPlayer", "").trim())) {
                ch = c;
                break;
            }
        }
        if (ch != null) {
            JSONObject p = ch.optJSONObject("character");
            d.put("character", CharacterVault.name(ch));
            d.put("level", p == null ? 0 : p.optInt("level"));
            d.put("story", p == null ? 0 : p.optInt("storyPoints"));
            d.put("credits", ch.optLong("credits"));
            JSONArray fleet = ch.optJSONArray("fleet"), officers = ch.optJSONArray("officers");
            d.put("ships", fleet == null ? 0 : fleet.length());
            d.put("officers", officers == null ? 0 : officers.length());
            List<Integer> lv = new ArrayList<Integer>();
            for (int i = 0; officers != null && i < officers.length(); i++) lv.add(officers.optJSONObject(i).optInt("level"));
            Collections.sort(lv, Collections.reverseOrder());
            d.put("officerLevels", lv.toString());
            long alpha = 0, beta = 0, gamma = 0, special = 0;
            JSONArray cargo = ch.optJSONArray("cargo");
            for (int i = 0; cargo != null && i < cargo.length(); i++) {
                JSONObject st = cargo.optJSONObject(i);
                long q = Math.round(st.optDouble("qty"));
                String id = st.optString("id");
                if ("special".equals(st.optString("type"))) special += q;
                else if ("alpha_core".equals(id)) alpha += q;
                else if ("beta_core".equals(id)) beta += q;
                else if ("gamma_core".equals(id)) gamma += q;
            }
            d.put("cores", alpha + "/" + beta + "/" + gamma).put("specialItems", special);
            JSONObject rel = ch.optJSONObject("relations"), standing = new JSONObject();
            if (rel != null) {
                for (java.util.Iterator<?> it = rel.keys(); it.hasNext(); ) {
                    String id = (String) it.next();
                    FactionAPI f = Global.getSector().getFaction(id);
                    if (f == null || !f.isShowInIntelTab() || id.startsWith("multisector_")) continue;
                    standing.put(id, Math.round(rel.optDouble(id) * 100));
                }
            }
            d.put("standing", standing);
            JSONObject where = ch.optJSONObject("where");
            if (where != null) d.put("pos", where);
            JSONObject crisis = ch.optJSONObject(Crises.KEY);
            d.put("crisis", crisis == null ? -1 : crisis.optInt("progress", -1));
        }
        FactionAPI fac = ColonySync.factionOfPlayer(who);
        d.put("faction", fac == null || fac.getDisplayName() == null ? "" : fac.getDisplayName());
        JSONObject rec = WorldBound.recordOf(who);
        if (rec != null) {
            List<String> contacts = new ArrayList<String>();
            JSONArray list = rec.optJSONArray("contacts");
            for (int i = 0; list != null && i < list.length(); i++) {
                JSONObject p = list.optJSONObject(i).optJSONObject("person");
                if (p != null) contacts.add((p.optString("first") + " " + p.optString("last")).trim());
            }
            Collections.sort(contacts);
            d.put("contacts", new JSONArray(contacts));
            JSONObject bp = rec.optJSONObject("bp");
            if (bp != null) {
                d.put("blueprints", len(bp, "ships") + "/" + len(bp, "weapons") + "/" + len(bp, "fighters") + "/" + len(bp, "mods"));
            }
        }
        JSONArray cols = new JSONArray();
        for (MarketAPI m : Global.getSector().getEconomy().getMarketsCopy()) {
            JSONObject[] kept = ColonySync.keptFor(m, who);
            if (kept == null) continue;
            JSONObject st = kept[0], storage = kept[1];
            JSONObject c = new JSONObject().put("name", m.getName()).put("id", m.getId())
                    .put("size", st.optInt("size", m.getSize()));
            int built = 0, building = 0, cores = 0, items = 0, improved = 0;
            JSONArray inds = st.optJSONArray("industries");
            for (int i = 0; inds != null && i < inds.length(); i++) {
                JSONObject o = inds.optJSONObject(i);
                if (o.optBoolean("building")) building++;
                else built++;
                if (!o.optString("core").isEmpty()) cores++;
                if (!o.optString("item").isEmpty()) items++;
                if (o.optBoolean("improved")) improved++;
            }
            c.put("industries", built).put("building", building).put("cores", cores).put("items", items).put("improved", improved);
            c.put("queue", len(st, "queue"));
            c.put("people", len(st, "people"));
            c.put("admin", st.optBoolean("adminSelf") ? "(self)"
                    : st.optJSONObject("admin") == null ? "" : CharacterVault.name(new JSONObject().put("character", st.optJSONObject("admin"))));
            c.put("freePort", st.optBoolean("freePort")).put("hazardPay", st.optBoolean("incentives"));
            if (storage != null) {
                c.put("storage", len(storage, "cargo")).put("storedShips", len(storage, "ships"));
                JSONObject stock = storage.optJSONObject("stockpile");
                if (stock != null) c.put("stockpile", len(stock, "cargo"));
            }
            cols.put(c);
        }
        d.put("colonies", cols);
        return d;
    }

    private static int len(JSONObject o, String key) {
        JSONArray a = o.optJSONArray(key);
        return a == null ? 0 : a.length();
    }

    private static String describe(JSONObject d) {
        StringBuilder b = new StringBuilder();
        b.append(d.optString("character", "?")).append(", level ").append(d.optInt("level"))
                .append(", ").append(d.optLong("credits")).append(" credits, ").append(d.optInt("story")).append(" story points, ")
                .append(d.optInt("ships")).append(" ships, ").append(d.optInt("officers")).append(" officers");
        b.append(" ").append(d.optString("officerLevels", "[]"));
        b.append("; AI cores ").append(d.optString("cores", "?")).append(", ").append(d.optLong("specialItems")).append(" special items");
        b.append("; blueprints ").append(d.optString("blueprints", "?")).append("; ")
                .append(d.optJSONArray("contacts") == null ? 0 : d.optJSONArray("contacts").length()).append(" contacts");
        if (!d.optString("faction").isEmpty()) b.append("; faction ").append(d.optString("faction"));
        int crisis = d.optInt("crisis", -1);
        b.append("; crisis meter ").append(crisis < 0 ? "none" : crisis + "/600");
        JSONArray cols = d.optJSONArray("colonies");
        for (int i = 0; cols != null && i < cols.length(); i++) {
            JSONObject c = cols.optJSONObject(i);
            b.append("; ").append(c.optString("name")).append(" size ").append(c.optInt("size"))
                    .append(" (").append(c.optInt("industries")).append(" buildings")
                    .append(c.optInt("building") > 0 ? ", " + c.optInt("building") + " being built" : "")
                    .append(c.optInt("queue") > 0 ? ", " + c.optInt("queue") + " queued" : "")
                    .append(", storage ").append(c.optInt("storage")).append(" stacks/").append(c.optInt("storedShips")).append(" ships")
                    .append(", stockpile ").append(c.optInt("stockpile")).append(" kinds")
                    .append(", ").append(c.optInt("people")).append(" people")
                    .append(", admin ").append(c.optString("admin"))
                    .append(c.optInt("cores") > 0 ? ", " + c.optInt("cores") + " AI cores" : "")
                    .append(c.optInt("items") > 0 ? ", " + c.optInt("items") + " items" : "")
                    .append(c.optInt("improved") > 0 ? ", " + c.optInt("improved") + " improved" : "")
                    .append(c.optBoolean("freePort") ? ", free port" : "")
                    .append(c.optBoolean("hazardPay") ? ", hazard pay" : "").append(")");
        }
        return b.toString();
    }

    // ---------------------------------------------------------------- comparing

    /** What came back against what they left with: every difference that matters, said. */
    private static void joinCheck(Session s, String who, int check, JSONObject left, JSONObject now, long since) {
        if (left == null) {
            log.info("[MultiSector] join check " + check + " " + who + ": nothing kept from before to compare (first time)");
            return;
        }
        List<String> diff = new ArrayList<String>();
        List<String> notYet = new ArrayList<String>();
        // The second check (five minutes in) only looks at what comes back late: by then play has moved the rest.
        boolean late = check >= 2;
        if (!late) {
            if (!left.optString("character").equals(now.optString("character"))) {
                diff.add("character " + now.optString("character") + ", was " + left.optString("character"));
            }
            num(diff, "level", left, now, 0);
            num(diff, "ships", left, now, 0);
            num(diff, "officers", left, now, 0);
            num(diff, "story points", left.optInt("story"), now.optInt("story"), 0);
            long c0 = left.optLong("credits"), c1 = now.optLong("credits");
            if (Math.abs(c1 - c0) > Math.max(10000, c0 / 20)) diff.add("credits " + c1 + ", was " + c0);
            same(diff, "officer levels", left, now, "officerLevels");
            same(diff, "AI cores (alpha/beta/gamma)", left, now, "cores");
            if (left.has("specialItems")) num(diff, "special items", left.optInt("specialItems"), now.optInt("specialItems"), 0);
            standing(diff, left.optJSONObject("standing"), now.optJSONObject("standing"));
            JSONObject p0 = left.optJSONObject("pos"), p1 = now.optJSONObject("pos");
            if (p0 != null && p1 != null) {
                double dist = Math.hypot(p1.optDouble("x") - p0.optDouble("x"), p1.optDouble("y") - p0.optDouble("y"));
                boolean samePlace = p0.optString("loc").equals(p1.optString("loc"));
                if (!samePlace || dist > 2000) {
                    diff.add("fleet in " + place(p1) + ", was " + place(p0)
                            + (samePlace ? String.format(Locale.ROOT, " (%.0f away)", dist) : ""));
                }
            }
        }
        // Contacts and blueprints: once, as soon as their game has sent its record since joining (check 1, else 2).
        if (!recordChecked.contains(who)) {
            if (after(recordAt, who, since)) {
                recordChecked.add(who);
                same(diff, "blueprints known (ships/weapons/fighters/hullmods)", left, now, "blueprints");
                if (left.has("contacts")) {
                    List<String> was = names(left.optJSONArray("contacts")), is = names(now.optJSONArray("contacts"));
                    List<String> missing = new ArrayList<String>(was);
                    missing.removeAll(is);
                    is.removeAll(was);
                    if (!missing.isEmpty()) diff.add("contacts missing: " + String.join(", ", missing));
                    if (!is.isEmpty()) diff.add("new contacts: " + String.join(", ", is));
                }
            } else {
                notYet.add("contacts and blueprints");
            }
        }
        if (late) {
            int k0 = left.optInt("crisis", -1), k1 = now.optInt("crisis", -1);
            if (k0 >= 0 && (k1 < 0 || k1 < k0 - 20)) diff.add("crisis meter " + (k1 < 0 ? "none" : k1 + "/600") + ", was " + k0 + "/600");
            if (!left.optString("faction").equals(now.optString("faction"))) {
                diff.add("faction " + now.optString("faction") + ", was " + left.optString("faction"));
            }
            colonies(diff, notYet, who, left.optJSONArray("colonies"), now.optJSONArray("colonies"), since);
        }
        String waiting = notYet.isEmpty() ? "" : " (nothing new from their game yet for: " + String.join(", ", notYet) + ")";
        if (diff.isEmpty()) {
            log.info("[MultiSector] join check " + check + " " + who + ": all as they left it" + waiting + " (" + describe(now) + ")");
            return;
        }
        String text = String.join("; ", diff);
        log.warn("[MultiSector] join check " + check + " " + who + ": not as they left it: " + text + waiting);
        s.notice("Join check: " + who + "'s game isn't as they left it: " + text + ".");
    }

    private static void colonies(List<String> diff, List<String> notYet, String who, JSONArray a, JSONArray b, long since) {
        boolean reported = after(coloniesAt, who, since);
        if (!reported && a != null && a.length() > 0) {
            // Nothing from their game since joining: the host's record is the one from before, so there's nothing to compare.
            notYet.add("colonies");
            return;
        }
        for (int i = 0; a != null && i < a.length(); i++) {
            JSONObject c0 = a.optJSONObject(i);
            JSONObject c1 = find(b, c0.optString("id"));
            String n = c0.optString("name");
            if (c1 == null) {
                diff.add(n + " isn't theirs any more");
                continue;
            }
            num(diff, n + " size", c0.optInt("size"), c1.optInt("size"), 0);
            num(diff, n + " buildings", c0.optInt("industries") + c0.optInt("building"),
                    c1.optInt("industries") + c1.optInt("building"), 0);
            num(diff, n + " build queue", c0.optInt("queue"), c1.optInt("queue"), 0);
            num(diff, n + " storage stacks", c0.optInt("storage"), c1.optInt("storage"), 0);
            num(diff, n + " stored ships", c0.optInt("storedShips"), c1.optInt("storedShips"), 0);
            num(diff, n + " stockpile kinds", c0.optInt("stockpile"), c1.optInt("stockpile"), 2);
            num(diff, n + " comm directory people", c0.optInt("people"), c1.optInt("people"), 0);
            if (!c0.optString("admin").equals(c1.optString("admin"))) {
                diff.add(n + " admin " + c1.optString("admin") + ", was " + c0.optString("admin"));
            }
            num(diff, n + " AI cores in buildings", c0.optInt("cores"), c1.optInt("cores"), 0);
            num(diff, n + " items in buildings", c0.optInt("items"), c1.optInt("items"), 0);
            num(diff, n + " improved buildings", c0.optInt("improved"), c1.optInt("improved"), 0);
            if (c0.optBoolean("freePort") != c1.optBoolean("freePort")) {
                diff.add(n + " free port " + (c1.optBoolean("freePort") ? "on" : "off"));
            }
            if (c0.optBoolean("hazardPay") != c1.optBoolean("hazardPay")) {
                diff.add(n + " hazard pay " + (c1.optBoolean("hazardPay") ? "on" : "off"));
            }
        }
        for (int i = 0; b != null && i < b.length(); i++) {
            JSONObject c1 = b.optJSONObject(i);
            if (find(a, c1.optString("id")) == null) diff.add(c1.optString("name") + " is theirs now (wasn't when they left)");
        }
    }

    private static String place(JSONObject p) {
        String loc = p.optString("loc");
        if (multisector.net.FleetState.HYPERSPACE.equals(loc)) return "hyperspace";
        com.fs.starfarer.api.campaign.LocationAPI l = Global.getSector().getStarSystem(loc);
        if (l == null) {
            for (com.fs.starfarer.api.campaign.StarSystemAPI sys : Global.getSector().getStarSystems()) {
                if (loc.equals(sys.getId())) return sys.getName();
            }
            return loc;
        }
        return l.getName();
    }

    private static void same(List<String> diff, String what, JSONObject a, JSONObject b, String key) {
        if (!a.has(key) || !b.has(key)) return; // not kept before this build, or not here yet
        if (!a.optString(key).equals(b.optString(key))) diff.add(what + " " + b.optString(key) + ", was " + a.optString(key));
    }

    private static List<String> names(JSONArray a) {
        List<String> out = new ArrayList<String>();
        for (int i = 0; a != null && i < a.length(); i++) out.add(a.optString(i));
        return out;
    }

    /** Standing with a faction moved by more than 5 points. */
    private static void standing(List<String> diff, JSONObject a, JSONObject b) {
        if (a == null || b == null) return;
        List<String> moved = new ArrayList<String>();
        for (java.util.Iterator<?> it = a.keys(); it.hasNext(); ) {
            String id = (String) it.next();
            if (!b.has(id)) continue;
            int x = a.optInt(id), y = b.optInt(id);
            if (Math.abs(x - y) <= 5) continue;
            FactionAPI f = Global.getSector().getFaction(id);
            moved.add((f == null ? id : f.getDisplayName()) + " " + y + ", was " + x);
        }
        if (!moved.isEmpty()) diff.add("standing: " + String.join(", ", moved));
    }

    private static JSONObject find(JSONArray list, String id) {
        for (int i = 0; list != null && i < list.length(); i++) {
            JSONObject o = list.optJSONObject(i);
            if (o != null && id.equals(o.optString("id"))) return o;
        }
        return null;
    }

    private static void num(List<String> diff, String key, JSONObject a, JSONObject b, int slack) {
        num(diff, key, a.optInt(key), b.optInt(key), slack);
    }

    private static void num(List<String> diff, String what, int was, int now, int slack) {
        if (Math.abs(now - was) > slack) diff.add(String.format(Locale.ROOT, "%s %d, was %d", what, now, was));
    }
}
