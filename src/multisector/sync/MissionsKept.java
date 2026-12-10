package multisector.sync;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.impl.campaign.intel.BaseIntelPlugin;
import com.fs.starfarer.api.impl.campaign.intel.contacts.ContactIntel;
import com.fs.starfarer.api.impl.campaign.missions.CommodityProductionMission;
import com.fs.starfarer.api.impl.campaign.missions.hub.BaseHubMission;
import com.fs.starfarer.api.impl.campaign.missions.hub.BaseMissionHub;
import com.fs.starfarer.api.impl.campaign.missions.hub.HubMissionCreator;
import com.fs.starfarer.api.impl.campaign.missions.hub.MissionHub;
import org.apache.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * A friend's missions, as far as they can be kept over a rejoin, in their
 * world-bound record ({@link WorldBound}):
 * <ul>
 * <li><b>"done": what they've finished.</b> The game remembers this as
 *     numbers and flags: {@code $<mission>_missionCompleted} and
 *     {@code $<bounty>_numCompleted} in sector memory, the same counts in
 *     each contact's memory, and each contact's mission list's completed and
 *     failed counts per mission type. Kept by the highest value ever seen and
 *     set back on a fresh copy, so one-time missions aren't offered again and
 *     contacts go on from where they were. The shared story's flags are left
 *     to {@link StoryFlags}.</li>
 * <li><b>"contracts": commodity production contracts.</b> They pay monthly
 *     for years, so losing one on a rejoin hurts. Their terms are kept and a
 *     {@link KeptContract} pays them on the next copy.</li>
 * </ul>
 * Other missions in progress can't be carried over (they hold the exact
 * markets, people and fleets of the copy they were taken in): {@link #leaveWarning()}
 * says so before a friend leaves.
 */
final class MissionsKept {

    private static final Logger log = Global.getLogger(MissionsKept.class);

    private MissionsKept() {
    }

    /** "done" as applied from the record: kept even when a contact isn't here, so it's never lost. */
    private static JSONObject carriedDone = new JSONObject();
    /** Missions already in the copy when our record was applied: the host's, not ours. */
    private static Set<Object> hostsMissions;

    private static VarHandle creatorsH, commodityH, neededH, monthlyH, monthsH, uidH;
    private static boolean handlesTried;

    private static void handles() {
        if (handlesTried) return;
        handlesTried = true;
        try {
            MethodHandles.Lookup l = MethodHandles.privateLookupIn(BaseMissionHub.class, MethodHandles.lookup());
            creatorsH = l.findVarHandle(BaseMissionHub.class, "creators", List.class);
        } catch (Throwable t) {
            log.warn("[MultiSector] can't read contacts' mission counts (another game version?)", t);
        }
        try {
            Class<CommodityProductionMission> c = CommodityProductionMission.class;
            MethodHandles.Lookup l = MethodHandles.privateLookupIn(c, MethodHandles.lookup());
            commodityH = l.findVarHandle(c, "commodityId", String.class);
            neededH = l.findVarHandle(c, "needed", int.class);
            monthlyH = l.findVarHandle(c, "monthlyPayment", int.class);
            monthsH = l.findVarHandle(c, "monthsRemaining", int.class);
            uidH = l.findVarHandle(c, "uid", String.class);
        } catch (Throwable t) {
            commodityH = null;
            log.warn("[MultiSector] can't read production contracts (another game version?)", t);
        }
    }

    // ================================================================ the record

    /** Adds "done" and "contracts" to the record being built. */
    static void record(JSONObject out) throws Exception {
        out.put("done", done());
        out.put("contracts", contracts());
    }

    private static JSONObject done() throws Exception {
        TreeMap<String, Object> g = new TreeMap<String, Object>();
        JSONObject cg = carriedDone.optJSONObject("g");
        for (Iterator<?> it = cg == null ? null : cg.keys(); it != null && it.hasNext(); ) {
            String k = (String) it.next();
            g.put(k, cg.get(k));
        }
        MemoryAPI mem = Global.getSector().getMemoryWithoutUpdate();
        for (String k : new ArrayList<String>(mem.getKeys())) {
            if (k == null || StoryFlags.isStory(k)) continue;
            if (k.endsWith("_missionCompleted")) {
                if (mem.getBoolean(k)) g.put(k, Boolean.TRUE);
            } else if (k.endsWith("_numCompleted")) {
                Object v = mem.get(k);
                if (v instanceof Number && ((Number) v).intValue() > 0) g.put(k, max(g.get(k), ((Number) v).intValue()));
            }
        }

        TreeMap<String, JSONObject> p = new TreeMap<String, JSONObject>();
        JSONObject cp = carriedDone.optJSONObject("p");
        for (Iterator<?> it = cp == null ? null : cp.keys(); it != null && it.hasNext(); ) {
            String id = (String) it.next();
            p.put(id, new JSONObject(cp.getJSONObject(id).toString()));
        }
        handles();
        for (IntelInfoPlugin i : Global.getSector().getIntelManager().getIntel(ContactIntel.class)) {
            PersonAPI person = ((ContactIntel) i).getPerson();
            if (person == null || person.getId() == null) continue;
            JSONObject one = p.get(person.getId());
            if (one == null) one = new JSONObject();
            JSONObject m = one.optJSONObject("m");
            if (m == null) m = new JSONObject();
            MemoryAPI pm = person.getMemoryWithoutUpdate();
            for (String k : new ArrayList<String>(pm.getKeys())) {
                if (k == null || !k.endsWith("_numCompleted")) continue;
                Object v = pm.get(k);
                if (v instanceof Number && ((Number) v).intValue() > 0) m.put(k, max(m.opt(k), ((Number) v).intValue()));
            }
            JSONObject h = one.optJSONObject("h");
            if (h == null) h = new JSONObject();
            for (HubMissionCreator c : creators(person)) {
                if (c.getSpecId() == null || (c.getNumCompleted() <= 0 && c.getNumFailed() <= 0)) continue;
                JSONArray had = h.optJSONArray(c.getSpecId());
                int done = Math.max(c.getNumCompleted(), had == null ? 0 : had.optInt(0));
                int failed = Math.max(c.getNumFailed(), had == null ? 0 : had.optInt(1));
                h.put(c.getSpecId(), new JSONArray().put(done).put(failed));
            }
            if (m.length() > 0) one.put("m", m);
            if (h.length() > 0) one.put("h", h);
            if (one.length() > 0) p.put(person.getId(), one);
        }

        JSONObject gj = new JSONObject();
        for (Map.Entry<String, Object> e : g.entrySet()) gj.put(e.getKey(), e.getValue());
        JSONObject pj = new JSONObject();
        for (Map.Entry<String, JSONObject> e : p.entrySet()) pj.put(e.getKey(), e.getValue());
        JSONObject d = new JSONObject();
        if (gj.length() > 0) d.put("g", gj);
        if (pj.length() > 0) d.put("p", pj);
        return d;
    }

    private static Object max(Object had, int v) {
        return had instanceof Number ? Math.max(((Number) had).intValue(), v) : v;
    }

    @SuppressWarnings("unchecked")
    private static List<HubMissionCreator> creators(PersonAPI person) {
        MissionHub hub = BaseMissionHub.get(person);
        if (!(hub instanceof BaseMissionHub) || creatorsH == null) return Collections.emptyList();
        try {
            List<HubMissionCreator> l = (List<HubMissionCreator>) creatorsH.get((BaseMissionHub) hub);
            return l == null ? Collections.<HubMissionCreator>emptyList() : new ArrayList<HubMissionCreator>(l);
        } catch (RuntimeException e) {
            return Collections.emptyList();
        }
    }

    private static JSONArray contracts() throws Exception {
        TreeMap<String, JSONObject> byUid = new TreeMap<String, JSONObject>();
        handles();
        List<CommodityProductionMission> ours = Global.getSector().getListenerManager().getListeners(CommodityProductionMission.class);
        for (IntelInfoPlugin i : Global.getSector().getIntelManager().getIntel(CommodityProductionMission.class)) {
            CommodityProductionMission m = (CommodityProductionMission) i;
            // The host's contracts in this copy were taken off the economy (HostLeftovers): only ours still listen.
            if (m.isEnding() || m.isEnded() || commodityH == null || !ours.contains(m)) continue;
            Object stage = m.getCurrentStage();
            String st = stage == null ? "" : stage.toString();
            if (!"WAITING".equals(st) && !"PAYING".equals(st)) continue;
            String uid = (String) uidH.get(m);
            if (uid == null || uid.isEmpty()) continue;
            JSONObject j = new JSONObject().put("uid", uid).put("commodity", (String) commodityH.get(m))
                    .put("needed", (int) neededH.get(m)).put("monthly", (int) monthlyH.get(m))
                    .put("months", (int) monthsH.get(m)).put("stage", st);
            if ("WAITING".equals(st)) {
                float left = CommodityProductionMission.MISSION_DAYS - m.getElapsedInCurrentStage();
                j.put("daysLeft", Math.round(Math.max(0f, left) * 10) / 10.0);
            }
            PersonAPI who = m.getPerson();
            if (who != null && who.getNameString() != null) j.put("contact", who.getNameString());
            byUid.put(uid, j);
        }
        for (IntelInfoPlugin i : Global.getSector().getIntelManager().getIntel(KeptContract.class)) {
            KeptContract k = (KeptContract) i;
            if (k.isEnding() || k.isEnded()) continue;
            byUid.put(k.uid(), k.toJson());
        }
        JSONArray a = new JSONArray();
        for (JSONObject j : byUid.values()) a.put(j);
        return a;
    }

    // ================================================================ a fresh copy

    /** Notes what the copy has before our record goes in: missions there now are the host's. */
    static void beforeApply() {
        hostsMissions = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
        for (IntelInfoPlugin i : Global.getSector().getIntelManager().getIntel()) {
            if (i instanceof BaseHubMission) hostsMissions.add(i);
        }
    }

    /** A copy we keep playing: what's in it is ours; the record's "done" is kept alongside for contacts not here. */
    static void continuing(JSONObject record) {
        JSONObject d = record == null ? null : record.optJSONObject("done");
        carriedDone = d == null ? new JSONObject() : d;
    }

    /** Puts "done" and "contracts" from our record into this copy. Returns a short note, or "". */
    static String apply(JSONObject d) {
        JSONObject done = d.optJSONObject("done");
        carriedDone = done == null ? new JSONObject() : done;
        int flags = 0, people = 0, contracts = 0;
        try {
            flags = applyGlobal(carriedDone.optJSONObject("g"));
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't put back finished missions", e);
        }
        try {
            people = applyPeople(carriedDone.optJSONObject("p"));
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't put back contacts' mission counts", e);
        }
        JSONArray cs = d.optJSONArray("contracts");
        for (int i = 0; cs != null && i < cs.length(); i++) {
            JSONObject c = cs.optJSONObject(i);
            try {
                if (c == null || !KeptContract.valid(c)) {
                    log.warn("[MultiSector] a kept production contract can't be used here: " + c);
                    continue;
                }
                new KeptContract(c).start();
                contracts++;
            } catch (Exception e) {
                log.warn("[MultiSector] couldn't bring back production contract " + c, e);
            }
        }
        log.info("[MultiSector] missions kept: " + flags + " finished-mission records, " + people + " contacts' counts, "
                + contracts + " production contract" + (contracts == 1 ? "" : "s"));
        List<String> parts = new ArrayList<String>();
        if (flags > 0 || people > 0) parts.add("finished missions remembered");
        if (contracts > 0) parts.add(contracts + " production contract" + (contracts == 1 ? "" : "s"));
        return String.join(", ", parts);
    }

    private static int applyGlobal(JSONObject g) throws Exception {
        if (g == null) return 0;
        MemoryAPI mem = Global.getSector().getMemoryWithoutUpdate();
        int n = 0;
        for (Iterator<?> it = g.keys(); it.hasNext(); ) {
            String k = (String) it.next();
            if (StoryFlags.isStory(k)) continue;
            Object v = g.get(k);
            if (v instanceof Boolean) {
                if ((Boolean) v && !mem.getBoolean(k)) {
                    mem.set(k, true);
                    n++;
                }
            } else if (v instanceof Number) {
                int want = ((Number) v).intValue();
                Object have = mem.get(k);
                if (!(have instanceof Number) || ((Number) have).intValue() < want) {
                    mem.set(k, want);
                    n++;
                }
            }
        }
        return n;
    }

    private static int applyPeople(JSONObject p) throws Exception {
        if (p == null) return 0;
        handles();
        int n = 0;
        for (Iterator<?> it = p.keys(); it.hasNext(); ) {
            String id = (String) it.next();
            PersonAPI person = person(id);
            if (person == null) continue; // kept in the record for when they're here
            JSONObject one = p.getJSONObject(id);
            boolean changed = false;
            JSONObject m = one.optJSONObject("m");
            MemoryAPI pm = person.getMemoryWithoutUpdate();
            for (Iterator<?> mi = m == null ? null : m.keys(); mi != null && mi.hasNext(); ) {
                String k = (String) mi.next();
                int want = m.optInt(k);
                Object have = pm.get(k);
                if (!(have instanceof Number) || ((Number) have).intValue() < want) {
                    pm.set(k, want);
                    changed = true;
                }
            }
            JSONObject h = one.optJSONObject("h");
            if (h != null && h.length() > 0) {
                MissionHub hub = BaseMissionHub.get(person);
                if (hub instanceof BaseMissionHub) ((BaseMissionHub) hub).updateMissionCreatorsFromSpecs();
                for (HubMissionCreator c : creators(person)) {
                    JSONArray had = c.getSpecId() == null ? null : h.optJSONArray(c.getSpecId());
                    if (had == null) continue;
                    if (c.getNumCompleted() < had.optInt(0)) {
                        c.setNumCompleted(had.optInt(0));
                        changed = true;
                    }
                    if (c.getNumFailed() < had.optInt(1)) {
                        c.setNumFailed(had.optInt(1));
                        changed = true;
                    }
                }
            }
            if (changed) n++;
        }
        return n;
    }

    private static PersonAPI person(String id) {
        for (IntelInfoPlugin i : Global.getSector().getIntelManager().getIntel(ContactIntel.class)) {
            PersonAPI p = ((ContactIntel) i).getPerson();
            if (p != null && id.equals(p.getId())) return p;
        }
        return Global.getSector().getImportantPeople().getPerson(id);
    }

    // ================================================================ leaving

    /**
     * For the Esc menu: what won't be kept when they leave, or "" if nothing.
     * Missions in progress that are ours (not in the copy when our record went in), other than production contracts.
     */
    static String leaveWarning() {
        try {
            List<String> names = new ArrayList<String>();
            for (IntelInfoPlugin i : Global.getSector().getIntelManager().getIntel()) {
                if (!(i instanceof BaseHubMission) || i instanceof CommodityProductionMission) continue;
                BaseIntelPlugin b = (BaseIntelPlugin) i;
                if (b.isEnding() || b.isEnded()) continue;
                BaseHubMission m = (BaseHubMission) i;
                if (m.getCurrentStage() == null) continue; // offered, not taken
                if (hostsMissions != null && hostsMissions.contains(i)) continue;
                String n = m.getSmallDescriptionTitle();
                names.add(n == null || n.isEmpty() ? m.getClass().getSimpleName() : n);
            }
            if (names.isEmpty()) return "";
            String list = names.size() <= 3 ? String.join(", ", names) : String.join(", ", names.subList(0, 3)) + "...";
            return "Your " + names.size() + " mission" + (names.size() == 1 ? "" : "s") + " in progress (" + list
                    + ") won't be kept if you leave: the next copy of the world won't have " + (names.size() == 1 ? "it" : "them")
                    + ". Finished missions and production contracts are kept.";
        } catch (RuntimeException e) {
            log.warn("[MultiSector] couldn't list missions in progress", e);
            return "";
        }
    }
}
