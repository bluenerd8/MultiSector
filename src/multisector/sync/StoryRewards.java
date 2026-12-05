package multisector.sync;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.BaseCampaignEventListener;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.CargoStackAPI;
import com.fs.starfarer.api.campaign.PlayerMarketTransaction;
import com.fs.starfarer.api.campaign.SpecialItemData;
import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.campaign.SpecialItemSpecAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.impl.campaign.ids.Tags;
import com.fs.starfarer.api.impl.campaign.missions.hub.BaseHubMission;
import multisector.character.ShipJson;
import multisector.net.Session;
import multisector.ui.MultiSectorConfig;
import org.apache.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A story quest's rewards, whatever they are and however they're given, for everyone to claim a copy of
 * ({@code shareStoryRewards}).
 *
 * <p>Quests give rewards every which way: The Usurpers adds its ship from its own code, others from dialog
 * scripts, the Ziggurat by being recovered after a battle, and mods as they like. So nothing hooks the giving.
 * Instead, every game watches what the player gains during a <b>story moment</b>: a story quest's stage or a story
 * flag changing. The fleet and the special items in cargo are noted before every dialog, and every second on the
 * map; when a story moment ends (its dialog closes, or on the map at once), what was added is that quest's reward:
 * new ships (exactly as given) and special items (Janus-like devices, blueprints, cores' kin). Not credits,
 * experience, reputation or contacts (they're each player's own), not ordinary cargo, and nothing bought or taken
 * from storage meanwhile.
 *
 * <p>The game that got it tells the host ({@code "storyreward"}). The host keeps the first one for each quest
 * stage in its save, with the choice the finisher made already in it (the ship they chose is the ship there is),
 * and everyone sees it in F6 to claim a copy of, once each. The three rewards {@link WorldStory} gives by name
 * (Janus Device, Ziggurat, planetkiller) stay its own.
 */
public final class StoryRewards extends BaseCampaignEventListener {

    private static final Logger log = Global.getLogger(StoryRewards.class);
    private static final String KEY = "multisector_story_rewards";
    private static final long CHECK_NANOS = 1_000_000_000L;
    private static final long BROADCAST_NANOS = 60_000_000_000L;
    /** WorldStory's own rewards: never twice. */
    private static final Set<String> OWN_ITEMS = new HashSet<String>(java.util.Arrays.asList("janus", "planetkiller"));

    /** One claimable reward, for the players window. */
    public static final class Reward {
        public final String key, quest, by, date, text;
        public final Set<String> had;

        Reward(String key, String quest, String by, String date, String text, Set<String> had) {
            this.key = key;
            this.quest = quest;
            this.by = by;
            this.date = date;
            this.text = text;
            this.had = had;
        }
    }

    // watching
    private static long nextCheck;
    private static boolean inDialog, started;
    /** The dialog was a fleet encounter: ships got there were recovered after a battle, not given. */
    private static boolean encounter;
    private static Set<String> baseShips = new HashSet<String>();
    private static Map<String, Integer> baseItems = new HashMap<String, Integer>();
    private static Map<String, String> baseStages = new HashMap<String, String>();
    private static Map<String, String> baseFlags = new HashMap<String, String>();
    private static long baseXp;
    private static final Set<String> boughtShips = new HashSet<String>();
    /** Story flags another player's progress set here since the base: their moment, not ours. */
    private static final Set<String> remoteFlags = new HashSet<String>();
    private static final Map<String, Integer> boughtItems = new HashMap<String, Integer>();
    // host
    private static JSONObject record;
    private static boolean dirty;
    private static long nextBroadcast;
    // friend
    private static JSONArray hostList;
    private static boolean rewardsOn = true;
    private static final Set<String> pending = new HashSet<String>();
    private static final Set<String> given = new HashSet<String>();

    public StoryRewards() {
        super(false);
    }

    public static void forget() {
        nextCheck = nextBroadcast = 0;
        inDialog = started = false;
        baseShips = new HashSet<String>();
        baseItems = new HashMap<String, Integer>();
        baseStages = new HashMap<String, String>();
        baseFlags = new HashMap<String, String>();
        boughtShips.clear();
        boughtItems.clear();
        remoteFlags.clear();
        record = null;
        dirty = false;
        hostList = null;
        rewardsOn = true;
        pending.clear();
        given.clear();
    }

    /** StoryFlags set this one from another player's game. */
    static void remoteFlag(String key) {
        remoteFlags.add(key);
    }

    static boolean handles(String w) {
        return "storyreward".equals(w) || "storyrewards".equals(w) || "storyrewardclaim".equals(w);
    }

    // ---------------------------------------------------------------- bought, not given

    @Override
    public void reportPlayerMarketTransaction(PlayerMarketTransaction t) {
        try {
            for (PlayerMarketTransaction.ShipSaleInfo i : t.getShipsBought()) {
                if (i.getMember() != null) boughtShips.add(i.getMember().getId());
            }
            for (CargoStackAPI st : t.getBought().getStacksCopy()) {
                String k = itemKey(st);
                if (k != null) boughtItems.put(k, boughtItems.containsKey(k) ? boughtItems.get(k) + (int) st.getSize() : (int) st.getSize());
            }
        } catch (RuntimeException ignored) {
            // a trade we can't read: nothing to leave out
        }
    }

    // ---------------------------------------------------------------- watching for story moments

    static void frame(Session s, long now) throws Exception {
        if (!MultiSectorConfig.isShareStoryProgress() || now - nextCheck < 0) return;
        nextCheck = now + CHECK_NANOS;
        CampaignFleetAPI me = Global.getSector().getPlayerFleet();
        if (me == null) return;
        CampaignUIAPI ui = Global.getSector().getCampaignUI();
        boolean dialog = ui != null && (ui.getCurrentInteractionDialog() != null || ui.isShowingDialog());
        if (dialog) {
            inDialog = true; // what we had before it stays the base until it closes
            com.fs.starfarer.api.campaign.InteractionDialogAPI d = ui.getCurrentInteractionDialog();
            if (d != null && d.getPlugin() instanceof com.fs.starfarer.api.impl.campaign.FleetInteractionDialogPluginImpl) encounter = true;
        } else {
            Map<String, String> stages = stages();
            Map<String, String> flags = flags();
            Set<String> ships = ships(me);
            Map<String, Integer> items = items(me.getCargo());
            long xp = Global.getSector().getPlayerStats().getXP();
            if (started) {
                // A story quest completed here (our doing or the shared progress's): what it gave us in experience,
                // so the host can make everyone who took part even with whoever finished it.
                for (Map.Entry<String, String> e : stages.entrySet()) {
                    String was = baseStages.get(e.getKey());
                    if (!e.getValue().endsWith(" - Completed") || (was != null && was.endsWith(" - Completed"))) continue;
                    StoryQuests.completedHere(s, e.getKey(), Math.max(0L, xp - baseXp));
                }
            }
            // Ours: a story flag our game changed, or a quest that moved on with no one else's progress arriving.
            boolean localFlag = false;
            for (Map.Entry<String, String> e : flags.entrySet()) {
                if (!e.getValue().equals(baseFlags.get(e.getKey())) && !remoteFlags.contains(e.getKey())) localFlag = true;
            }
            boolean stageMoved = !stages.equals(baseStages);
            if (started && (localFlag || (stageMoved && remoteFlags.isEmpty()))) moment(s, me, stages, flags, ships, items);
            started = true;
            inDialog = false;
            baseShips = ships;
            baseItems = items;
            baseStages = stages;
            baseFlags = flags;
            baseXp = xp;
            boughtShips.clear();
            boughtItems.clear();
            remoteFlags.clear();
            encounter = false;
        }
        if (s.getState() == Session.State.HOSTING && (dirty || now - nextBroadcast > 0)) {
            dirty = false;
            nextBroadcast = now + BROADCAST_NANOS;
            broadcast(s);
        }
    }

    /** A story moment ended: what was added since, without what was bought, is its reward. */
    private static void moment(Session s, CampaignFleetAPI me, Map<String, String> stages, Map<String, String> flags,
                               Set<String> ships, Map<String, Integer> items) throws Exception {
        JSONArray gotShips = new JSONArray();
        List<String> names = new ArrayList<String>();
        for (FleetMemberAPI m : me.getFleetData().getMembersListCopy()) {
            if (encounter) break; // recovered after a battle: the battle's, not the story's
            if (m.isFighterWing() || baseShips.contains(m.getId()) || boughtShips.contains(m.getId())) continue;
            if (m.getHullId() != null && m.getHullId().startsWith("ziggurat")) continue; // WorldStory's
            JSONObject j = ShipJson.ship(m);
            j.put("label", m.getHullSpec().getHullName());
            gotShips.put(j);
            names.add(m.getHullSpec().getHullName() + " (" + m.getHullSpec().getDesignation() + ")");
        }
        JSONArray gotItems = new JSONArray();
        for (Map.Entry<String, Integer> e : items.entrySet()) {
            int had = baseItems.containsKey(e.getKey()) ? baseItems.get(e.getKey()) : 0;
            int bought = boughtItems.containsKey(e.getKey()) ? boughtItems.get(e.getKey()) : 0;
            int n = e.getValue() - had - bought;
            if (n <= 0) continue;
            String[] k = e.getKey().split("\\|", 2);
            if (OWN_ITEMS.contains(k[0])) continue;
            String label = itemName(k[0], k.length > 1 ? k[1] : null);
            gotItems.put(new JSONObject().put("id", k[0]).put("data", k.length > 1 ? k[1] : JSONObject.NULL)
                    .put("qty", n).put("label", label));
            names.add((n > 1 ? n + " × " : "") + label);
        }
        if (gotShips.length() == 0 && gotItems.length() == 0) return;

        // Whose: a story quest that moved on, or else the story flag that changed.
        String quest = null, questName = null, stage = null;
        for (Map.Entry<String, String> e : stages.entrySet()) {
            String was = baseStages.get(e.getKey());
            if (e.getValue().equals(was)) continue;
            quest = e.getKey();
            stage = was == null ? "start" : was;
            break;
        }
        if (quest != null) {
            questName = questName(quest);
        } else {
            for (Map.Entry<String, String> e : flags.entrySet()) {
                if (e.getValue().equals(baseFlags.get(e.getKey())) || remoteFlags.contains(e.getKey())) continue;
                quest = e.getKey();
                break;
            }
            if (quest == null) return;
            stage = "";
            questName = "A story event";
        }
        String me2 = s.playerName(s.getMyId());
        JSONObject r = new JSONObject().put("quest", quest).put("name", questName).put("stage", stage)
                .put("ships", gotShips).put("items", gotItems).put("text", join(names));
        log.info("[MultiSector] story reward here (" + questName + "): " + join(names));
        if (s.getState() == Session.State.HOSTING) hostReport(s, r, me2);
        else s.sendWorldEvent(new JSONObject().put("e", "world").put("w", "storyreward").put("r", r).put("by", me2).toString());
    }

    private static Map<String, String> stages() {
        Map<String, String> out = new HashMap<String, String>();
        for (IntelInfoPlugin i : Global.getSector().getIntelManager().getIntel()) {
            if (!(i instanceof BaseHubMission)) continue;
            BaseHubMission m = (BaseHubMission) i;
            try {
                if (!m.getIntelTags(null).contains(Tags.INTEL_STORY)) continue;
                String id = m.getMissionId() == null ? m.getClass().getSimpleName() : m.getMissionId();
                out.put(id, String.valueOf(m.getCurrentStage()) + (m.getPostfixForState() == null ? "" : m.getPostfixForState()));
            } catch (RuntimeException ignored) {
                // not one we can read
            }
        }
        return out;
    }

    private static String questName(String id) {
        for (IntelInfoPlugin i : Global.getSector().getIntelManager().getIntel()) {
            if (i instanceof BaseHubMission && id.equals(((BaseHubMission) i).getMissionId())) {
                return ((BaseHubMission) i).getBaseName();
            }
        }
        return id;
    }

    private static Map<String, String> flags() {
        Map<String, String> out = new HashMap<String, String>();
        MemoryAPI g = Global.getSector().getMemoryWithoutUpdate();
        for (String key : g.getKeys()) {
            if (!StoryFlags.isStory(key)) continue;
            Object v = g.get(key);
            if (v instanceof Boolean || v instanceof Number || v instanceof String) out.put(key, String.valueOf(v));
        }
        return out;
    }

    private static Set<String> ships(CampaignFleetAPI me) {
        Set<String> out = new HashSet<String>();
        for (FleetMemberAPI m : me.getFleetData().getMembersListCopy()) out.add(m.getId());
        return out;
    }

    private static Map<String, Integer> items(CargoAPI cargo) {
        Map<String, Integer> out = new HashMap<String, Integer>();
        for (CargoStackAPI st : cargo.getStacksCopy()) {
            String k = itemKey(st);
            if (k != null) out.put(k, (out.containsKey(k) ? out.get(k) : 0) + (int) st.getSize());
        }
        return out;
    }

    private static String itemKey(CargoStackAPI st) {
        if (st == null || !st.isSpecialStack() || st.getSpecialDataIfSpecial() == null) return null;
        SpecialItemData d = st.getSpecialDataIfSpecial();
        return d.getId() + (d.getData() == null ? "" : "|" + d.getData());
    }

    private static String itemName(String id, String data) {
        try {
            SpecialItemSpecAPI spec = Global.getSettings().getSpecialItemSpec(id);
            String n = spec == null ? id : spec.getName();
            return data == null ? n : n + " (" + data + ")";
        } catch (RuntimeException e) {
            return id;
        }
    }

    private static String join(List<String> parts) {
        StringBuilder b = new StringBuilder();
        for (String p : parts) b.append(b.length() == 0 ? "" : ", ").append(p);
        return b.toString();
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

    /** A quest stage's reward: the first one got is the one there is; anyone else who got it has had it. */
    private static void hostReport(Session s, JSONObject r, String by) throws Exception {
        String key = r.optString("quest") + "|" + r.optString("stage");
        JSONObject rec = record();
        JSONObject had = rec.optJSONObject(key);
        if (had != null) {
            addHad(had, by);
        } else {
            JSONObject n = new JSONObject(r.toString());
            n.put("key", key).put("by", by).put("date", date()).put("had", new JSONArray().put(by));
            rec.put(key, n);
            log.info("[MultiSector] story reward recorded: " + r.optString("name") + " gave " + by + " " + r.optString("text"));
            s.notice(by + " got " + r.optString("text") + " from \"" + r.optString("name") + "\"."
                    + (MultiSectorConfig.isShareStoryRewards() ? " Everyone can claim a copy in the players window (F6)." : ""));
        }
        save();
        dirty = true;
    }

    private static void broadcast(Session s) throws Exception {
        JSONArray list = new JSONArray();
        JSONObject rec = record();
        for (Iterator<?> it = rec.keys(); it.hasNext(); ) list.put(rec.getJSONObject((String) it.next()));
        if (list.length() == 0) return;
        s.sendWorldEvent(new JSONObject().put("e", "world").put("w", "storyrewards")
                .put("rewards", MultiSectorConfig.isShareStoryRewards()).put("list", list).toString());
    }

    static void apply(JSONObject j) throws Exception {
        Session s = Session.get();
        String w = j.optString("w");
        boolean host = s.getState() == Session.State.HOSTING;
        if ("storyreward".equals(w)) {
            if (!host) return;
            JSONObject r = j.optJSONObject("r");
            if (r != null) hostReport(s, r, j.optString("by", "Someone"));
        } else if ("storyrewardclaim".equals(w)) {
            if (!host) return;
            String key = j.optString("key"), by = j.optString("by", "Someone");
            JSONObject rec = record().optJSONObject(key);
            if (rec == null || !MultiSectorConfig.isShareStoryRewards() || had(rec).contains(by)) {
                dirty = true; // they'll see why in the next list
                return;
            }
            addHad(rec, by);
            save();
            dirty = true;
            log.info("[MultiSector] " + by + " claimed the story reward " + rec.optString("text"));
        } else if ("storyrewards".equals(w)) {
            if (host) return;
            hostList = j.optJSONArray("list");
            rewardsOn = j.optBoolean("rewards", true);
            if (!rewardsOn) pending.clear();
            String me = s.playerName(s.getMyId());
            for (int i = 0; hostList != null && i < hostList.length(); i++) {
                JSONObject rec = hostList.optJSONObject(i);
                String key = rec == null ? "" : rec.optString("key");
                if (!pending.contains(key) || !had(rec).contains(me)) continue;
                pending.remove(key);
                give(s, rec);
            }
        }
    }

    // ---------------------------------------------------------------- the players window

    private static Set<String> had(JSONObject rec) {
        Set<String> out = new HashSet<String>();
        JSONArray a = rec.optJSONArray("had");
        for (int i = 0; a != null && i < a.length(); i++) out.add(a.optString(i));
        return out;
    }

    private static void addHad(JSONObject rec, String by) throws Exception {
        if (had(rec).contains(by)) return;
        JSONArray a = rec.optJSONArray("had");
        if (a == null) rec.put("had", a = new JSONArray());
        a.put(by);
    }

    private static List<JSONObject> current() {
        List<JSONObject> out = new ArrayList<JSONObject>();
        if (Session.get().getState() == Session.State.HOSTING) {
            JSONObject rec = record();
            for (Iterator<?> it = rec.keys(); it.hasNext(); ) out.add(rec.optJSONObject((String) it.next()));
        } else if (hostList != null) {
            for (int i = 0; i < hostList.length(); i++) out.add(hostList.optJSONObject(i));
        }
        return out;
    }

    /** Every story reward someone has got, for F6. */
    public static List<Reward> all() {
        List<Reward> out = new ArrayList<Reward>();
        for (JSONObject r : current()) {
            if (r == null) continue;
            out.add(new Reward(r.optString("key"), r.optString("name"), r.optString("by", "?"), r.optString("date", ""),
                    r.optString("text"), Collections.unmodifiableSet(had(r))));
        }
        return out;
    }

    public static boolean rewardsShared() {
        return Session.get().getState() == Session.State.HOSTING ? MultiSectorConfig.isShareStoryRewards() : rewardsOn;
    }

    public static boolean claimPending(String key) {
        return pending.contains(key);
    }

    /** Asks the host for a copy of a story reward. Returns what to tell the player. */
    public static String claim(String key) {
        Session s = Session.get();
        String me = s.playerName(s.getMyId());
        try {
            JSONObject rec = null;
            for (JSONObject r : current()) if (r != null && key.equals(r.optString("key"))) rec = r;
            if (rec == null) return "That reward isn't on record.";
            if (had(rec).contains(me) || given.contains(key)) return "You've had that reward already.";
            if (!rewardsShared()) return "Story rewards are kept to whoever got them (host settings).";
            if (s.getState() == Session.State.HOSTING) {
                addHad(rec, me);
                save();
                dirty = true;
                give(s, rec);
                return "Claimed " + rec.optString("text") + ".";
            }
            pending.add(key);
            s.sendWorldEvent(new JSONObject().put("e", "world").put("w", "storyrewardclaim").put("key", key).put("by", me).toString());
            return "Asked the host for " + rec.optString("text") + "...";
        } catch (Exception e) {
            return "Couldn't claim it: " + e.getMessage();
        }
    }

    /** A copy of it, here: the ships as they were given, the items. */
    private static void give(Session s, JSONObject rec) throws Exception {
        String key = rec.optString("key");
        if (!given.add(key)) return;
        CampaignFleetAPI me = Global.getSector().getPlayerFleet();
        if (me == null) return;
        List<String> skipped = new ArrayList<String>();
        JSONArray ships = rec.optJSONArray("ships");
        for (int i = 0; ships != null && i < ships.length(); i++) {
            FleetMemberAPI m = ShipJson.buildShip(ships.getJSONObject(i), skipped);
            if (m == null) continue;
            me.getFleetData().addFleetMember(m);
            m.getRepairTracker().setCR(m.getRepairTracker().getMaxCR());
            m.getStatus().setHullFraction(1f);
        }
        JSONArray items = rec.optJSONArray("items");
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONObject it = items.getJSONObject(i);
            String data = it.isNull("data") ? null : it.optString("data", null);
            me.getCargo().addSpecial(new SpecialItemData(it.optString("id"), data), it.optInt("qty", 1));
        }
        me.getFleetData().setSyncNeeded();
        s.notice("Claimed " + rec.optString("text") + " from \"" + rec.optString("name") + "\"."
                + (skipped.isEmpty() ? "" : " Missing here (mods?): " + skipped + "."));
        log.info("[MultiSector] claimed the story reward " + rec.optString("text") + (skipped.isEmpty() ? "" : ", missing " + skipped));
    }

    private static String date() {
        try {
            return Global.getSector().getClock().getDateString();
        } catch (RuntimeException e) {
            return "";
        }
    }
}
