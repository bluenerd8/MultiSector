package multisector.sync;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.StarSystemAPI;
import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.util.Misc;
import com.fs.starfarer.api.impl.campaign.ids.Tags;
import com.fs.starfarer.api.impl.campaign.missions.hub.BaseHubMission;
import multisector.net.Session;
import multisector.ui.MultiSectorConfig;
import org.apache.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The host keeps track of the sector's story quests, and every player sees them ({@code shareStoryProgress}).
 *
 * <p>The game marks its story quests ({@code BaseHubMission.setStoryMission}: the Galatia Academy chain, the
 * Diktat's, the Luddic ones, A New Hope, Kanta's favour, the planetkiller, the Sword of Eventide, and mods' story
 * missions built the same way) with the "Story" intel tag. Every game looks at the story quests it has every few
 * seconds, and tells the host when one starts or moves on ({@code "storyquest"}): its name, stage, next step, where
 * it's happening, and whether it's done. The host keeps the record in its save (who started it and when, the
 * furthest stage reached), and sends it to everyone ({@code "storyquests"}) when it changes and every minute.
 *
 * <p>Every game shows each one as a {@link SharedStoryIntel}, with a notice when someone begins one, so anyone
 * can go and take part. A game that has the quest itself shows the game's own entry instead. The quest's
 * progress itself is shared by {@link StoryFlags}; the world changes it makes, once, by {@link WorldStory}.
 */
final class StoryQuests {

    private static final Logger log = Global.getLogger(StoryQuests.class);
    private static final String KEY = "multisector_story_quests";
    private static final long SCAN_NANOS = 5_000_000_000L;
    private static final long BROADCAST_NANOS = 60_000_000_000L;

    // any game
    private static final Map<String, String> sentSig = new HashMap<String, String>();
    private static long nextScan;
    // host
    private static JSONObject record;
    private static boolean dirty;
    private static long nextBroadcast;
    // friend
    private static JSONArray hostList;
    private static final Set<String> known = new HashSet<String>();
    private static boolean firstList = true;
    /** Host: when each quest's completion was first heard of (its other copies get a moment to finish too). */
    private static final Map<String, Long> doneSeen = new HashMap<String, Long>();
    private static final long SETTLE_NANOS = 30_000_000_000L;
    /**
     * Friend: the story quests already in this game when we first looked. A friend's world is a fresh copy of
     * the host's save, so those are the host's (the host reports them), not ours: reporting them made the friend
     * a participant, and the one driving them, in every quest the host had going. Null until we look.
     */
    private static Set<String> fromSave;
    /** Friend: completion experience had, by quest (never twice). */
    private static final Set<String> xpHad = new HashSet<String>();

    private StoryQuests() {
    }

    static void forget() {
        sentSig.clear();
        nextScan = nextBroadcast = 0;
        record = null;
        dirty = false;
        hostList = null;
        known.clear();
        firstList = true;
        doneSeen.clear();
        xpHad.clear();
        fromSave = null;
    }

    private static String idOf(BaseHubMission m) {
        String id = m.getMissionId();
        return id == null || id.isEmpty() ? m.getClass().getSimpleName() : id;
    }

    /** A friend's copy of one of the host's story quests (see {@link #fromSave}). */
    private static boolean hostsCopy(Session s, String id) {
        return s.getState() == Session.State.CONNECTED && fromSave != null && fromSave.contains(id);
    }

    static boolean handles(String w) {
        return "storyquest".equals(w) || "storyquests".equals(w) || "storyxpgain".equals(w) || "storyhelp".equals(w)
                || "storyxp".equals(w);
    }

    // ---------------------------------------------------------------- every game: our story quests

    static void frame(Session s, long now) throws Exception {
        if (!MultiSectorConfig.isShareStoryProgress() || now - nextScan < 0) return;
        nextScan = now + SCAN_NANOS;
        boolean host = s.getState() == Session.State.HOSTING;
        String me = s.playerName(s.getMyId());
        if (!host && fromSave == null) {
            fromSave = new HashSet<String>();
            for (BaseHubMission m : storyMissions()) fromSave.add(idOf(m));
            if (!fromSave.isEmpty()) log.info("[MultiSector] story quests in the host's save, the host's to report: " + fromSave);
        }
        for (BaseHubMission m : storyMissions()) {
            if (hostsCopy(s, idOf(m))) continue;
            JSONObject q = describe(m);
            if (q == null) continue;
            String id = q.getString("id");
            String sig = q.optString("stage") + "|" + q.optString("step") + "|" + q.optBoolean("done") + "|"
                    + q.optBoolean("failed") + "|" + q.optString("entity");
            if (sig.equals(sentSig.get(id))) continue;
            sentSig.put(id, sig);
            if (host) {
                hostReport(s, q, me);
            } else {
                s.sendWorldEvent(new JSONObject().put("e", "world").put("w", "storyquest").put("q", q).put("by", me).toString());
            }
        }
        if (host) {
            if (dirty || now - nextBroadcast > 0) {
                dirty = false;
                nextBroadcast = now + BROADCAST_NANOS;
                JSONArray list = list();
                if (list.length() > 0) {
                    s.sendWorldEvent(new JSONObject().put("e", "world").put("w", "storyquests").put("list", list).toString());
                }
            }
            show(list());
            payParticipants(s, now);
        } else if (hostList != null) {
            show(hostList);
        }
    }

    /** The story quests this game has (running or just ended). */
    private static List<BaseHubMission> storyMissions() {
        List<BaseHubMission> out = new ArrayList<BaseHubMission>();
        for (IntelInfoPlugin i : Global.getSector().getIntelManager().getIntel()) {
            if (!(i instanceof BaseHubMission)) continue;
            try {
                if (i.getIntelTags(null).contains(Tags.INTEL_STORY)) out.add((BaseHubMission) i);
            } catch (RuntimeException ignored) {
                // a mission whose tags need the map: not one we can read
            }
        }
        return out;
    }

    private static JSONObject describe(BaseHubMission m) throws Exception {
        String id = idOf(m);
        JSONObject q = new JSONObject().put("id", id);
        q.put("name", m.getBaseName());
        Object stage = m.getCurrentStage();
        q.put("stage", stage == null ? "" : readable(String.valueOf(stage)));
        q.put("order", stage instanceof Enum ? ((Enum<?>) stage).ordinal() : -1);
        String post = m.getPostfixForState();
        q.put("done", " - Completed".equals(post));
        q.put("failed", " - Failed".equals(post) || " - Abandoned".equals(post));
        try {
            String step = m.getNextStepText();
            if (step == null) step = m.getStageDescriptionText();
            if (step != null) q.put("step", step);
        } catch (RuntimeException ignored) {
            // just the stage, then
        }
        try {
            SectorEntityToken e = m.getMapLocation(null);
            if (e != null) {
                q.put("entity", e.getId());
                StarSystemAPI sys = e.getStarSystem();
                if (sys != null) q.put("system", sys.getId());
                String where = e.getContainingLocation() == null ? "" : e.getContainingLocation().getNameWithLowercaseType();
                q.put("place", e.getName() + (where.isEmpty() || e == (sys == null ? null : sys.getCenter()) ? "" : ", " + where));
            }
        } catch (RuntimeException ignored) {
            // nowhere in particular
        }
        try {
            q.put("icon", m.getIcon());
        } catch (RuntimeException ignored) {
            // the default
        }
        return q;
    }

    /** "GO_TO_GATE" -> "Go to gate". */
    private static String readable(String stage) {
        String t = stage.replace('_', ' ').trim().toLowerCase(Locale.ROOT);
        return t.isEmpty() ? t : Character.toUpperCase(t.charAt(0)) + t.substring(1);
    }

    // ---------------------------------------------------------------- host: the record

    private static JSONObject record() {
        if (record != null) return record;
        try {
            Object o = Global.getSector().getPersistentData().get(KEY);
            record = o instanceof String ? new JSONObject((String) o) : new JSONObject();
        } catch (Exception e) {
            record = new JSONObject();
        }
        return record;
    }

    private static void save() {
        if (record != null) Global.getSector().getPersistentData().put(KEY, record.toString());
    }

    private static JSONArray list() throws Exception {
        JSONArray a = new JSONArray();
        JSONObject r = record();
        for (Iterator<?> it = r.keys(); it.hasNext(); ) a.put(r.getJSONObject((String) it.next()));
        return a;
    }

    /** Someone's story quest started or moved on. Never backwards: a quest done stays done, a stage reached stays. */
    private static void hostReport(Session s, JSONObject q, String by) throws Exception {
        String id = q.optString("id");
        if (id.isEmpty()) return;
        JSONObject r = record();
        JSONObject had = r.optJSONObject(id);
        boolean isNew = had == null;
        if (!isNew) {
            if (had.optBoolean("done")) return;
            int order = q.optInt("order", -1), was = had.optInt("order", -1);
            boolean ends = q.optBoolean("done") || q.optBoolean("failed");
            if (!ends && order >= 0 && was >= 0 && order < was) return; // someone behind the others
        }
        JSONObject n = new JSONObject(q.toString());
        if (!isNew) {
            for (String k : new String[]{"parts", "gains", "xp", "paid"}) if (had.has(k)) n.put(k, had.get(k));
        }
        addName(n, "parts", by); // had the quest: they take part
        n.put("by", by);
        n.put("startedBy", isNew ? by : had.optString("startedBy", by));
        n.put("startedAt", isNew ? date() : had.optString("startedAt", ""));
        r.put(id, n);
        save();
        dirty = true;
        boolean over = q.optBoolean("done") || q.optBoolean("failed");
        if (isNew && over) {
            // Already over when first seen (a save from before MultiSector tracked it): recorded, not announced.
            log.info("[MultiSector] story quest \"" + q.optString("name") + "\" was already "
                    + (q.optBoolean("done") ? "completed" : "over") + " (" + by + ")");
            known.add(id);
        } else if (isNew) {
            log.info("[MultiSector] " + by + " began the story quest \"" + q.optString("name") + "\"");
            if (!by.equals(s.playerName(s.getMyId()))) {
                s.notice(by + " began the story quest \"" + q.optString("name") + "\". It's in your intel: anyone can take part.");
            }
            known.add(id);
        } else {
            log.info("[MultiSector] story quest \"" + q.optString("name") + "\": " + (n.optBoolean("done") ? "completed"
                    : n.optBoolean("failed") ? "failed" : n.optString("stage")) + " (" + by + ")");
        }
    }

    static void apply(JSONObject j) throws Exception {
        if (!MultiSectorConfig.isShareStoryProgress()) return;
        Session s = Session.get();
        String w = j.optString("w");
        boolean host = s.getState() == Session.State.HOSTING;
        if ("storyxpgain".equals(w)) {
            if (host) hostGain(s, j.optString("quest"), j.optString("by", "Someone"), j.optLong("xp"));
            return;
        }
        if ("storyhelp".equals(w)) {
            if (host) hostHelp(j.optString("quest"), j.optJSONArray("names"));
            return;
        }
        if ("storyxp".equals(w)) {
            if (!host && j.optString("to").equals(s.playerName(s.getMyId()))) received(s, j);
            return;
        }
        if ("storyquest".equals(w)) {
            if (s.getState() != Session.State.HOSTING) return; // relayed past us: the host's to keep
            JSONObject q = j.optJSONObject("q");
            if (q != null) hostReport(s, q, j.optString("by", "Someone"));
        } else if ("storyquests".equals(w)) {
            if (s.getState() != Session.State.CONNECTED) return;
            hostList = j.optJSONArray("list");
            if (hostList == null) return;
            String me = s.playerName(s.getMyId());
            for (int i = 0; i < hostList.length(); i++) {
                JSONObject q = hostList.optJSONObject(i);
                if (q == null || !known.add(q.optString("id"))) continue;
                String by = q.optString("startedBy", "Someone");
                if (!firstList && !by.equals(me) && !q.optBoolean("done") && !q.optBoolean("failed")) {
                    s.notice(by + " began the story quest \"" + q.optString("name") + "\". It's in your intel: anyone can take part.");
                }
            }
            firstList = false;
            show(hostList);
        }
    }

    // ---------------------------------------------------------------- whose place it is

    /**
     * Where we're driving a story quest right now ("" if nowhere): we're in the system where one of our running
     * story quests is happening, and we're the one moving it on (the host's record says we moved it last, or
     * nobody else has).
     */
    static String drivenHere(Session s) {
        if (!MultiSectorConfig.isShareStoryProgress()) return "";
        try {
            com.fs.starfarer.api.campaign.CampaignFleetAPI me = Global.getSector().getPlayerFleet();
            com.fs.starfarer.api.campaign.LocationAPI here = me == null ? null : me.getContainingLocation();
            if (here == null || here.isHyperspace()) return "";
            String myName = s.playerName(s.getMyId());
            for (BaseHubMission m : storyMissions()) {
                if (m.isEnding() || m.isEnded()) continue;
                SectorEntityToken at = m.getMapLocation(null);
                if (at == null || at.getContainingLocation() != here) continue;
                String id = idOf(m);
                if (hostsCopy(s, id)) continue; // the host's quest, in our copy of their save
                JSONObject q = recordOf(s, id);
                String by = q == null ? "" : q.optString("by", "");
                if (by.isEmpty() || by.equals(myName)) return FleetSync.locationId(here);
            }
        } catch (RuntimeException e) {
            // next time
        }
        return "";
    }

    private static JSONObject recordOf(Session s, String id) {
        if (s.getState() == Session.State.HOSTING) return record().optJSONObject(id);
        for (int i = 0; hostList != null && i < hostList.length(); i++) {
            JSONObject q = hostList.optJSONObject(i);
            if (q != null && id.equals(q.optString("id"))) return q;
        }
        return null;
    }

    // ---------------------------------------------------------------- a story quest's fleets: anyone can face them

    /**
     * The story quest this fleet is a part of on our game (it's important for that quest), or null. Such a fleet
     * is never one player's mission target: whoever faces it carries the story on.
     */
    static BaseHubMission storyQuestOf(com.fs.starfarer.api.campaign.CampaignFleetAPI f) {
        if (f == null || !MultiSectorConfig.isShareStoryProgress()) return null;
        MemoryAPI mem = f.getMemoryWithoutUpdate();
        if (!mem.getBoolean(com.fs.starfarer.api.impl.campaign.ids.MemFlags.ENTITY_MISSION_IMPORTANT)) return null;
        try {
            for (BaseHubMission m : storyMissions()) {
                String reason = m.getReason();
                if (reason != null && Misc.isImportantForReason(mem, reason)) return m;
            }
        } catch (RuntimeException e) {
            // not one we can read
        }
        return null;
    }

    /**
     * What makes this fleet a part of its story quest, to go with its exact copy to a player who faces it: the
     * quest, its defeat triggers (the rules fired when it's beaten, on the winner's game), and its memory (the
     * quest's refs by quest id, flags and values as they are). Null if it isn't a story quest's fleet.
     */
    static JSONObject storyPart(com.fs.starfarer.api.campaign.CampaignFleetAPI f) {
        BaseHubMission q = storyQuestOf(f);
        if (q == null) return null;
        try {
            JSONObject p = new JSONObject().put("quest", idOf(q));
            List<String> triggers = Misc.getDefeatTriggers(f, false);
            if (triggers != null) p.put("triggers", new JSONArray(triggers));
            JSONObject refs = new JSONObject(), values = new JSONObject();
            MemoryAPI mem = f.getMemoryWithoutUpdate();
            for (String k : mem.getKeys()) {
                if (k.startsWith("$multisector") || k.equals(Misc.DEFEAT_TRIGGERS)) continue;
                Object v = mem.get(k);
                if (v instanceof BaseHubMission) refs.put(k, idOf((BaseHubMission) v));
                else if (v instanceof Boolean || v instanceof String || v instanceof Number) values.put(k, v);
            }
            p.put("refs", refs).put("values", values);
            return p;
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't describe " + f.getName() + "'s part in its story quest", e);
            return null;
        }
    }

    /**
     * Our copy of another game's story fleet, about to be faced here: give it that fleet's part in the quest, with
     * the refs pointing at our own copy of the quest. Beating it here then fires the quest's rules here, and the
     * story's flags reach everyone ({@link StoryFlags}).
     */
    static void applyStoryPart(com.fs.starfarer.api.campaign.CampaignFleetAPI f, JSONObject p) {
        if (p == null) return;
        try {
            String quest = p.optString("quest");
            BaseHubMission ours = null;
            for (BaseHubMission m : storyMissions()) if (quest.equals(idOf(m))) ours = m;
            MemoryAPI mem = f.getMemoryWithoutUpdate();
            JSONObject values = p.optJSONObject("values");
            for (Iterator<?> it = values == null ? null : values.keys(); it != null && it.hasNext(); ) {
                String k = (String) it.next();
                if (k.equals(com.fs.starfarer.api.impl.campaign.ids.MemFlags.ENTITY_MISSION_IMPORTANT)) continue;
                mem.set(k, values.get(k));
            }
            JSONObject refs = p.optJSONObject("refs");
            int refsSet = 0;
            for (Iterator<?> it = refs == null ? null : refs.keys(); it != null && it.hasNext(); ) {
                String k = (String) it.next();
                for (BaseHubMission m : storyMissions()) {
                    if (refs.optString(k).equals(idOf(m))) {
                        mem.set(k, m);
                        refsSet++;
                    }
                }
            }
            JSONArray triggers = p.optJSONArray("triggers");
            for (int i = 0; triggers != null && i < triggers.length(); i++) Misc.addDefeatTrigger(f, triggers.getString(i));
            if (ours != null) Misc.makeImportant(mem, ours.getReason());
            log.info("[MultiSector] " + f.getName() + " is part of the story quest " + quest + ": "
                    + (triggers == null ? 0 : triggers.length()) + " defeat trigger(s), " + refsSet + " quest ref(s)"
                    + (ours == null ? " (we don't have that quest: beating it here moves nothing on)" : ""));
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't give " + f.getName() + " its part in its story quest", e);
        }
    }

    // ---------------------------------------------------------------- taking part, and its experience

    private static void addName(JSONObject n, String field, String name) throws Exception {
        JSONArray a = n.optJSONArray(field);
        if (a == null) n.put(field, a = new JSONArray());
        for (int i = 0; i < a.length(); i++) if (name.equals(a.optString(i))) return;
        a.put(name);
    }

    private static boolean hasName(JSONObject n, String field, String name) {
        JSONArray a = n.optJSONArray(field);
        for (int i = 0; a != null && i < a.length(); i++) if (name.equals(a.optString(i))) return true;
        return false;
    }

    private static JSONObject entry(String quest) throws Exception {
        JSONObject r = record();
        JSONObject n = r.optJSONObject(quest);
        if (n == null) r.put(quest, n = new JSONObject().put("id", quest).put("name", quest));
        return n;
    }

    /** Any game: one of our story quests just completed here, and gave us this much experience. */
    static void completedHere(Session s, String quest, long xp) {
        try {
            String me = s.playerName(s.getMyId());
            if (s.getState() == Session.State.HOSTING) hostGain(s, quest, me, xp);
            else s.sendWorldEvent(new JSONObject().put("e", "world").put("w", "storyxpgain").put("quest", quest)
                    .put("xp", xp).put("by", me).toString());
            log.info("[MultiSector] story quest " + quest + " completed here: " + xp + " experience");
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't report a story quest's completion", e);
        }
    }

    /** Any game: these players fought beside us in one of our story quests (a joint battle where it's happening). */
    static void helped(Session s, com.fs.starfarer.api.campaign.LocationAPI where, List<String> names) {
        if (where == null || names.isEmpty() || !MultiSectorConfig.isShareStoryProgress()) return;
        try {
            for (BaseHubMission m : storyMissions()) {
                if (m.isEnding() || m.isEnded()) continue;
                SectorEntityToken at = m.getMapLocation(null);
                if (at == null || at.getContainingLocation() != where) continue;
                String id = m.getMissionId() == null ? m.getClass().getSimpleName() : m.getMissionId();
                JSONArray a = new JSONArray(names);
                if (s.getState() == Session.State.HOSTING) hostHelp(id, a);
                else s.sendWorldEvent(new JSONObject().put("e", "world").put("w", "storyhelp").put("quest", id)
                        .put("names", a).toString());
                log.info("[MultiSector] " + names + " fought in the story quest " + m.getBaseName());
            }
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't note who fought in a story quest", e);
        }
    }

    private static void hostHelp(String quest, JSONArray names) throws Exception {
        if (quest.isEmpty() || names == null) return;
        JSONObject n = entry(quest);
        for (int i = 0; i < names.length(); i++) addName(n, "parts", names.optString(i));
        save();
    }

    /** Host: a game finished the quest (theirs or the shared progress) and got this much experience from it. */
    private static void hostGain(Session s, String quest, String by, long xp) throws Exception {
        if (quest.isEmpty()) return;
        JSONObject n = entry(quest);
        JSONObject gains = n.optJSONObject("gains");
        if (gains == null) n.put("gains", gains = new JSONObject());
        gains.put(by, Math.max(xp, gains.optLong(by)));
        n.put("xp", Math.max(xp, n.optLong("xp")));
        addName(n, "parts", by);
        if (!doneSeen.containsKey(quest)) {
            doneSeen.put(quest, System.nanoTime());
            // Whoever is there as it ends took part too.
            String sys = n.optString("system");
            if (!sys.isEmpty()) {
                for (Map.Entry<Integer, multisector.net.FleetState.Received> e : s.getRemoteFleets().entrySet()) {
                    if (e.getValue().state != null && sys.equals(e.getValue().state.location)) addName(n, "parts", s.playerName(e.getKey()));
                }
                com.fs.starfarer.api.campaign.CampaignFleetAPI me = Global.getSector().getPlayerFleet();
                if (me != null && me.getContainingLocation() != null && sys.equals(FleetSync.locationId(me.getContainingLocation()))) {
                    addName(n, "parts", s.playerName(s.getMyId()));
                }
            }
        }
        save();
        dirty = true;
    }

    /** Host: everyone who took part gets what the finisher got in experience, less what their own copy gave them. */
    private static void payParticipants(Session s, long now) throws Exception {
        JSONObject r = record();
        Map<String, Integer> online = new HashMap<String, Integer>();
        for (Session.Player p : s.getPlayers()) online.put(p.name, p.id);
        String me = s.playerName(s.getMyId());
        boolean changed = false;
        for (Iterator<?> it = r.keys(); it.hasNext(); ) {
            String quest = (String) it.next();
            JSONObject n = r.getJSONObject(quest);
            long xp = n.optLong("xp");
            if (xp <= 0) continue;
            Long seen = doneSeen.get(quest);
            if (seen != null && now - seen < SETTLE_NANOS) continue; // their copies are still finishing
            JSONArray parts = n.optJSONArray("parts");
            JSONObject gains = n.optJSONObject("gains");
            for (int i = 0; parts != null && i < parts.length(); i++) {
                String who = parts.optString(i);
                if (who.isEmpty() || hasName(n, "paid", who)) continue;
                long due = xp - (gains == null ? 0L : gains.optLong(who));
                if (due <= 0) {
                    addName(n, "paid", who);
                    changed = true;
                    continue;
                }
                JSONObject pay = new JSONObject().put("e", "world").put("w", "storyxp").put("to", who)
                        .put("quest", quest).put("name", n.optString("name", quest)).put("xp", due);
                if (who.equals(me)) {
                    received(s, pay);
                } else if (online.containsKey(who) && s.isPlayerHere(online.get(who))) {
                    s.sendWorldEvent(pay.toString());
                } else {
                    continue; // when they're back
                }
                addName(n, "paid", who);
                changed = true;
                log.info("[MultiSector] " + who + " took part in \"" + n.optString("name") + "\": " + due + " experience");
            }
        }
        if (changed) save();
    }

    private static void received(Session s, JSONObject j) {
        String quest = j.optString("quest");
        if (!xpHad.add(quest)) return;
        long xp = j.optLong("xp");
        if (xp <= 0) return;
        Global.getSector().getPlayerStats().addXP(xp);
        Global.getSector().getPlayerStats().levelUpIfNeeded();
        s.notice("\"" + j.optString("name", quest) + "\" is complete: " + xp + " experience for taking part.");
    }

    // ---------------------------------------------------------------- every game: what's shown

    private static void show(JSONArray list) {
        if (list == null) return;
        Map<String, SharedStoryIntel> shown = new HashMap<String, SharedStoryIntel>();
        for (IntelInfoPlugin i : Global.getSector().getIntelManager().getIntel(SharedStoryIntel.class)) {
            shown.put(((SharedStoryIntel) i).getId(), (SharedStoryIntel) i);
        }
        Set<String> ownRunning = new HashSet<String>();
        for (BaseHubMission m : storyMissions()) {
            if (m.isEnding() || m.isEnded()) continue;
            String id = idOf(m);
            if (hostsCopy(Session.get(), id)) continue; // a copy of the host's: the shared entry is the live one
            ownRunning.add(id);
        }
        for (int i = 0; i < list.length(); i++) {
            JSONObject q = list.optJSONObject(i);
            if (q == null) continue;
            String id = q.optString("id");
            if (id.isEmpty()) continue;
            SharedStoryIntel intel = shown.get(id);
            boolean added = false;
            if (intel == null) {
                intel = new SharedStoryIntel(id);
                intel.update(q);
                Global.getSector().getIntelManager().addIntel(intel, true);
                added = true;
            }
            boolean changed = intel.update(q);
            intel.setHidden(ownRunning.contains(id)); // the game's own entry for it says more
            if (changed && !added && !intel.isHidden()) intel.sendUpdateIfPlayerHasIntel(null, false);
        }
    }

    private static String date() {
        try {
            return Global.getSector().getClock().getDateString();
        } catch (RuntimeException e) {
            return "";
        }
    }
}
