package multisector.sync;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.econ.SubmarketAPI;
import com.fs.starfarer.api.campaign.econ.Industry;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.impl.campaign.ids.Commodities;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.impl.campaign.ids.Submarkets;
import com.fs.starfarer.api.impl.campaign.intel.events.HostileActivityEventIntel;
import com.fs.starfarer.api.util.Misc;
import multisector.net.Session;
import org.apache.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Each friend's progress, kept by the host, so a friend's game can be checked from the host's log alone.
 *
 * <ul>
 * <li><b>Sent</b> by every friend ({@code {"e":"world","w":"ledger"}}): their character (level, credits, story
 *     points, ships, officers), their colonies (size, buildings, storage, stockpile, comm directory), their colony
 *     crisis meter and their faction's name. When it changes (credits to the nearest thousand), and every five
 *     minutes.</li>
 * <li><b>Kept</b> by the host, in its save ({@code multisector_ledger}): each friend's latest, also while away.
 *     Logged as "ledger &lt;player&gt;: ..." when it changes.</li>
 * <li><b>Join check</b>: a minute and five minutes after a friend's character is in, the host compares what came
 *     back with what they had when they left. Anything different is logged ("join check &lt;player&gt;: ...") and
 *     said in the host's chat; all kept is logged too.</li>
 * </ul>
 * Nothing here changes a game: it only tells.
 */
public final class Ledger {

    private static final Logger log = Global.getLogger(Ledger.class);
    private static final String W = "ledger";
    private static final String KEY = "multisector_ledger";
    private static final long SCAN_NANOS = 15_000_000_000L;
    private static final long FORCE_NANOS = 300_000_000_000L;
    private static final long FIRST_CHECK_NANOS = 60_000_000_000L;
    private static final long SECOND_CHECK_NANOS = 300_000_000_000L;

    private static long nextScan, lastSent, inSince;
    private static String sentKey;
    private static int checksSent;

    private Ledger() {
    }

    public static void forget() {
        nextScan = lastSent = inSince = 0;
        sentKey = null;
        checksSent = 0;
    }

    static boolean handles(String w) {
        return W.equals(w);
    }

    // ---------------------------------------------------------------- a friend's game: telling the host

    static void frame(Session s, long now) {
        if (s.getState() != Session.State.CONNECTED) return;
        if (now - nextScan < 0) return;
        nextScan = now + SCAN_NANOS;
        if (multisector.character.ProfileApplier.appliedFor() == null) {
            inSince = 0; // the copy still has the host's character
            return;
        }
        if (inSince == 0) inSince = now;
        try {
            JSONObject d = summary();
            String key = changeKey(d);
            int check = 0;
            if (checksSent == 0 && now - inSince >= FIRST_CHECK_NANOS) check = 1;
            else if (checksSent == 1 && now - inSince >= SECOND_CHECK_NANOS) check = 2;
            if (check == 0 && now - inSince < FIRST_CHECK_NANOS) return; // still coming back: not a report yet
            if (check == 0 && key.equals(sentKey) && now - lastSent < FORCE_NANOS) return;
            JSONObject j = new JSONObject().put("e", "world").put("w", W).put("p", s.getMyId()).put("d", d);
            if (check > 0) j.put("check", check);
            s.sendWorldEvent(j.toString());
            sentKey = key;
            lastSent = now;
            if (check > 0) {
                checksSent = check;
                log.info("[MultiSector] our progress for the host's join check " + check + ": " + describe(d));
            }
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't tell the host our progress", e);
        }
    }

    /** Ours, as the host keeps it. */
    private static JSONObject summary() throws Exception {
        JSONObject d = new JSONObject();
        CampaignFleetAPI pf = Global.getSector().getPlayerFleet();
        d.put("character", Global.getSector().getPlayerPerson().getNameString());
        d.put("level", Global.getSector().getPlayerStats().getLevel());
        d.put("story", Global.getSector().getPlayerStats().getStoryPoints());
        if (pf != null) {
            d.put("credits", Math.round(pf.getCargo().getCredits().get()));
            d.put("ships", pf.getFleetData().getNumMembers());
            d.put("officers", pf.getFleetData().getOfficersCopy().size());
            List<Integer> lv = new ArrayList<Integer>();
            for (com.fs.starfarer.api.characters.OfficerDataAPI o : pf.getFleetData().getOfficersCopy()) {
                lv.add(o.getPerson().getStats().getLevel());
            }
            java.util.Collections.sort(lv, java.util.Collections.reverseOrder());
            d.put("officerLevels", lv.toString());
            // Rare and irreplaceable: a small count catches a lot.
            CargoAPI cargo = pf.getCargo();
            d.put("cores", Math.round(cargo.getCommodityQuantity(Commodities.ALPHA_CORE)) + "/"
                    + Math.round(cargo.getCommodityQuantity(Commodities.BETA_CORE)) + "/"
                    + Math.round(cargo.getCommodityQuantity(Commodities.GAMMA_CORE)));
            int special = 0;
            for (com.fs.starfarer.api.campaign.CargoStackAPI st : cargo.getStacksCopy()) {
                if (!st.isNull() && st.isSpecialStack()) special += Math.round(st.getSize());
            }
            d.put("specialItems", special);
            if (pf.getContainingLocation() != null) {
                // Not a change by itself (it moves all the time): only compared at the join check.
                d.put("pos", new JSONObject().put("loc", FleetSync.locationId(pf.getContainingLocation()))
                        .put("name", pf.getContainingLocation().getName())
                        .put("x", Math.round(pf.getLocation().x)).put("y", Math.round(pf.getLocation().y)));
            }
        }
        com.fs.starfarer.api.campaign.FactionAPI me = Global.getSector().getPlayerFaction();
        d.put("blueprints", me.getKnownShips().size() + "/" + me.getKnownWeapons().size() + "/"
                + me.getKnownFighters().size() + "/" + me.getKnownHullMods().size());
        List<String> contacts = new ArrayList<String>();
        int missions = 0;
        for (com.fs.starfarer.api.campaign.comm.IntelInfoPlugin i : Global.getSector().getIntelManager().getIntel()) {
            if (i.isEnded() || i.isEnding()) continue;
            if (i instanceof com.fs.starfarer.api.impl.campaign.intel.contacts.ContactIntel) {
                com.fs.starfarer.api.impl.campaign.intel.contacts.ContactIntel c =
                        (com.fs.starfarer.api.impl.campaign.intel.contacts.ContactIntel) i;
                String st = c.getState() == null ? "" : c.getState().name();
                if (st.contains("POTENTIAL") || st.contains("LOST") || c.getPerson() == null) continue;
                contacts.add(c.getPerson().getNameString());
            } else if (i instanceof com.fs.starfarer.api.impl.campaign.missions.hub.BaseHubMission
                    || i instanceof com.fs.starfarer.api.impl.campaign.intel.BaseMissionIntel) {
                missions++;
            }
        }
        java.util.Collections.sort(contacts);
        d.put("contacts", new JSONArray(contacts)).put("missions", missions);
        JSONObject rep = new JSONObject();
        for (com.fs.starfarer.api.campaign.FactionAPI f : Global.getSector().getAllFactions()) {
            if (!f.isShowInIntelTab() || f.isPlayerFaction() || f.getId().startsWith("multisector_")) continue;
            rep.put(f.getId(), Math.round(f.getRelationship(Factions.PLAYER) * 100f));
        }
        d.put("standing", rep);
        try {
            d.put("debt", com.fs.starfarer.api.impl.campaign.shared.SharedData.getData().getPreviousReport().getDebt());
        } catch (RuntimeException ignored) {
            // no report yet
        }
        String fac = Global.getSector().getPlayerFaction().getDisplayName();
        d.put("faction", fac == null ? "" : fac);
        try {
            HostileActivityEventIntel ha = HostileActivityEventIntel.get();
            d.put("crisis", ha == null || ha.isEnded() ? -1 : ha.getProgress());
        } catch (RuntimeException e) {
            d.put("crisis", -1);
        }
        JSONArray cols = new JSONArray();
        for (MarketAPI m : Misc.getPlayerMarkets(false)) {
            if (m.isHidden() || !m.isPlayerOwned()) continue;
            JSONObject c = new JSONObject().put("name", m.getName()).put("id", m.getId()).put("size", m.getSize());
            int built = 0, building = 0;
            for (Industry ind : m.getIndustries()) {
                if (ind.isBuilding() && !ind.isUpgrading()) building++;
                else built++;
            }
            c.put("industries", built).put("building", building).put("queue", m.getConstructionQueue().getItems().size());
            SubmarketAPI st = m.getSubmarket(Submarkets.SUBMARKET_STORAGE);
            if (st != null && st.getCargo() != null) {
                c.put("storage", stacks(st.getCargo()));
                c.put("storedShips", st.getCargo().getMothballedShips() == null ? 0
                        : st.getCargo().getMothballedShips().getNumMembers());
            }
            SubmarketAPI local = m.getSubmarket(Submarkets.LOCAL_RESOURCES);
            if (local != null && local.getCargo() != null) c.put("stockpile", stacks(local.getCargo()));
            int people = 0;
            for (com.fs.starfarer.api.campaign.CommDirectoryEntryAPI e : m.getCommDirectory().getEntriesCopy()) {
                if (e.getEntryData() instanceof com.fs.starfarer.api.characters.PersonAPI) {
                    com.fs.starfarer.api.characters.PersonAPI p = (com.fs.starfarer.api.characters.PersonAPI) e.getEntryData();
                    String post = p.getPostId() == null ? "" : p.getPostId();
                    if (!post.contains("for_hire") && !post.contains("freelance") && !post.equals("mercenary")) people++;
                }
            }
            c.put("people", people);
            int cores = 0, items = 0, improved = 0;
            for (Industry ind : m.getIndustries()) {
                if (ind.getAICoreId() != null) cores++;
                if (ind.getSpecialItem() != null) items++;
                if (ind.isImproved()) improved++;
            }
            c.put("cores", cores).put("items", items).put("improved", improved);
            c.put("admin", m.getAdmin() == null ? "" : m.getAdmin() == Global.getSector().getPlayerPerson() ? "(self)"
                    : m.getAdmin().getNameString());
            c.put("freePort", m.isFreePort()).put("hazardPay", m.isImmigrationIncentivesOn());
            cols.put(c);
        }
        d.put("colonies", cols);
        return d;
    }

    private static int stacks(CargoAPI c) {
        int n = 0;
        for (com.fs.starfarer.api.campaign.CargoStackAPI st : c.getStacksCopy()) if (!st.isNull() && st.getSize() > 0) n++;
        return n;
    }

    /** What counts as a change: all of it, credits to the nearest thousand. */
    private static String changeKey(JSONObject d) throws Exception {
        JSONObject k = new JSONObject(d.toString());
        k.put("credits", Math.round(d.optLong("credits") / 1000.0));
        k.remove("pos");
        return k.toString();
    }

    private static String describe(JSONObject d) {
        StringBuilder b = new StringBuilder();
        b.append(d.optString("character")).append(", level ").append(d.optInt("level"))
                .append(", ").append(d.optLong("credits")).append(" credits, ").append(d.optInt("story")).append(" story points, ")
                .append(d.optInt("ships")).append(" ships, ").append(d.optInt("officers")).append(" officers");
        b.append(" ").append(d.optString("officerLevels", "[]"));
        b.append("; AI cores ").append(d.optString("cores", "?")).append(", ").append(d.optInt("specialItems")).append(" special items");
        b.append("; blueprints ").append(d.optString("blueprints", "?")).append("; ")
                .append(d.optJSONArray("contacts") == null ? 0 : d.optJSONArray("contacts").length()).append(" contacts, ")
                .append(d.optInt("missions")).append(" missions");
        if (d.optInt("debt") != 0) b.append("; debt ").append(d.optInt("debt"));
        JSONObject pos = d.optJSONObject("pos");
        if (pos != null) b.append("; at ").append(pos.optString("name"));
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

    // ---------------------------------------------------------------- the host: keeping and checking

    static void apply(JSONObject j) {
        Session s = Session.get();
        if (s.getState() != Session.State.HOSTING) return;
        int p = j.optInt("p", -1);
        String who = s.playerName(p);
        JSONObject d = j.optJSONObject("d");
        if (who == null || who.isEmpty() || d == null) return;
        try {
            JSONObject all = all();
            JSONObject was = all.optJSONObject(who);
            JSONObject before = was == null ? null : was.optJSONObject("d");
            int check = j.optInt("check", 0);
            if (check > 0) {
                // The one to compare with is what they had when they left: kept aside at the first check.
                JSONObject left = check == 1 ? before : (was == null ? null : was.optJSONObject("left"));
                joinCheck(s, who, check, left, d);
                if (check == 1 && was != null && before != null) {
                    was.put("left", before);
                }
            }
            JSONObject entry = was == null ? new JSONObject() : was;
            entry.put("d", d).put("day", Global.getSector().getClock().getDateString());
            all.put(who, entry);
            Global.getSector().getPersistentData().put(KEY, all.toString());
            if (before == null || !changeKey(before).equals(changeKey(d))) {
                log.info("[MultiSector] ledger " + who + ": " + describe(d));
            }
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't keep " + who + "'s progress", e);
        }
    }

    private static JSONObject all() {
        try {
            Object o = Global.getSector().getPersistentData().get(KEY);
            return o instanceof String ? new JSONObject((String) o) : new JSONObject();
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    /** What they came back with against what they left with: every difference that matters, said. */
    private static void joinCheck(Session s, String who, int check, JSONObject left, JSONObject now) {
        if (left == null) {
            log.info("[MultiSector] join check " + check + " " + who + ": nothing kept from before to compare (first time)");
            return;
        }
        List<String> diff = new ArrayList<String>();
        // The second check (five minutes in) only looks at what comes back late: by then play has moved the rest.
        boolean late = check >= 2;
        if (!late && !left.optString("character").equals(now.optString("character"))) {
            diff.add("character " + now.optString("character") + ", was " + left.optString("character"));
        }
        if (!late) {
            num(diff, "level", left, now, 0);
            num(diff, "ships", left, now, 0);
            num(diff, "officers", left, now, 0);
            num(diff, "story points", left.optInt("story"), now.optInt("story"), 0);
            long c0 = left.optLong("credits"), c1 = now.optLong("credits");
            if (Math.abs(c1 - c0) > Math.max(10000, c0 / 20)) diff.add("credits " + c1 + ", was " + c0);
            same(diff, "officer levels", left, now, "officerLevels");
            same(diff, "AI cores (alpha/beta/gamma)", left, now, "cores");
            if (left.has("specialItems")) num(diff, "special items", left.optInt("specialItems"), now.optInt("specialItems"), 0);
            same(diff, "blueprints known (ships/weapons/fighters/hullmods)", left, now, "blueprints");
            if (left.has("missions")) num(diff, "missions", left.optInt("missions"), now.optInt("missions"), 0);
            if (left.has("debt")) num(diff, "debt", left.optInt("debt"), now.optInt("debt"), 0);
            if (left.has("contacts")) {
                List<String> was = names(left.optJSONArray("contacts")), is = names(now.optJSONArray("contacts"));
                List<String> missing = new ArrayList<String>(was);
                missing.removeAll(is);
                is.removeAll(was);
                if (!missing.isEmpty()) diff.add("contacts missing: " + String.join(", ", missing));
                if (!is.isEmpty()) diff.add("new contacts: " + String.join(", ", is));
            }
            standing(diff, left.optJSONObject("standing"), now.optJSONObject("standing"));
            JSONObject p0 = left.optJSONObject("pos"), p1 = now.optJSONObject("pos");
            if (p0 != null && p1 != null) {
                double dist = Math.hypot(p1.optDouble("x") - p0.optDouble("x"), p1.optDouble("y") - p0.optDouble("y"));
                boolean samePlace = p0.optString("loc").equals(p1.optString("loc"));
                if (!samePlace || dist > 2000) {
                    diff.add("fleet at " + p1.optString("name") + ", was " + p0.optString("name")
                            + (samePlace ? String.format(Locale.ROOT, " (%.0f away)", dist) : ""));
                }
            }
        }
        int k0 = left.optInt("crisis", -1), k1 = now.optInt("crisis", -1);
        if (k0 >= 0 && (k1 < 0 || k1 < k0 - 20)) diff.add("crisis meter " + (k1 < 0 ? "none" : k1 + "/600") + ", was " + k0 + "/600");
        if (!left.optString("faction").equals(now.optString("faction"))) {
            diff.add("faction " + now.optString("faction") + ", was " + left.optString("faction"));
        }
        JSONArray a = left.optJSONArray("colonies"), b = now.optJSONArray("colonies");
        for (int i = 0; a != null && i < a.length(); i++) {
            JSONObject c0j = a.optJSONObject(i);
            JSONObject c1j = find(b, c0j.optString("id"));
            String n = c0j.optString("name");
            if (c1j == null) {
                diff.add(n + " isn't theirs any more");
                continue;
            }
            if (late) continue;
            num(diff, n + " size", c0j.optInt("size"), c1j.optInt("size"), 0);
            num(diff, n + " buildings", c0j.optInt("industries") + c0j.optInt("building"),
                    c1j.optInt("industries") + c1j.optInt("building"), 0);
            num(diff, n + " build queue", c0j.optInt("queue"), c1j.optInt("queue"), 0);
            num(diff, n + " storage stacks", c0j.optInt("storage"), c1j.optInt("storage"), 0);
            num(diff, n + " stored ships", c0j.optInt("storedShips"), c1j.optInt("storedShips"), 0);
            num(diff, n + " stockpile kinds", c0j.optInt("stockpile"), c1j.optInt("stockpile"), 2);
            num(diff, n + " comm directory people", c0j.optInt("people"), c1j.optInt("people"), 0);
            if (!c0j.has("admin")) continue; // the rest wasn't kept before this build
            if (!c0j.optString("admin").equals(c1j.optString("admin"))) {
                diff.add(n + " admin " + c1j.optString("admin") + ", was " + c0j.optString("admin"));
            }
            num(diff, n + " AI cores in buildings", c0j.optInt("cores"), c1j.optInt("cores"), 0);
            num(diff, n + " items in buildings", c0j.optInt("items"), c1j.optInt("items"), 0);
            num(diff, n + " improved buildings", c0j.optInt("improved"), c1j.optInt("improved"), 0);
            if (c0j.optBoolean("freePort") != c1j.optBoolean("freePort")) {
                diff.add(n + " free port " + (c1j.optBoolean("freePort") ? "on" : "off"));
            }
            if (c0j.optBoolean("hazardPay") != c1j.optBoolean("hazardPay")) {
                diff.add(n + " hazard pay " + (c1j.optBoolean("hazardPay") ? "on" : "off"));
            }
        }
        for (int i = 0; b != null && i < b.length(); i++) {
            JSONObject c1j = b.optJSONObject(i);
            if (find(a, c1j.optString("id")) == null) diff.add(c1j.optString("name") + " is theirs now (wasn't when they left)");
        }
        if (diff.isEmpty()) {
            log.info("[MultiSector] join check " + check + " " + who + ": all as they left it (" + describe(now) + ")");
            return;
        }
        String text = String.join("; ", diff);
        log.warn("[MultiSector] join check " + check + " " + who + ": not as they left it: " + text);
        s.notice("Join check: " + who + "'s game isn't as they left it: " + text + ".");
    }

    private static void same(List<String> diff, String what, JSONObject a, JSONObject b, String key) {
        if (!a.has(key)) return; // not kept before this build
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
            com.fs.starfarer.api.campaign.FactionAPI f = Global.getSector().getFaction(id);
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
