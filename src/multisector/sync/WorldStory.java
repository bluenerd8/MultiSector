package multisector.sync;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.SpecialItemData;
import com.fs.starfarer.api.campaign.StarSystemAPI;
import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.ShipHullSpecAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.fleet.FleetMemberType;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.impl.campaign.ids.Industries;
import com.fs.starfarer.api.impl.campaign.ids.Tags;
import com.fs.starfarer.api.impl.campaign.intel.deciv.DecivTracker;
import com.fs.starfarer.api.impl.campaign.intel.events.sd.SDResolution;
import com.fs.starfarer.api.impl.campaign.intel.group.GenericRaidFGI;
import multisector.net.Session;
import multisector.net.ZonePlanner;
import multisector.ui.MultiSectorConfig;
import org.apache.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The sector's big stories: quests and events that change the shared world once, and their final rewards.
 *
 * <p><b>The world changes once.</b> When one of the stories below is finished on a player's game, that game sends
 * what it left the world like ("storydone"). The host keeps a marker per story, in its save. The first finish is
 * applied to the host's world and passed to everyone; any later one (another player's own run, or the host's) changes
 * nothing: the first result is put back on that game.
 *
 * <p><b>Rewards for everyone</b> ({@code shareStoryRewards}, the host's setting): once a story is finished, every
 * other player may claim its final reward once, from the players window (F6). The host keeps who has had it: whoever
 * finished it (each run counts) and whoever claimed it.
 *
 * <p><b>Whose place it is.</b> While a big event plays out on a player's game at a place (a blockade or raid aimed at
 * their colony, the civil war's standoff in Askonia), that player's game runs that place for everyone there
 * ({@link ZonePlanner#setStage}), as long as they're there.
 *
 * Transient: driven from {@link WorldState}.
 */
public final class WorldStory {

    private static final Logger log = Global.getLogger(WorldStory.class);
    /** The host's markers, in its save. */
    private static final String KEY = "multisector_stories";
    private static final long CHECK_NANOS = 2_000_000_000L;
    private static final long STAGE_NANOS = 5_000_000_000L;
    private static final long SEND_NANOS = 60_000_000_000L;

    /** A story: how the game marks it finished, what it leaves the world like, and its final reward. */
    static class Story {
        final String id, title, doneFlag, rewardText;

        Story(String id, String title, String doneFlag, String rewardText) {
            this.id = id;
            this.title = title;
            this.doneFlag = doneFlag;
            this.rewardText = rewardText;
        }

        boolean done() {
            return Global.getSector().getMemoryWithoutUpdate().getBoolean(doneFlag);
        }

        /** What the world is like after it (null: nothing shared). */
        JSONObject outcome() throws Exception {
            return null;
        }

        /** Makes the world like that here. Returns how many things changed. */
        int apply(JSONObject outcome) throws Exception {
            return 0;
        }

        boolean hasReward() {
            return rewardText != null;
        }

        void giveReward() {
        }
    }

    private static final Map<String, Story> STORIES = new LinkedHashMap<String, Story>();

    static {
        add(new Story("atg", "At the Gates (Galatia Academy)", "$gaATG_missionCompleted", "the Janus Device") {
            void giveReward() {
                Global.getSector().getPlayerFleet().getCargo().addSpecial(new SpecialItemData("janus", null), 1);
            }
        });
        add(new Story("pz", "Project Ziggurat (Galatia Academy)", "$gaPZ_missionCompleted", "the Ziggurat") {
            void giveReward() {
                FleetMemberAPI m = Global.getFactory().createFleetMember(FleetMemberType.SHIP, "ziggurat_Experimental");
                Global.getSector().getPlayerFleet().getFleetData().addFleetMember(m);
                m.getRepairTracker().setCR(m.getRepairTracker().getMaxCR());
            }
        });
        add(new Story("pk", "Recover a Planetkiller", "$pk_missionCompleted", "the planetkiller") {
            void giveReward() {
                Global.getSector().getPlayerFleet().getCargo().addSpecial(new SpecialItemData("planetkiller", null), 1);
            }
        });
        add(new CivilWar());
    }

    private static void add(Story s) {
        STORIES.put(s.id, s);
    }

    /** A finished story as the host knows it. */
    public static final class Done {
        public final String id, title, by, date, rewardText;
        public final Set<String> had;

        Done(String id, String title, String by, String date, String rewardText, Set<String> had) {
            this.id = id;
            this.title = title;
            this.by = by;
            this.date = date;
            this.rewardText = rewardText;
            this.had = had;
        }
    }

    // ---------------------------------------------------------------- state
    /** Host: the markers (story id -> {by, date, outcome, had[]}). Friends: the host's, as last sent. */
    private static JSONObject markers;
    private static boolean rewardsOn;
    /** Stories finished before we joined, or that we've applied: not ours to send. */
    private static final Set<String> seen = new HashSet<String>();
    private static boolean baseline;
    /** Friend: the host's list as first received (already in our copy of the world). */
    private static Set<String> firstList;
    private static final Set<String> pendingClaims = new HashSet<String>();
    /** Stories finished here lately, waiting a moment in case it was someone else's progress arriving (StoryFlags). */
    private static final Map<String, Long> candidates = new HashMap<String, Long>();
    private static final long OURS_NANOS = 8_000_000_000L;
    private static String stageSent = "";
    private static long nextCheck, nextStage, nextSend, stageSentAt;
    private static String sentSig = "";

    public static void forget() {
        markers = null;
        seen.clear();
        baseline = false;
        firstList = null;
        pendingClaims.clear();
        candidates.clear();
        stageSent = "";
        sentSig = "";
        rewardsOn = false;
        ZonePlanner.clearStages();
    }

    /** A story flag set by another player's progress: a story it finishes here isn't our finish. */
    static void flagArrived(String key) {
        for (Story st : STORIES.values()) if (st.doneFlag.equals(key)) seen.add(st.id);
    }

    static boolean handles(String w) {
        return "storydone".equals(w) || "storyclaim".equals(w) || "stories".equals(w) || "stage".equals(w);
    }

    // ---------------------------------------------------------------- every frame

    static void frame(Session s, long now) throws Exception {
        boolean host = s.getState() == Session.State.HOSTING;
        if (host && markers == null) markers = load();
        if (!baseline) {
            // What's finished already came with this world: the first finish was before now.
            for (Story st : STORIES.values()) if (st.done()) seen.add(st.id);
            baseline = true;
        }
        if (now - nextCheck > 0) {
            nextCheck = now + CHECK_NANOS;
            for (Story st : STORIES.values()) {
                if (seen.contains(st.id) || !st.done() || candidates.containsKey(st.id)) continue;
                candidates.put(st.id, now);
            }
            for (Iterator<Map.Entry<String, Long>> it = candidates.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<String, Long> e = it.next();
                if (seen.contains(e.getKey())) {
                    it.remove(); // it was another player's
                    continue;
                }
                if (now - e.getValue() < OURS_NANOS) continue;
                it.remove();
                seen.add(e.getKey());
                finishedHere(s, STORIES.get(e.getKey()));
            }
        }
        if (now - nextStage > 0) {
            nextStage = now + STAGE_NANOS;
            sendStage(s, now);
        }
        if (host) {
            MultiSectorConfig.refreshHostSettingsSoon(now);
            rewardsOn = MultiSectorConfig.isShareStoryRewards();
            broadcast(s, now, false);
        }
    }

    /** We just finished a story ourselves. */
    private static void finishedHere(Session s, Story st) throws Exception {
        String me = s.playerName(s.getMyId());
        JSONObject outcome = st.outcome();
        log.info("[MultiSector] we finished the story \"" + st.title + "\"" + (outcome == null ? "" : ": " + outcome));
        JSONObject j = new JSONObject().put("e", "world").put("w", "storydone").put("id", st.id).put("by", me)
                .put("date", date());
        if (outcome != null) j.put("outcome", outcome);
        if (s.getState() == Session.State.HOSTING) {
            hostDone(s, j, true);
        } else {
            s.sendWorldEvent(j.toString());
            // Someone finished it first: their result stands here too.
            JSONObject m = markers == null ? null : markers.optJSONObject(st.id);
            if (m != null && m.optJSONObject("outcome") != null) putBack(st, m);
        }
    }

    // ---------------------------------------------------------------- world events

    static void apply(JSONObject j) throws Exception {
        Session s = Session.get();
        boolean host = s.getState() == Session.State.HOSTING;
        String w = j.optString("w");
        if ("storydone".equals(w)) {
            if (host) hostDone(s, j, false);
        } else if ("storyclaim".equals(w)) {
            if (host) hostClaim(s, j.optString("id"), j.optString("by"));
        } else if ("stage".equals(w)) {
            if (host) {
                int p = j.optInt("p", -1);
                String loc = j.optString("loc", "");
                if (p >= 0) ZonePlanner.setStage(p, loc, j.optInt("pri", 1));
            }
        } else if ("stories".equals(w)) {
            if (!host) received(s, j);
        }
    }

    /** Host: a story finished on someone's game (ours when mine). */
    private static void hostDone(Session s, JSONObject j, boolean mine) throws Exception {
        if (markers == null) markers = load();
        String id = j.optString("id");
        Story st = STORIES.get(id);
        if (st == null) return;
        String by = j.optString("by", "Someone");
        JSONObject m = markers.optJSONObject(id);
        if (m == null) {
            m = new JSONObject().put("by", by).put("date", j.optString("date", date()))
                    .put("had", new JSONArray().put(by));
            JSONObject outcome = j.optJSONObject("outcome");
            if (outcome != null) {
                m.put("outcome", outcome);
                if (!mine) {
                    int n = st.apply(outcome);
                    log.info("[MultiSector] " + by + " finished \"" + st.title + "\" first: the world follows (" + n + " changes)");
                }
            }
            markers.put(id, m);
            save();
            log.info("[MultiSector] story marker set: \"" + st.title + "\" finished by " + by);
            s.notice(by + " finished \"" + st.title + "\". It's part of this world's story now.");
        } else {
            addHad(m, by);
            save();
            log.info("[MultiSector] " + by + " finished \"" + st.title + "\" again; the world stays as "
                    + m.optString("by") + " left it");
            if (mine && m.optJSONObject("outcome") != null) putBack(st, m);
        }
        broadcast(s, System.nanoTime(), true);
    }

    /** Host: someone asks for a finished story's reward. */
    private static void hostClaim(Session s, String id, String by) throws Exception {
        if (markers == null) markers = load();
        Story st = STORIES.get(id);
        JSONObject m = markers.optJSONObject(id);
        if (st == null || m == null || !st.hasReward() || by.isEmpty()) return;
        if (!MultiSectorConfig.isShareStoryRewards()) {
            log.info("[MultiSector] " + by + " asked for the reward of \"" + st.title + "\": the host keeps rewards to who finished it");
            broadcast(s, System.nanoTime(), true); // so their window stops waiting
            return;
        }
        if (had(m).contains(by)) return;
        addHad(m, by);
        save();
        log.info("[MultiSector] " + by + " claimed " + st.rewardText + " (\"" + st.title + "\")");
        broadcast(s, System.nanoTime(), true);
    }

    /** Friend: the host's markers. */
    private static void received(Session s, JSONObject j) throws Exception {
        JSONObject list = j.optJSONObject("list");
        if (list == null) return;
        rewardsOn = j.optBoolean("rewards", false);
        if (!rewardsOn) pendingClaims.clear(); // the host keeps rewards to who finished it
        boolean first = firstList == null;
        if (first) {
            firstList = new HashSet<String>();
            for (Iterator<?> it = list.keys(); it.hasNext(); ) firstList.add((String) it.next());
        }
        String me = s.playerName(s.getMyId());
        for (Iterator<?> it = list.keys(); it.hasNext(); ) {
            String id = (String) it.next();
            Story st = STORIES.get(id);
            JSONObject m = list.optJSONObject(id);
            if (st == null || m == null) continue;
            if (!first && (markers == null || !markers.has(id)) && !me.equals(m.optString("by"))) {
                s.notice(m.optString("by", "Someone") + " finished \"" + st.title + "\". It's part of this world's story now"
                        + (st.hasReward() && rewardsOn ? "; claim " + st.rewardText + " in the players window ("
                        + MultiSectorConfig.getPlayersHotkeyName() + ")." : "."));
            }
            // Finished since we joined, on someone else's game: our copy follows, once.
            if (!firstList.contains(id) && !seen.contains(id + "@applied") && m.optJSONObject("outcome") != null
                    && !me.equals(m.optString("by"))) {
                seen.add(id + "@applied");
                seen.add(id); // its flags are set here now: not our own finish
                int n = st.apply(m.getJSONObject("outcome"));
                log.info("[MultiSector] " + m.optString("by") + " finished \"" + st.title + "\": our world follows (" + n + " changes)");
            }
            if (pendingClaims.remove(id) && had(m).contains(me)) {
                try {
                    st.giveReward();
                    s.notice("Claimed " + st.rewardText + " for \"" + st.title + "\".");
                    log.info("[MultiSector] reward given: " + st.rewardText);
                } catch (RuntimeException e) {
                    log.warn("[MultiSector] couldn't give " + st.rewardText, e);
                }
            }
        }
        markers = list;
    }

    /** Host: everyone's copy of the markers (on a change, or now and then for anyone who missed it). */
    private static void broadcast(Session s, long now, boolean force) throws Exception {
        if (markers == null) return;
        String sig = markers.toString() + rewardsOn;
        if (!force && sig.equals(sentSig) && now - nextSend < 0) return;
        sentSig = sig;
        nextSend = now + SEND_NANOS;
        s.sendWorldEvent(new JSONObject().put("e", "world").put("w", "stories").put("rewards", rewardsOn)
                .put("list", markers).toString());
    }

    /** The first result, back on a game whose own later run changed it. */
    private static void putBack(Story st, JSONObject m) {
        try {
            int n = st.apply(m.getJSONObject("outcome"));
            log.info("[MultiSector] \"" + st.title + "\" was finished first by " + m.optString("by")
                    + ": put back as they left it (" + n + " changes)");
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't put \"" + st.title + "\" back as it was", e);
        }
    }

    // ---------------------------------------------------------------- the players window

    /** Finished stories, for the players window. */
    public static List<Done> finished() {
        List<Done> out = new ArrayList<Done>();
        if (markers == null) return out;
        for (Story st : STORIES.values()) {
            JSONObject m = markers.optJSONObject(st.id);
            if (m == null) continue;
            out.add(new Done(st.id, st.title, m.optString("by", "?"), m.optString("date", ""), st.rewardText,
                    Collections.unmodifiableSet(had(m))));
        }
        return out;
    }

    public static boolean rewardsShared() {
        return rewardsOn;
    }

    public static boolean claimPending(String id) {
        return pendingClaims.contains(id);
    }

    /** Asks the host for a finished story's reward. Returns what to tell the player. */
    public static String claim(String id) {
        Session s = Session.get();
        Story st = STORIES.get(id);
        if (st == null || !st.hasReward()) return "That story has no reward to claim.";
        String me = s.playerName(s.getMyId());
        try {
            if (s.getState() == Session.State.HOSTING) {
                JSONObject m = markers == null ? null : markers.optJSONObject(id);
                if (m == null) return "Nobody has finished that yet.";
                if (had(m).contains(me)) return "You've had that reward already.";
                if (!MultiSectorConfig.isShareStoryRewards()) return "Story rewards are kept to whoever finished it (host settings).";
                hostClaim(s, id, me);
                st.giveReward();
                s.notice("Claimed " + st.rewardText + " for \"" + st.title + "\".");
                return "Claimed " + st.rewardText + ".";
            }
            if (!rewardsOn) return "The host keeps story rewards to whoever finished it.";
            pendingClaims.add(id);
            s.sendWorldEvent(new JSONObject().put("e", "world").put("w", "storyclaim").put("id", id).put("by", me).toString());
            return "Asked the host for " + st.rewardText + "...";
        } catch (Exception e) {
            return "Couldn't claim it: " + e.getMessage();
        }
    }

    // ---------------------------------------------------------------- whose place it is

    /** Where a big event of ours plays out now ("" if none), for the host's ZonePlanner. */
    private static void sendStage(Session s, long now) throws Exception {
        String driven = StoryQuests.drivenHere(s);
        int pri = driven.isEmpty() ? 1 : 2;
        String loc = driven.isEmpty() ? stageHere() : driven;
        if (loc.equals(stageSent) && (loc.isEmpty() || now - stageSentAt < STAGE_NANOS * 2)) return;
        if (!loc.equals(stageSent)) {
            log.info("[MultiSector] " + (loc.isEmpty() ? "our big event is over: " + stageSent + " is back to the usual owner"
                    : pri == 2 ? "we're driving a story quest in " + loc + ": our game runs it there"
                    : "a big event of ours plays out in " + loc + ": our game runs it there"));
        }
        stageSent = loc;
        stageSentAt = now;
        if (s.getState() == Session.State.HOSTING) {
            ZonePlanner.setStage(s.getMyId(), loc, pri);
        } else {
            s.sendWorldEvent(new JSONObject().put("e", "world").put("w", "stage").put("p", s.getMyId())
                    .put("loc", loc).put("pri", pri).toString());
        }
    }

    private static String stageHere() {
        try {
            MemoryAPI g = Global.getSector().getMemoryWithoutUpdate();
            if (g.getBoolean("$askoniaStandoff") && !g.getBoolean("$askoniaStandoffCompleted")) {
                StarSystemAPI a = askonia();
                if (a != null) return a.getId();
            }
            for (IntelInfoPlugin i : Global.getSector().getIntelManager().getIntel()) {
                if (!(i instanceof GenericRaidFGI)) continue;
                GenericRaidFGI g2 = (GenericRaidFGI) i;
                if (g2.isEnded() || g2.isEnding() || !g2.isPlayerTargeted() || !g2.isSpawnedFleets()) continue;
                for (CampaignFleetAPI f : g2.getFleets()) {
                    LocationAPI l = f.getContainingLocation();
                    if (l != null && !l.isHyperspace() && hasOurColony(l)) return FleetSync.locationId(l);
                }
            }
        } catch (RuntimeException e) {
            // next time
        }
        return "";
    }

    private static boolean hasOurColony(LocationAPI l) {
        for (MarketAPI m : Global.getSector().getEconomy().getMarkets(l)) {
            if (m.isPlayerOwned() || (m.getFaction() != null && m.getFaction().isPlayerFaction())) return true;
        }
        return false;
    }

    // ---------------------------------------------------------------- the Diktat's civil war

    /**
     * The Sindrian Diktat's civil war (SDResolution): who holds Askonia's worlds after it, Sindria's command,
     * Cruor, the Diktat's look if Achilles won, and the relations it set between factions.
     */
    private static final class CivilWar extends Story {
        static final String[] FLAGS = {"$askoniaStandoffCompleted", "$sdse_hectorWon", "$sdse_achillesWon",
                "$sindrianDiktatCollapsed", "$cadenBlowsUpSindria"};
        static final String[] MILITARY = {Industries.HIGHCOMMAND, Industries.MILITARYBASE, Industries.PATROLHQ};
        static final String[] SIDES = {Factions.DIKTAT, Factions.DIKTAT_ACHILLES, Factions.LIONS_GUARD};

        CivilWar() {
            super("sdcw", "The Sindrian Diktat's civil war", "$askoniaStandoffCompleted", null);
        }

        @Override
        JSONObject outcome() throws Exception {
            StarSystemAPI a = askonia();
            if (a == null) return null;
            JSONObject o = new JSONObject();
            JSONArray worlds = new JSONArray();
            for (SectorEntityToken e : a.getAllEntities()) {
                MarketAPI m = e.getMarket();
                if (m == null || e instanceof CampaignFleetAPI) continue;
                JSONObject w = new JSONObject().put("e", e.getId());
                if (m.isPlanetConditionMarketOnly()) {
                    w.put("deciv", true);
                } else {
                    w.put("f", m.getFactionId());
                    JSONArray mil = new JSONArray();
                    for (String i : MILITARY) if (m.hasIndustry(i)) mil.put(i);
                    w.put("mil", mil);
                }
                worlds.put(w);
            }
            o.put("worlds", worlds);
            JSONObject flags = new JSONObject();
            MemoryAPI g = Global.getSector().getMemoryWithoutUpdate();
            for (String f : FLAGS) if (g.getBoolean(f)) flags.put(f, true);
            o.put("flags", flags);
            JSONObject rel = new JSONObject();
            for (String side : SIDES) {
                FactionAPI fa = Global.getSector().getFaction(side);
                if (fa == null) continue;
                for (FactionAPI fb : Global.getSector().getAllFactions()) {
                    if (fb == fa || fb.isPlayerFaction()) continue;
                    rel.put(side + "|" + fb.getId(), Math.round(fa.getRelationship(fb.getId()) * 1000f) / 1000.0);
                }
            }
            o.put("rel", rel);
            return o;
        }

        @Override
        int apply(JSONObject o) throws Exception {
            int n = 0;
            JSONArray worlds = o.optJSONArray("worlds");
            for (int i = 0; worlds != null && i < worlds.length(); i++) {
                JSONObject w = worlds.getJSONObject(i);
                SectorEntityToken e = Global.getSector().getEntityById(w.optString("e"));
                MarketAPI m = e == null ? null : e.getMarket();
                if (m == null) continue;
                if (w.optBoolean("deciv")) {
                    if (!m.isPlanetConditionMarketOnly()) {
                        DecivTracker.decivilize(m, false, true);
                        n++;
                    }
                    continue;
                }
                if (m.isPlanetConditionMarketOnly()) continue; // gone here: not brought back
                String f = w.optString("f", "");
                if (!f.isEmpty() && !f.equals(m.getFactionId()) && Global.getSector().getFaction(f) != null) {
                    SDResolution.changeFaction(m, f, null, 0);
                    n++;
                }
                JSONArray mil = w.optJSONArray("mil");
                if (mil != null) {
                    Set<String> want = new HashSet<String>();
                    for (int k = 0; k < mil.length(); k++) want.add(mil.optString(k));
                    for (String ind : MILITARY) {
                        if (want.contains(ind) && !m.hasIndustry(ind)) {
                            m.addIndustry(ind);
                            n++;
                        } else if (!want.contains(ind) && m.hasIndustry(ind)) {
                            m.removeIndustry(ind, null, false);
                            n++;
                        }
                    }
                }
            }
            JSONObject flags = o.optJSONObject("flags");
            MemoryAPI g = Global.getSector().getMemoryWithoutUpdate();
            for (String f : FLAGS) {
                if (flags != null && flags.optBoolean(f) && !g.getBoolean(f)) {
                    g.set(f, true);
                    n++;
                }
            }
            if (flags != null && flags.optBoolean("$sdse_achillesWon")) n += achillesLook();
            JSONObject rel = o.optJSONObject("rel");
            for (Iterator<?> it = rel == null ? Collections.emptyIterator() : rel.keys(); it.hasNext(); ) {
                String key = (String) it.next();
                int bar = key.indexOf('|');
                FactionAPI a = bar <= 0 ? null : Global.getSector().getFaction(key.substring(0, bar));
                String bid = bar <= 0 ? "" : key.substring(bar + 1);
                if (a == null || Global.getSector().getFaction(bid) == null) continue;
                float v = (float) rel.optDouble(key, 0);
                if (Math.abs(a.getRelationship(bid) - v) < 0.002f) continue;
                a.setRelationship(bid, v);
                n++;
            }
            return n;
        }

        /** As SDResolution does when Achilles wins: the Diktat takes the reformers' look and the Lion's Guard's ships. */
        private static int achillesLook() {
            FactionAPI diktat = Global.getSector().getFaction(Factions.DIKTAT);
            FactionAPI achilles = Global.getSector().getFaction(Factions.DIKTAT_ACHILLES);
            FactionAPI lionsGuard = Global.getSector().getFaction(Factions.LIONS_GUARD);
            if (diktat == null || achilles == null || "diktat_achilles".equals(diktat.getDescIdOverride())) return 0;
            diktat.setFactionLogoOverride(achilles.getLogo());
            diktat.setFactionCrestOverride(achilles.getCrest());
            diktat.setDescIdOverride("diktat_achilles");
            diktat.addKnownWeapon("gigacannon", false);
            diktat.addKnownWeapon("kineticblaster", false);
            diktat.getModifiedWeaponSellFrequency().put("gigacannon", 5f);
            diktat.getModifiedWeaponSellFrequency().put("kineticblaster", 5f);
            if (lionsGuard != null) {
                for (String hullId : lionsGuard.getKnownShips()) {
                    ShipHullSpecAPI spec = Global.getSettings().getHullSpec(hullId);
                    if (spec != null && spec.hasTag(Tags.LG_BP)) diktat.addKnownShip(hullId, true);
                }
            }
            return 1;
        }
    }

    // ---------------------------------------------------------------- helpers

    private static StarSystemAPI askonia() {
        StarSystemAPI a = Global.getSector().getStarSystem("Askonia");
        if (a != null) return a;
        SectorEntityToken sindria = Global.getSector().getEntityById("sindria");
        return sindria == null ? null : sindria.getStarSystem();
    }

    private static String date() {
        try {
            return Global.getSector().getClock().getDateString();
        } catch (RuntimeException e) {
            return "";
        }
    }

    private static Set<String> had(JSONObject m) {
        Set<String> out = new HashSet<String>();
        JSONArray a = m.optJSONArray("had");
        for (int i = 0; a != null && i < a.length(); i++) out.add(a.optString(i));
        return out;
    }

    private static void addHad(JSONObject m, String by) throws Exception {
        if (had(m).contains(by)) return;
        JSONArray a = m.optJSONArray("had");
        if (a == null) m.put("had", a = new JSONArray());
        a.put(by);
    }

    private static JSONObject load() {
        try {
            Object o = Global.getSector().getPersistentData().get(KEY);
            if (o instanceof String && !((String) o).isEmpty()) return new JSONObject((String) o);
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't read the story markers: " + e);
        }
        return new JSONObject();
    }

    private static void save() {
        if (markers != null) Global.getSector().getPersistentData().put(KEY, markers.toString());
    }
}
