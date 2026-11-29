package multisector.sync;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.impl.campaign.ids.MemFlags;
import com.fs.starfarer.api.util.Misc;
import multisector.net.Session;
import multisector.nex.Nex;
import multisector.ui.MultiSectorConfig;
import org.apache.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONObject;
import org.lwjgl.util.vector.Vector2f;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Nexerelin's war fleets on every game (phase 2 of sharing its world):
 * invasions, raids, base strikes, sat bombs, colony expeditions and defence
 * fleets, which only the host's Nexerelin sends out.
 *
 * <p>The game makes an operation's fleets real only within 1.6 ly of its own
 * player, and abstract everywhere else. On the host's game that left nothing
 * for a friend far from the host to see or stop: their colony could fall to an
 * invasion that was never there to fight.
 * <ul>
 * <li><b>The host</b> makes a war route real when a friend is within
 *     {@link #NEAR_LY} of it (Nexerelin's own force-spawn), and keeps it while
 *     they're near ({@link #FAR_LY} lets go). It sends every war fleet that
 *     shares a place with a friend, 4 times a second, with its exact ships every
 *     5 s or when they change: {@code {"k":"wf","l":[{h,loc,x,y,vx,vy,fa,st,b,[d]}]}}.
 *     Handles start at {@link #HANDLE_BASE}, apart from {@link NpcSync}'s.</li>
 * <li><b>A friend</b> there shows a stand-in, unless they follow the host's
 *     world in that place (then it's one of the host's fleets shown the usual
 *     way). Clicking it asks the host for it ({@link FleetLocks}): it's held on
 *     the host's game, fought here as its exact copy, and the ships lost come
 *     off the real fleet. Its operation is told ({@code NexBridge.noteLosses}),
 *     so a beaten invasion arrives weaker, or not at all.</li>
 * <li><b>A friend's copy's own</b> war operations (under way when it was
 *     downloaded) are the host's and hold still while connected.</li>
 * </ul>
 * Stand-ins are never saved; forced routes are handed back before every save.
 */
public final class WarFleets {

    /** War fleet handles start here, so they never meet NpcSync's. */
    static final int HANDLE_BASE = 1_000_000;
    /** On a stand-in: the host's handle for it. */
    static final String WAR_HANDLE = "$multisector_warHandle";
    static final float NEAR_LY = 1.6f;
    static final float FAR_LY = 2.5f;

    private static final long FORCE_NANOS = 1_000_000_000L;
    private static final long SEND_NANOS = 250_000_000L;
    private static final long DETAILS_NANOS = 5_000_000_000L;
    private static final long STALE_NANOS = 3_000_000_000L;
    private static final long PAUSE_NANOS = 2_000_000_000L;
    private static final float SNAP_DISTANCE = 2000f;
    private static final float FOLLOW_RATE = 6f;
    private static final float MAX_PREDICT_SECONDS = 1f;

    private static final Logger log = Global.getLogger(WarFleets.class);

    private WarFleets() {
    }

    // ---- host
    private static final Map<CampaignFleetAPI, Integer> handles = new IdentityHashMap<CampaignFleetAPI, Integer>();
    private static final Map<Integer, CampaignFleetAPI> byHandle = new HashMap<Integer, CampaignFleetAPI>();
    private static final Map<Integer, Integer> sentHash = new HashMap<Integer, Integer>();
    private static int nextHandle = HANDLE_BASE;
    private static boolean sentAny;
    private static long nextForce, nextSend, nextDetails;

    // ---- friend
    private static final class Shown {
        int handle;
        String loc = "";
        float x, y, vx, vy, facing;
        long arrived;
        String status = "";
        JSONObject details;
        int detailsHash;
        int builtHash;
        CampaignFleetAPI fleet;
    }

    private static final Map<Integer, Shown> shown = new HashMap<Integer, Shown>();
    private static long lastFrameNanos, nextPause;

    private static boolean on() {
        return Nex.enabled() && MultiSectorConfig.isNexerelinFromHost();
    }

    // ================================================================ every frame (NpcSync, fleets shared)

    static void frame(Session s) {
        if (!on()) return;
        long now = System.nanoTime();
        try {
            if (s.getState() == Session.State.HOSTING) hostFrame(s, now);
            else if (s.getState() == Session.State.CONNECTED) friendFrame(s, now);
        } catch (Exception e) {
            log.warn("[MultiSector] Nexerelin's war fleets failed this frame", e);
        }
    }

    // ================================================================ host

    private static void hostFrame(Session s, long now) throws Exception {
        FleetLocks.ownerFrame(); // war fleets a friend holds stay frozen, wherever we are
        if (now - nextForce >= 0) {
            nextForce = now + FORCE_NANOS;
            List<Vector2f> friends = new ArrayList<Vector2f>();
            for (Session.Player p : s.getPlayers()) {
                if (p.isHost) continue;
                CampaignFleetAPI pf = PuppetManager.fleetOf(p.id);
                if (pf != null && pf.getContainingLocation() != null) friends.add(new Vector2f(pf.getLocationInHyperspace()));
            }
            Nex.forceWarNear(friends, NEAR_LY, FAR_LY);
        }
        if (now - nextSend < 0) return;
        nextSend = now + SEND_NANOS;
        boolean details = now - nextDetails >= 0;
        if (details) nextDetails = now + DETAILS_NANOS;

        // Where the friends are, by place.
        Map<LocationAPI, List<Vector2f>> friendsAt = new IdentityHashMap<LocationAPI, List<Vector2f>>();
        for (Session.Player p : s.getPlayers()) {
            if (p.isHost) continue;
            CampaignFleetAPI pf = PuppetManager.fleetOf(p.id);
            if (pf == null || pf.getContainingLocation() == null) continue;
            List<Vector2f> l = friendsAt.get(pf.getContainingLocation());
            if (l == null) friendsAt.put(pf.getContainingLocation(), l = new ArrayList<Vector2f>());
            l.add(new Vector2f(pf.getLocation()));
        }

        JSONArray list = new JSONArray();
        Set<Integer> seen = new HashSet<Integer>();
        for (CampaignFleetAPI f : Nex.warFleets()) {
            LocationAPI loc = f.getContainingLocation();
            List<Vector2f> there = friendsAt.get(loc);
            if (there == null || !near(f, loc, there)) continue;
            Integer h = handles.get(f);
            if (h == null) {
                h = nextHandle++;
                handles.put(f, h);
                log.info("[MultiSector] showing " + f.getName() + " (Nexerelin) to the players near it");
            }
            byHandle.put(h, f);
            seen.add(h);
            JSONObject e = new JSONObject().put("h", h).put("loc", FleetSync.locationId(loc))
                    .put("x", f.getLocation().x).put("y", f.getLocation().y)
                    .put("vx", f.getVelocity().x).put("vy", f.getVelocity().y).put("fa", f.getFacing())
                    .put("st", status(f));
            JSONObject d = FleetLocks.exactCopy(f);
            d.put("fac", f.getFaction() == null ? Factions.INDEPENDENT : f.getFaction().getId());
            int hash = d.toString().hashCode();
            Integer old = sentHash.get(h);
            if (details || old == null || old != hash) {
                e.put("d", d);
                sentHash.put(h, hash);
            }
            list.put(e);
        }
        // Keep what a friend holds until they're done with it; forget the rest.
        for (Iterator<Map.Entry<Integer, CampaignFleetAPI>> it = byHandle.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Integer, CampaignFleetAPI> e = it.next();
            CampaignFleetAPI f = e.getValue();
            boolean alive = f.isAlive() && f.getContainingLocation() != null;
            if (seen.contains(e.getKey()) || (alive && FleetLocks.isHeld(f))) continue;
            it.remove();
            sentHash.remove(e.getKey());
            if (!alive) handles.remove(f);
        }
        if (list.length() == 0 && !sentAny) return;
        sentAny = list.length() > 0;
        s.sendSocial(new JSONObject().put("k", "wf").put("l", list).toString());
    }

    private static boolean near(CampaignFleetAPI f, LocationAPI loc, List<Vector2f> friends) {
        if (!loc.isHyperspace()) return true;
        for (Vector2f p : friends) if (Misc.getDistance(p, f.getLocation()) <= NpcSync.PUB_RADIUS) return true;
        return false;
    }

    private static String status(CampaignFleetAPI f) {
        String holder = FleetLocks.holderOf(f);
        if (holder != null) return FleetLocks.statusFor(holder);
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

    /** Host: the lock table with our war fleets in it too (FleetLocks answers claims from it). */
    static Map<Integer, CampaignFleetAPI> withWar(Map<Integer, CampaignFleetAPI> npc) {
        if (byHandle.isEmpty()) return npc;
        Map<Integer, CampaignFleetAPI> all = new HashMap<Integer, CampaignFleetAPI>(npc);
        all.putAll(byHandle);
        return all;
    }

    static boolean isWarHandle(int handle) {
        return handle >= HANDLE_BASE;
    }

    // ================================================================ friend

    private static void friendFrame(Session s, long now) {
        FleetLocks.followerFrame(s); // a fight with a war fleet ended: what it lost goes to the host
        if (now - nextPause >= 0) {
            nextPause = now + PAUSE_NANOS;
            int n = Nex.pauseLocalWar();
            if (n > 0) log.info("[MultiSector] " + n + " of this copy's own Nexerelin war fleets taken in: the host's are shown instead");
        }
        show(now);
    }

    /** The host's war fleets near us (Social). */
    static void received(Session s, int from, JSONObject j) {
        if (from != Session.hostId() || !on()) return;
        JSONArray l = j.optJSONArray("l");
        long now = System.nanoTime();
        Set<Integer> keys = new HashSet<Integer>();
        for (int i = 0; l != null && i < l.length(); i++) {
            JSONObject e = l.optJSONObject(i);
            if (e == null || !e.has("h")) continue;
            int h = e.optInt("h");
            keys.add(h);
            Shown sh = shown.get(h);
            if (sh == null) {
                sh = new Shown();
                sh.handle = h;
                shown.put(h, sh);
            }
            sh.loc = e.optString("loc", "");
            sh.x = (float) e.optDouble("x");
            sh.y = (float) e.optDouble("y");
            sh.vx = (float) e.optDouble("vx");
            sh.vy = (float) e.optDouble("vy");
            sh.facing = (float) e.optDouble("fa");
            sh.status = e.optString("st", "");
            sh.arrived = now;
            JSONObject d = e.optJSONObject("d");
            if (d != null) {
                sh.details = d;
                sh.detailsHash = d.toString().hashCode();
            }
        }
        for (Iterator<Map.Entry<Integer, Shown>> it = shown.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Integer, Shown> e = it.next();
            if (keys.contains(e.getKey())) continue;
            if (FleetLocks.isActive(e.getValue().fleet)) continue; // we're fighting it: the host will say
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
        boolean hostsWorldHere = NpcSync.followedOwner() == Session.hostId(); // then it's shown the usual way
        for (Iterator<Map.Entry<Integer, Shown>> it = shown.entrySet().iterator(); it.hasNext(); ) {
            Shown sh = it.next().getValue();
            if (FleetLocks.isActive(sh.fleet)) continue; // ours to fight right now
            if (now - sh.arrived > STALE_NANOS) {
                remove(sh);
                it.remove();
                continue;
            }
            if (!hereId.equals(sh.loc) || hostsWorldHere) {
                remove(sh);
                continue;
            }
            if (sh.fleet != null && (sh.fleet.getContainingLocation() != here || !sh.fleet.isAlive())) remove(sh);
            if (sh.details == null) continue;
            if (FleetLocks.isAwaiting(sh.handle, sh.detailsHash)) {
                if (sh.fleet == null) continue; // its battle result is on its way to the host
            }
            boolean talking = sh.fleet != null && sh.fleet == NpcSync.dialogTarget();
            if (sh.fleet == null || (sh.builtHash != sh.detailsHash && !talking)) {
                if (sh.builtHash == sh.detailsHash && sh.fleet == null && sh.builtHash != 0) continue; // couldn't be made
                build(sh, here);
                if (sh.fleet == null) continue;
            }
            if (talking) continue;
            steer(sh, now, dt);
            if (sh.fleet.getAI() != null && !sh.status.equals(sh.fleet.getAI().getActionTextOverride())) {
                sh.fleet.getAI().setActionTextOverride(sh.status.isEmpty() ? null : sh.status);
            }
        }
    }

    private static void build(Shown sh, LocationAPI here) {
        sh.builtHash = sh.detailsHash;
        try {
            CampaignFleetAPI f = sh.fleet;
            if (f == null) {
                String fac = sh.details.optString("fac", Factions.INDEPENDENT);
                if (Global.getSector().getFaction(fac) == null) fac = Factions.INDEPENDENT;
                f = Global.getFactory().createEmptyFleet(fac, sh.details.optString("name", "Fleet"), true);
            }
            if (FleetLocks.fillExact(f, sh.details.getJSONArray("ships"), null) == null) {
                if (sh.fleet == null) log.warn("[MultiSector] couldn't show the host's war fleet " + sh.details.optString("name") + " (no ships this game knows)");
                return;
            }
            if (sh.fleet != null) return; // refitted in place
            f.setName(sh.details.optString("name", f.getName()));
            f.setNoAutoDespawn(true);
            f.setDoNotAdvanceAI(true);
            MemoryAPI m = f.getMemoryWithoutUpdate();
            m.set(NpcSync.MIRROR_FLAG, true);
            m.set(WAR_HANDLE, sh.handle);
            m.set(MemFlags.FLEET_IGNORES_OTHER_FLEETS, true);
            m.set(MemFlags.FLEET_IGNORED_BY_OTHER_FLEETS, true);
            here.addEntity(f);
            f.setLocation(sh.x, sh.y);
            f.setFacing(sh.facing);
            sh.fleet = f;
            log.info("[MultiSector] showing the host's war fleet " + f.getName());
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't show the host's war fleet", e);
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
        if (FleetLocks.isActive(sh.fleet)) return;
        if (sh.fleet.getContainingLocation() != null) sh.fleet.getContainingLocation().removeEntity(sh.fleet);
        sh.fleet = null;
        sh.builtHash = 0;
    }

    /** One of the host's war fleets, shown here: its handle, or -1. */
    static int handleOf(CampaignFleetAPI f) {
        if (f == null || !f.getMemoryWithoutUpdate().contains(WAR_HANDLE)) return -1;
        Object o = f.getMemoryWithoutUpdate().get(WAR_HANDLE);
        return o instanceof Number ? ((Number) o).intValue() : -1;
    }

    // ================================================================ lifecycle

    /** Fleet sharing is off or the session ended: nothing shown, nothing forced. */
    static void stop() {
        for (Shown sh : shown.values()) {
            if (sh.fleet != null && sh.fleet.getContainingLocation() != null) sh.fleet.getContainingLocation().removeEntity(sh.fleet);
            sh.fleet = null;
        }
        shown.clear();
        Nex.unforceWar();
        handles.clear();
        byHandle.clear();
        sentHash.clear();
        sentAny = false;
    }

    /** Before every save: no stand-in, no route forced by us. Both come back on the next frame. */
    static void releaseForSave() {
        for (Shown sh : shown.values()) {
            if (sh.fleet != null && sh.fleet.getContainingLocation() != null) sh.fleet.getContainingLocation().removeEntity(sh.fleet);
            sh.fleet = null;
            sh.builtHash = 0;
        }
        Nex.unforceWar();
    }

    /** A save is loading: drop references into the old world. */
    static void forget() {
        shown.clear();
        handles.clear();
        byHandle.clear();
        sentHash.clear();
        sentAny = false;
        nextHandle = HANDLE_BASE;
        lastFrameNanos = 0;
    }
}
