package multisector.sync;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.FactionProductionAPI;
import com.fs.starfarer.api.util.Misc;
import multisector.net.Session;
import com.fs.starfarer.api.campaign.econ.CommodityOnMarketAPI;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.impl.campaign.intel.BaseMissionIntel;
import com.fs.starfarer.api.impl.campaign.intel.bar.events.DeliveryBarEvent;
import com.fs.starfarer.api.impl.campaign.intel.bar.events.DeliveryMissionIntel;
import com.fs.starfarer.api.impl.campaign.missions.ProcurementMission;
import com.fs.starfarer.api.impl.campaign.missions.SmugglingMission;
import com.fs.starfarer.api.impl.campaign.missions.cb.BaseCustomBounty;
import com.fs.starfarer.api.impl.campaign.missions.cb.CustomBountyCreator;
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
    // deliveries and bounties
    private static VarHandle timeLimitH, elapsedH, barEventH, barDurationH, barElapsedH;
    private static VarHandle proComH, proQtyH, proPriceH, proMarketH, smugMarketH, smugComH, smugQtyH, cbDataH, cbTargetH;
    private static boolean handlesTried;
    /** "missions" from the record, for a copy we keep playing whose own missions we can't tell from the host's. */
    private static JSONArray carriedMissions = new JSONArray();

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
        try {
            MethodHandles.Lookup l = MethodHandles.privateLookupIn(BaseHubMission.class, MethodHandles.lookup());
            timeLimitH = l.findVarHandle(BaseHubMission.class, "timeLimit", BaseHubMission.TimeLimitData.class);
            elapsedH = l.findVarHandle(BaseHubMission.class, "elapsed", float.class);
            l = MethodHandles.privateLookupIn(DeliveryMissionIntel.class, MethodHandles.lookup());
            barEventH = l.findVarHandle(DeliveryMissionIntel.class, "event", DeliveryBarEvent.class);
            l = MethodHandles.privateLookupIn(BaseMissionIntel.class, MethodHandles.lookup());
            barDurationH = l.findVarHandle(BaseMissionIntel.class, "duration", Float.class);
            barElapsedH = l.findVarHandle(BaseMissionIntel.class, "elapsedDays", float.class);
            l = MethodHandles.privateLookupIn(ProcurementMission.class, MethodHandles.lookup());
            proComH = l.findVarHandle(ProcurementMission.class, "commodityId", String.class);
            proQtyH = l.findVarHandle(ProcurementMission.class, "quantity", int.class);
            proPriceH = l.findVarHandle(ProcurementMission.class, "pricePerUnit", int.class);
            proMarketH = l.findVarHandle(ProcurementMission.class, "deliveryMarket", MarketAPI.class);
            l = MethodHandles.privateLookupIn(SmugglingMission.class, MethodHandles.lookup());
            smugMarketH = l.findVarHandle(SmugglingMission.class, "market", MarketAPI.class);
            smugComH = l.findVarHandle(SmugglingMission.class, "com", CommodityOnMarketAPI.class);
            smugQtyH = l.findVarHandle(SmugglingMission.class, "quantity", int.class);
            l = MethodHandles.privateLookupIn(BaseCustomBounty.class, MethodHandles.lookup());
            cbDataH = l.findVarHandle(BaseCustomBounty.class, "data", CustomBountyCreator.CustomBountyData.class);
            cbTargetH = l.findVarHandle(BaseCustomBounty.class, "target", PersonAPI.class);
        } catch (Throwable t) {
            timeLimitH = null;
            log.warn("[MultiSector] can't read deliveries and bounties (another game version?)", t);
        }
    }

    private static float daysLeft(BaseHubMission m) {
        BaseHubMission.TimeLimitData t = (BaseHubMission.TimeLimitData) timeLimitH.get(m);
        if (t == null) return 365f; // no deadline
        return t.days - (float) elapsedH.get(m);
    }

    private static String contactOf(BaseHubMission m) {
        PersonAPI p = m.getPerson();
        return p == null || p.getNameString() == null ? "" : p.getNameString();
    }

    /** The friend's deliveries and bounties in progress, plus kept ones. Only when we know which are the host's. */
    private static JSONArray missions() throws Exception {
        TreeMap<String, JSONObject> byUid = new TreeMap<String, JSONObject>();
        for (int i = 0; hostsMissions == null && i < carriedMissions.length(); i++) {
            JSONObject j = carriedMissions.optJSONObject(i);
            if (j != null) byUid.put(j.optString("uid"), j);
        }
        handles();
        if (hostsMissions != null && timeLimitH != null) {
            for (IntelInfoPlugin i : Global.getSector().getIntelManager().getIntel()) {
                if (hostsMissions.contains(i)) continue;
                JSONObject j = null;
                try {
                    j = describe(i);
                } catch (RuntimeException e) {
                    log.warn("[MultiSector] couldn't read a mission to keep: " + i.getClass().getName(), e);
                }
                if (j != null) byUid.put(j.getString("uid"), j);
            }
        }
        for (IntelInfoPlugin i : Global.getSector().getIntelManager().getIntel(KeptMission.class)) {
            KeptMission k = (KeptMission) i;
            if (k.isEnding() || k.isEnded()) continue;
            byUid.put(k.uid(), k.toJson());
        }
        JSONArray a = new JSONArray();
        for (JSONObject j : byUid.values()) a.put(j);
        return a;
    }

    private static String uid(Object mission, String extra) {
        return mission.getClass().getSimpleName() + "_" + Integer.toHexString(System.identityHashCode(mission)) + "_" + extra;
    }

    /** A delivery or bounty we can keep, or null. */
    private static JSONObject describe(IntelInfoPlugin i) throws Exception {
        if (i instanceof DeliveryMissionIntel) {
            DeliveryMissionIntel d = (DeliveryMissionIntel) i;
            if (!d.isAccepted() || d.isEnding() || d.isEnded()) return null;
            DeliveryBarEvent e = (DeliveryBarEvent) barEventH.get(d);
            if (e == null || e.getDestination() == null || e.getData() == null || e.getData().com == null) return null;
            Float dur = (Float) barDurationH.get(d);
            float left = dur == null ? 365f : dur - (float) barElapsedH.get(d);
            String com = e.getData().com.getId();
            String id = uid(d, com);
            return new JSONObject().put("kind", KeptMission.DELIVER).put("uid", id)
                    .put("title", "Delivery to " + e.getDestination().getName()).put("reward", e.getReward() + e.getEscrow())
                    .put("by", by(id, left)).put("commodity", com).put("quantity", e.getQuantity())
                    .put("market", e.getDestination().getId());
        }
        if (!(i instanceof BaseHubMission)) return null;
        BaseHubMission m = (BaseHubMission) i;
        if (m.isEnding() || m.isEnded() || m.getCurrentStage() == null) return null;
        if (i instanceof ProcurementMission) {
            MarketAPI to = (MarketAPI) proMarketH.get(m);
            String com = (String) proComH.get(m);
            int qty = (int) proQtyH.get(m);
            if (to == null || com == null || qty <= 0) return null;
            String id = uid(m, com);
            return new JSONObject().put("kind", KeptMission.DELIVER).put("uid", id)
                    .put("title", "Procurement for " + to.getName()).put("reward", qty * (int) proPriceH.get(m))
                    .put("by", by(id, daysLeft(m))).put("commodity", com).put("quantity", qty)
                    .put("market", to.getId()).put("contact", contactOf(m));
        }
        if (i instanceof SmugglingMission) {
            MarketAPI to = (MarketAPI) smugMarketH.get(m);
            CommodityOnMarketAPI com = (CommodityOnMarketAPI) smugComH.get(m);
            int qty = (int) smugQtyH.get(m);
            if (to == null || com == null || qty <= 0) return null;
            String id = uid(m, com.getId());
            return new JSONObject().put("kind", KeptMission.DELIVER).put("uid", id)
                    .put("title", "Smuggling run to " + to.getName()).put("reward", m.getCreditsReward())
                    .put("by", by(id, daysLeft(m))).put("commodity", com.getId()).put("quantity", qty)
                    .put("market", to.getId()).put("contact", contactOf(m));
        }
        if (i instanceof BaseCustomBounty) {
            CustomBountyCreator.CustomBountyData data = (CustomBountyCreator.CustomBountyData) cbDataH.get(m);
            CampaignFleetAPI f = data == null ? null : data.fleet;
            if (f == null || !f.isAlive() || f.isStationMode() || f.getContainingLocation() == null) return null;
            PersonAPI target = (PersonAPI) cbTargetH.get(m);
            String id = uid(m, f.getId());
            // Its ships and spot as first seen, again only when it has lost ships: steady while it just moves about,
            // so the record isn't sent again for nothing.
            int n = f.getFleetData().getNumMembers();
            JSONObject snap = bountySnap.get(id);
            if (snap == null || snap.optInt("n") != n) {
                JSONObject fj = FleetLocks.exactCopy(f);
                if (fj.optJSONArray("ships") == null || fj.optJSONArray("ships").length() == 0) return null;
                snap = new JSONObject().put("n", n).put("fleet", fj)
                        .put("loc", FleetSync.locationId(f.getContainingLocation()))
                        .put("x", Math.round(f.getLocation().x)).put("y", Math.round(f.getLocation().y));
                bountySnap.put(id, snap);
            }
            String title = m.getSmallDescriptionTitle();
            return new JSONObject().put("kind", KeptMission.BOUNTY).put("uid", id)
                    .put("title", title == null || title.isEmpty() ? "Bounty" : title).put("reward", m.getCreditsReward())
                    .put("by", by(id, daysLeft(m))).put("contact", contactOf(m))
                    .put("fleetId", f.getId()).put("fac", f.getFaction().getId())
                    .put("targetId", target == null ? "" : target.getId())
                    .put("targetName", target == null || target.getNameString() == null ? "" : target.getNameString())
                    .put("loc", snap.get("loc")).put("x", snap.get("x")).put("y", snap.get("y")).put("fleet", snap.get("fleet"));
        }
        return null;
    }

    private static final Map<String, JSONObject> bountySnap = new java.util.HashMap<String, JSONObject>();
    private static final Map<String, Double> byCache = new java.util.HashMap<String, Double>();

    /** Days since the epoch: deadlines are kept as dates, so the record doesn't change as days pass. */
    static double today() {
        return Global.getSector().getClock().getElapsedDaysSince(0L);
    }

    /** A mission's deadline as a date, worked out once per mission. */
    private static double by(String uid, float daysLeft) {
        Double d = byCache.get(uid);
        if (d == null) {
            d = Math.round((today() + Math.max(0f, daysLeft)) * 10) / 10.0;
            byCache.put(uid, d);
        }
        return d;
    }

    /** A kept entry's deadline date ("by"), or from days left as of now (older entries), or now + def. */
    static double deadline(JSONObject j, float def) {
        if (j.has("by")) return j.optDouble("by");
        return today() + j.optDouble("daysLeft", def);
    }

    // ================================================================ the record

    /** Adds "done", "contracts" and "missions" to the record being built. */
    static void record(JSONObject out) throws Exception {
        out.put("done", done());
        out.put("contracts", contracts());
        out.put("missions", missions());
        out.put("production", production());
    }

    // ================================================================ custom production

    /**
     * Our custom production queue: what's ordered, where it's delivered, and the value carried to next month.
     * Only what's ordered, not how far along: the game builds a month's worth at the month's end.
     */
    private static JSONObject production() throws Exception {
        fixGatheringPoint();
        FactionProductionAPI prod = Global.getSector().getPlayerFaction().getProduction();
        JSONArray items = new JSONArray();
        for (FactionProductionAPI.ItemInProductionAPI it : prod.getCurrent()) {
            if (it == null || it.getType() == null || it.getSpecId() == null) continue;
            items.put(new JSONObject().put("t", it.getType().name()).put("s", it.getSpecId()).put("q", it.getQuantity()));
        }
        JSONObject j = new JSONObject().put("items", items).put("accrued", prod.getAccruedProduction());
        MarketAPI at = prod.getGatheringPoint();
        if (at != null) j.put("at", at.getId());
        return j;
    }

    /** A market custom production can be delivered to here: it has a storage the game can put things in. */
    private static boolean deliverable(MarketAPI m) {
        return m != null && m.isInEconomy() && Misc.getStorageCargo(m) != null;
    }

    /**
     * The game delivers custom production into the gathering point's storage, and builds nothing (silently) if there
     * is none. On a friend's copy it's still the host's choice, usually the host's colony, which has no storage
     * here: so it's moved to our largest colony. Returns true if it was moved.
     */
    static boolean fixGatheringPoint() {
        try {
            FactionProductionAPI prod = Global.getSector().getPlayerFaction().getProduction();
            MarketAPI at = prod.getGatheringPoint();
            if (deliverable(at)) return false;
            MarketAPI best = null;
            for (MarketAPI m : Misc.getPlayerMarkets(false)) {
                if (deliverable(m) && (best == null || m.getSize() > best.getSize())) best = m;
            }
            if (best == null) return false; // no colony of ours: no production capacity either
            prod.setGatheringPoint(best);
            log.info("[MultiSector] custom production now delivered to " + best.getName()
                    + (at == null ? "" : " (" + at.getName() + " has no storage of ours here)"));
            if (!prod.getCurrent().isEmpty() && Session.get() != null) {
                Session.get().notice("Custom production is now delivered to " + best.getName()
                        + (at == null ? "." : ": " + at.getName() + " isn't yours here."));
            }
            return true;
        } catch (RuntimeException e) {
            log.warn("[MultiSector] couldn't check the custom production gathering point", e);
            return false;
        }
    }

    /** Puts our kept production queue back, if this copy has none. Returns how many orders. */
    private static int applyProduction(JSONObject p) {
        if (p == null) return 0;
        FactionProductionAPI prod = Global.getSector().getPlayerFaction().getProduction();
        if (!prod.getCurrent().isEmpty()) return 0; // ours already (or the game's): don't double it
        int n = 0;
        JSONArray items = p.optJSONArray("items");
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONObject it = items.optJSONObject(i);
            if (it == null) continue;
            try {
                FactionProductionAPI.ProductionItemType t = FactionProductionAPI.ProductionItemType.valueOf(it.optString("t"));
                int q = Math.max(1, it.optInt("q", 1));
                if (prod.addItem(t, it.optString("s"), q)) n++;
                else log.warn("[MultiSector] couldn't order " + it + " again (blueprint or spec missing here)");
            } catch (RuntimeException e) {
                log.warn("[MultiSector] couldn't order " + it + " again", e);
            }
        }
        prod.setAccruedProduction(Math.max(0, p.optInt("accrued", 0)));
        MarketAPI at = Global.getSector().getEconomy().getMarket(p.optString("at", ""));
        if (deliverable(at)) prod.setGatheringPoint(at);
        fixGatheringPoint();
        return n;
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
                j.put("by", by(uid, left));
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
            if (i instanceof BaseHubMission || i instanceof BaseMissionIntel) hostsMissions.add(i);
        }
    }

    /** A copy we keep playing: what's in it is ours; the record's "done" is kept alongside for contacts not here. */
    static void continuing(JSONObject record) {
        JSONObject d = record == null ? null : record.optJSONObject("done");
        carriedDone = d == null ? new JSONObject() : d;
        JSONArray ms = record == null ? null : record.optJSONArray("missions");
        carriedMissions = ms == null ? new JSONArray() : ms;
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
        int orders = 0;
        try {
            orders = applyProduction(d.optJSONObject("production"));
        } catch (RuntimeException e) {
            log.warn("[MultiSector] couldn't put back custom production orders", e);
        }
        int missions = 0;
        JSONArray ms = d.optJSONArray("missions");
        for (int i = 0; ms != null && i < ms.length(); i++) {
            JSONObject c = ms.optJSONObject(i);
            try {
                if (c == null || !KeptMission.valid(c)) {
                    log.warn("[MultiSector] a kept mission can't be used here (or ran out): " + c);
                    continue;
                }
                if (new KeptMission(c).start()) missions++;
                else log.warn("[MultiSector] couldn't make a kept mission's target here: " + c.optString("title"));
            } catch (Exception e) {
                log.warn("[MultiSector] couldn't bring back mission " + c, e);
            }
        }
        log.info("[MultiSector] missions kept: " + flags + " finished-mission records, " + people + " contacts' counts, "
                + contracts + " production contract" + (contracts == 1 ? "" : "s") + ", " + missions + " deliveries and bounties, "
                + orders + " custom production order" + (orders == 1 ? "" : "s"));
        List<String> parts = new ArrayList<String>();
        if (flags > 0 || people > 0) parts.add("finished missions remembered");
        if (contracts > 0) parts.add(contracts + " production contract" + (contracts == 1 ? "" : "s"));
        if (missions > 0) parts.add(missions + (missions == 1 ? " delivery or bounty" : " deliveries and bounties"));
        if (orders > 0) parts.add(orders + " custom production order" + (orders == 1 ? "" : "s"));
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
                if (!(i instanceof BaseHubMission) || i instanceof CommodityProductionMission || i instanceof ProcurementMission
                        || i instanceof SmugglingMission || i instanceof BaseCustomBounty) continue; // kept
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
                    + ". Finished missions, production contracts, deliveries and bounties are kept.";
        } catch (RuntimeException e) {
            log.warn("[MultiSector] couldn't list missions in progress", e);
            return "";
        }
    }
}
