package multisector.sync;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.impl.campaign.ids.MemFlags;
import com.fs.starfarer.api.util.Misc;
import multisector.net.Session;
import org.apache.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONObject;
import org.lwjgl.util.vector.Vector2f;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A player's own mission targets, shown on every game where they are.
 *
 * <p>A mission (bar, contact, mission board) is made and run on its player's
 * game alone, and so is its target: when the player arrives, their game
 * spawns it. In a star system someone else owns ({@link NpcSync}), the other
 * players show the owner's world, which doesn't have it. So:
 * <ul>
 * <li><b>The mission's player owns the system:</b> their target is published
 *     with the rest of their fleets. Its tooltip says whose it is, and a lock
 *     on it is refused ({@link FleetLocks}): "this is X's mission target".</li>
 * <li><b>Someone else owns it:</b> the player's game sends its targets there
 *     itself, to everyone (positions 4 times a second, the exact fleet when
 *     it changes or every 5 s), and every other game there shows a stand-in.
 *     It goes away when the player stops sending (they left, the target is
 *     gone, or they now own the system and publish it the usual way).</li>
 * </ul>
 * Others can see a target and join its player's battle with it, but never
 * fight it alone: the mission is the player's, and only their game can
 * complete it. Stand-ins are never saved.
 *
 * <p>Message: {@code {"k":"mt","loc":id,"l":[{id,x,y,vx,vy,fa,st,b,[d]}]}}
 * over the social channel, where {@code d} is the fleet's exact copy (with
 * {@code fac}). An empty list: nothing of ours there any more.
 */
public final class MissionTargets {

    /** On a stand-in: the name of the player whose mission target it is. */
    public static final String MISSION_OF = "$multisector_missionOf";
    private static final String FROM_KEY = "$multisector_missionFrom";
    private static final String BATTLE_KEY = "$multisector_missionInBattle";

    private static final long SEND_NANOS = 250_000_000L;
    private static final long DETAILS_NANOS = 5_000_000_000L;
    /** A stand-in nobody has sent for this long is taken away. */
    private static final long STALE_NANOS = 3_000_000_000L;
    private static final float SNAP_DISTANCE = 2000f;
    private static final float FOLLOW_RATE = 6f;
    private static final float MAX_PREDICT_SECONDS = 1f;

    private static final Logger log = Global.getLogger(MissionTargets.class);

    private MissionTargets() {
    }

    // ---- sending
    private static String sentLoc = "";
    private static long nextSend;
    private static long nextDetails;
    private static final Map<String, Integer> sentHash = new HashMap<String, Integer>();
    /** Fleets already important when this world loaded (a friend's copy: the host's missions). */
    private static Set<String> fromSave;

    // ---- showing
    private static final class Shown {
        int from;
        String player;
        String loc;
        String id;
        float x, y, vx, vy, facing;
        long arrived;
        String status = "";
        boolean inBattle;
        JSONObject details;
        int detailsHash;
        int builtHash;
        CampaignFleetAPI fleet;
    }

    /** "player id:fleet id" -> what they sent. */
    private static final Map<String, Shown> shown = new HashMap<String, Shown>();
    private static long lastFrameNanos;

    // ================================================================ which fleets

    /**
     * One of our own missions' targets: an NPC fleet this game made important
     * for a mission. Not a bounty ("pbe": those are the host's world, shown
     * everywhere already), not a fleet we show for another player, and on a
     * friend's game not one that came with the host's save (the host's own
     * missions are in the copy too).
     */
    static boolean isOwnTarget(CampaignFleetAPI f) {
        if (f == null || f.isPlayerFleet() || f.isStationMode() || f.isExpired()) return false;
        if (f.getFleetData() == null || f.getFleetData().getNumMembers() <= 0) return false;
        MemoryAPI m = f.getMemoryWithoutUpdate();
        if (!m.getBoolean(MemFlags.ENTITY_MISSION_IMPORTANT)) return false;
        if (Misc.isImportantForReason(m, "pbe")) return false;
        // A story quest's fleet: anyone may face it and carry the story on (its exact copy takes the quest's part
        // along, FleetLocks), so it's nobody's own target. Before, each game's copy of the quest made its own, which
        // then showed on the others as that player's target, stuck "in battle with them".
        if (StoryQuests.storyQuestOf(f) != null) return false;
        if (m.getBoolean(NpcSync.MIRROR_FLAG) || m.getBoolean(NpcSync.DRIVEN_FLAG) || m.getBoolean(NpcSync.HIDDEN_FLAG)
                || m.getBoolean(PuppetManager.PUPPET_FLAG) || m.contains(MISSION_OF)) return false;
        if (Session.get().getState() == Session.State.CONNECTED && fromSave != null && fromSave.contains(f.getId())) {
            return false;
        }
        return true;
    }

    /** First frame after a load: which fleets the save itself made important (on a friend's copy, the host's). */
    static void atLoad() {
        if (fromSave != null) return;
        try {
            fromSave = importantAtLoad();
        } catch (RuntimeException e) {
            fromSave = new HashSet<String>();
            log.warn("[MultiSector] couldn't list the save's mission targets", e);
        }
    }

    private static Set<String> importantAtLoad() {
        Set<String> out = new HashSet<String>();
        List<LocationAPI> all = new ArrayList<LocationAPI>(Global.getSector().getStarSystems());
        all.add(Global.getSector().getHyperspace());
        for (LocationAPI loc : all) {
            for (CampaignFleetAPI f : loc.getFleets()) {
                if (f.getMemoryWithoutUpdate().getBoolean(MemFlags.ENTITY_MISSION_IMPORTANT)) out.add(f.getId());
            }
        }
        return out;
    }

    /** The player whose mission target this stand-in shows, or null if it isn't one. */
    static String missionOf(CampaignFleetAPI f) {
        if (f == null || !f.getMemoryWithoutUpdate().contains(MISSION_OF)) return null;
        return f.getMemoryWithoutUpdate().getString(MISSION_OF);
    }

    /** That stand-in's player id, or -1. */
    static int playerOf(CampaignFleetAPI f) {
        if (f == null || !f.getMemoryWithoutUpdate().contains(FROM_KEY)) return -1;
        Object o = f.getMemoryWithoutUpdate().get(FROM_KEY);
        return o instanceof Number ? ((Number) o).intValue() : -1;
    }

    /** True while that stand-in's player is in a battle with it. */
    static boolean inBattle(CampaignFleetAPI f) {
        return f != null && f.getMemoryWithoutUpdate().getBoolean(BATTLE_KEY);
    }

    // ================================================================ every frame

    /** Every frame while fleets are shared: send ours where needed, show everyone else's. */
    static void frame(Session s) {
        long now = System.nanoTime();
        try {
            send(s, now);
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't send our mission targets", e);
        }
        show(now);
    }

    private static void send(Session s, long now) throws Exception {
        if (now - nextSend < 0) return;
        nextSend = now + SEND_NANOS;
        CampaignFleetAPI me = Global.getSector().getPlayerFleet();
        LocationAPI loc = me == null ? null : me.getContainingLocation();
        int myId = s.getMyId();
        // Only while we follow someone else's world here; as the owner, NpcSync publishes them.
        boolean following = loc != null && myId >= 0 && s.ownerOf(myId) != myId && NpcSync.followedOwner() >= 0;
        String locId = following ? FleetSync.locationId(loc) : "";
        List<CampaignFleetAPI> mine = new ArrayList<CampaignFleetAPI>();
        if (following) {
            for (CampaignFleetAPI f : loc.getFleets()) {
                if (!isOwnTarget(f)) continue;
                if (loc.isHyperspace() && Misc.getDistance(f.getLocation(), me.getLocation()) > NpcSync.PUB_RADIUS) continue;
                mine.add(f);
            }
        }
        if (!sentLoc.isEmpty() && (mine.isEmpty() || !sentLoc.equals(locId))) {
            s.sendSocial(new JSONObject().put("k", "mt").put("loc", sentLoc).put("l", new JSONArray()).toString());
            sentLoc = "";
            sentHash.clear();
        }
        if (mine.isEmpty()) return;
        if (sentLoc.isEmpty()) {
            sentLoc = locId;
            nextDetails = now;
            log.info("[MultiSector] showing " + mine.size() + " of our mission targets to the players in " + locId);
        }
        boolean details = now - nextDetails >= 0;
        if (details) nextDetails = now + DETAILS_NANOS;
        JSONArray list = new JSONArray();
        Set<String> seen = new HashSet<String>();
        for (CampaignFleetAPI f : mine) {
            JSONObject e = new JSONObject().put("id", f.getId())
                    .put("x", f.getLocation().x).put("y", f.getLocation().y)
                    .put("vx", f.getVelocity().x).put("vy", f.getVelocity().y).put("fa", f.getFacing())
                    .put("st", status(f))
                    .put("b", f.getBattle() != null && me.getBattle() == f.getBattle() ? 1 : 0);
            JSONObject d = FleetLocks.exactCopy(f);
            d.put("fac", f.getFaction() == null ? Factions.INDEPENDENT : ColonySync.sharedFaction(f.getFaction().getId()));
            int h = d.toString().hashCode();
            Integer old = sentHash.get(f.getId());
            if (details || old == null || old != h) {
                e.put("d", d);
                sentHash.put(f.getId(), h);
            }
            seen.add(f.getId());
            list.put(e);
        }
        sentHash.keySet().retainAll(seen);
        s.sendSocial(new JSONObject().put("k", "mt").put("loc", locId).put("l", list).toString());
    }

    private static String status(CampaignFleetAPI f) {
        try {
            if (f.getAI() == null) return "";
            String o = f.getAI().getActionTextOverride();
            if (o != null && !o.isEmpty()) return o;
            if (f.getAI().getCurrentAssignment() != null) {
                String t = f.getAI().getCurrentAssignment().getActionText();
                return t == null ? "" : t;
            }
        } catch (Throwable ignored) {
            // some custom fleet AI
        }
        return "";
    }

    /** Another player sent their mission targets (Social). */
    static void received(int from, String player, JSONObject j) {
        String loc = j.optString("loc", "");
        JSONArray l = j.optJSONArray("l");
        long now = System.nanoTime();
        Set<String> keys = new HashSet<String>();
        for (int i = 0; l != null && i < l.length(); i++) {
            JSONObject e = l.optJSONObject(i);
            if (e == null || e.optString("id", "").isEmpty()) continue;
            String key = from + ":" + e.optString("id");
            keys.add(key);
            Shown sh = shown.get(key);
            if (sh == null) {
                sh = new Shown();
                sh.from = from;
                sh.id = e.optString("id");
                shown.put(key, sh);
            }
            sh.player = player;
            sh.loc = loc;
            sh.x = (float) e.optDouble("x");
            sh.y = (float) e.optDouble("y");
            sh.vx = (float) e.optDouble("vx");
            sh.vy = (float) e.optDouble("vy");
            sh.facing = (float) e.optDouble("fa");
            sh.status = e.optString("st", "");
            sh.inBattle = e.optInt("b", 0) == 1;
            sh.arrived = now;
            JSONObject d = e.optJSONObject("d");
            if (d != null) {
                sh.details = d;
                sh.detailsHash = d.toString().hashCode();
            }
        }
        // That player's targets they no longer sent.
        String prefix = from + ":";
        for (Iterator<Map.Entry<String, Shown>> it = shown.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, Shown> e = it.next();
            if (!e.getKey().startsWith(prefix) || keys.contains(e.getKey())) continue;
            remove(e.getValue());
            it.remove();
        }
    }

    private static void show(long now) {
        float dt = lastFrameNanos == 0 ? 0f : Math.min((now - lastFrameNanos) / 1e9f, 0.25f);
        lastFrameNanos = now;
        if (shown.isEmpty()) return;
        CampaignFleetAPI me = Global.getSector().getPlayerFleet();
        LocationAPI here = me == null ? null : me.getContainingLocation();
        String hereId = here == null ? "" : FleetSync.locationId(here);
        Session s = Session.get();
        for (Iterator<Map.Entry<String, Shown>> it = shown.entrySet().iterator(); it.hasNext(); ) {
            Shown sh = it.next().getValue();
            if (now - sh.arrived > STALE_NANOS || !s.isPlayerHere(sh.from)) {
                remove(sh);
                it.remove();
                continue;
            }
            if (!hereId.equals(sh.loc)) {
                remove(sh); // kept, in case we arrive while they're still there
                continue;
            }
            if (sh.fleet != null && sh.fleet.getContainingLocation() != here) remove(sh);
            if (sh.details == null) continue; // its ships come with the next full send
            boolean talking = sh.fleet != null && sh.fleet == NpcSync.dialogTarget();
            if (sh.fleet == null || (sh.builtHash != sh.detailsHash && !talking)) {
                if (sh.builtHash == sh.detailsHash && sh.fleet == null && sh.builtHash != 0) continue; // couldn't be made
                build(sh, here);
                if (sh.fleet == null) continue;
            }
            steer(sh, now, dt);
            MemoryAPI m = sh.fleet.getMemoryWithoutUpdate();
            if (sh.inBattle) m.set(BATTLE_KEY, true);
            else m.unset(BATTLE_KEY);
            if (sh.fleet.getAI() != null) {
                String text = sh.player + "'s mission target" + (sh.inBattle ? ", in battle with them"
                        : sh.status.isEmpty() ? "" : ": " + sh.status);
                if (!text.equals(sh.fleet.getAI().getActionTextOverride())) sh.fleet.getAI().setActionTextOverride(text);
            }
        }
    }

    private static void build(Shown sh, LocationAPI here) {
        sh.builtHash = sh.detailsHash;
        try {
            CampaignFleetAPI f = sh.fleet;
            if (f == null) {
                String fac = ColonySync.localFaction(sh.details.optString("fac", Factions.INDEPENDENT));
                if (fac == null || Global.getSector().getFaction(fac) == null) fac = Factions.INDEPENDENT;
                f = Global.getFactory().createEmptyFleet(fac, sh.details.optString("name", "Fleet"), true);
            }
            if (FleetLocks.fillExact(f, sh.details.getJSONArray("ships"), null) == null) {
                if (sh.fleet == null) log.warn("[MultiSector] couldn't show " + sh.player + "'s mission target (no ships this game knows)");
                return;
            }
            if (sh.fleet != null) return; // refitted in place
            f.setName(sh.details.optString("name", f.getName()));
            f.setNoAutoDespawn(true);
            f.setDoNotAdvanceAI(true);
            MemoryAPI m = f.getMemoryWithoutUpdate();
            m.set(NpcSync.MIRROR_FLAG, true);
            m.set(MISSION_OF, sh.player);
            m.set(FROM_KEY, sh.from);
            m.set(MemFlags.FLEET_IGNORES_OTHER_FLEETS, true);
            m.set(MemFlags.FLEET_IGNORED_BY_OTHER_FLEETS, true);
            here.addEntity(f);
            f.setLocation(sh.x, sh.y);
            f.setFacing(sh.facing);
            sh.fleet = f;
            log.info("[MultiSector] showing " + sh.player + "'s mission target " + f.getName());
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't show " + sh.player + "'s mission target", e);
        }
    }

    private static void steer(Shown sh, long now, float dt) {
        CampaignFleetAPI f = sh.fleet;
        float ahead = Math.min((now - sh.arrived) / 1e9f, MAX_PREDICT_SECONDS);
        float tx = sh.x + sh.vx * ahead;
        float ty = sh.y + sh.vy * ahead;
        Vector2f pos = f.getLocation();
        float dx = tx - pos.x;
        float dy = ty - pos.y;
        if (dx * dx + dy * dy > SNAP_DISTANCE * SNAP_DISTANCE) {
            f.setLocation(tx, ty);
        } else {
            float k = Math.min(1f, FOLLOW_RATE * dt);
            f.setLocation(pos.x + dx * k, pos.y + dy * k);
        }
        f.getVelocity().set(sh.vx, sh.vy);
        f.setFacing(sh.facing);
    }

    private static void remove(Shown sh) {
        if (sh.fleet == null) return;
        if (sh.fleet.getContainingLocation() != null) sh.fleet.getContainingLocation().removeEntity(sh.fleet);
        sh.fleet = null;
        sh.builtHash = 0;
    }

    // ================================================================ lifecycle

    /** Fleet sharing is off or the session ended: take every stand-in away, stop sending. */
    static void stop(Session s) {
        if (!sentLoc.isEmpty() && s.isActive()) {
            try {
                s.sendSocial(new JSONObject().put("k", "mt").put("loc", sentLoc).put("l", new JSONArray()).toString());
            } catch (Exception ignored) {
                // nothing to tell
            }
        }
        sentLoc = "";
        sentHash.clear();
        removeAll();
        shown.clear();
    }

    /** Before every save: no stand-in may be saved. They come back on the next frame. */
    static void releaseForSave() {
        removeAll();
    }

    private static void removeAll() {
        for (Shown sh : shown.values()) remove(sh);
    }

    /** A save is loading: drop references into the old world without touching it. */
    static void forget() {
        shown.clear();
        sentHash.clear();
        sentLoc = "";
        fromSave = null;
        lastFrameNanos = 0;
    }
}
