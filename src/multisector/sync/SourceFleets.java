package multisector.sync;

import com.fs.starfarer.api.EveryFrameScript;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignEventListener.FleetDespawnReason;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.impl.campaign.fleets.SourceBasedFleetManager;
import com.fs.starfarer.api.util.Misc;
import multisector.net.Session;
import org.apache.log4j.Logger;
import org.json.JSONObject;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Fleets that guard a place (a Remnant station's, and any mod's built on the game's
 * {@link SourceBasedFleetManager}): how many were destroyed, the same on every game.
 *
 * <p>Such a manager keeps up to a number of fleets around its station, fewer for each one destroyed lately
 * ({@code destroyed}, which wears off over {@code respawnDelay} days a fleet). Each game had its own count, and its
 * own fleets. A player following a friend there hides their own game's fleets; when the friend left, the follower
 * became the system's driver and got all of theirs back, at full count, though the friend had just cleared the
 * place: "dormant" stations turning into armadas around the last player (reported 6 Dec).
 *
 * <ul>
 * <li>Every few seconds each game checks its managers' counts. One higher than everyone knew (fleets destroyed
 *     here) goes to everyone ({@code {"e":"world","w":"srcfleets"}}, through the host), and each game raises its
 *     own count to it, worn off for the days since. The wearing off runs on every game with the shared date.</li>
 * <li>Before a follower gets its own hidden fleets back ({@link NpcSync}), the ones over what the place may have
 *     now are removed, unseen ({@link #trimHidden}).</li>
 * </ul>
 */
public final class SourceFleets {

    private static final Logger log = Global.getLogger(SourceFleets.class);
    private static final String W = "srcfleets";
    private static final long SCAN_NANOS = 3_000_000_000L;
    private static final float DAY_MILLIS = 86_400_000f;

    private static long nextScan;
    /** Per source entity id: {count, at (game time, ms)} as everyone last heard it. */
    private static final Map<String, double[]> heard = new HashMap<String, double[]>();
    /** Our own count per place when we last looked: only a rise from that is new losses of ours. */
    private static final Map<String, Float> lastLocal = new HashMap<String, Float>();

    private static boolean noAccess;
    private static MethodHandle getDestroyed, setDestroyed, getFleets, getMin, getMax, getRespawn, getThreshold;

    private SourceFleets() {
    }

    static boolean handles(String w) {
        return W.equals(w);
    }

    public static void forget() {
        RouteCensus.forget();
        heard.clear();
        lastLocal.clear();
        nextScan = 0;
    }

    // ---------------------------------------------------------------- the counts

    static void frame(Session s, long now) {
        if (now - nextScan < 0 || !ready()) return;
        nextScan = now + SCAN_NANOS;
        long at = Global.getSector().getClock().getTimestamp();
        for (SourceBasedFleetManager m : managers()) {
            String id = sourceId(m);
            if (id == null) continue;
            try {
                float local = (Float) getDestroyed.invoke(m);
                float known = expected(id, m, at);
                Float prev = lastLocal.get(id);
                lastLocal.put(id, local);
                if (local > known + 0.5f && prev != null && local <= prev + 0.01f) {
                    // Nothing new lost here: our count just didn't wear off (the game only does that near the
                    // place). Telling everyone again would put their counts back up each time; wear ours off instead.
                    setDestroyed.invoke(m, known);
                    lastLocal.put(id, known);
                } else if (local > known + 0.5f) {
                    heard.put(id, new double[]{local, at});
                    s.sendWorldEvent(new JSONObject().put("e", "world").put("w", W).put("id", id)
                            .put("n", local).put("at", at).toString());
                    log.info(String.format(Locale.ROOT, "[MultiSector] fleets lost at %s: %.1f (was %.1f), told everyone",
                            m.getSource().getName(), local, known));
                } else if (local < known - 0.01f) {
                    setDestroyed.invoke(m, known); // someone else's losses here, worn off as ours would be
                    lastLocal.put(id, known);
                }
            } catch (Throwable t) {
                broken(t);
                return;
            }
        }
    }

    static void apply(JSONObject j) {
        String id = j.optString("id", "");
        if (id.isEmpty()) return;
        double n = j.optDouble("n", 0);
        long at = j.optLong("at", Global.getSector().getClock().getTimestamp());
        double[] old = heard.get(id);
        heard.put(id, new double[]{n, at});
        if (!ready()) return;
        for (SourceBasedFleetManager m : managers()) {
            if (!id.equals(sourceId(m))) continue;
            try {
                float want = expected(id, m, Global.getSector().getClock().getTimestamp());
                float local = (Float) getDestroyed.invoke(m);
                if (local < want - 0.01f) {
                    setDestroyed.invoke(m, want);
                    lastLocal.put(id, want);
                    log.info(String.format(Locale.ROOT, "[MultiSector] fleets lost at %s on another game: %.1f here now (was %.1f)",
                            m.getSource().getName(), want, local));
                }
            } catch (Throwable t) {
                broken(t);
            }
        }
        if (old == null && heard.size() % 50 == 0) log.info("[MultiSector] " + heard.size() + " guarded places counted");
    }

    /** What everyone last heard for this place, worn off to now. */
    private static float expected(String id, SourceBasedFleetManager m, long now) throws Throwable {
        double[] h = heard.get(id);
        if (h == null) return 0f;
        float delay = (Float) getRespawn.invoke(m);
        float days = Math.max(0f, (now - (long) h[1]) / DAY_MILLIS);
        return (float) Math.max(0.0, h[0] - (delay > 0f ? days / delay : 0f));
    }

    // ---------------------------------------------------------------- before a follower takes over

    /**
     * Our own hidden fleets are about to come back (we're the driver now, or left the shared place). Those from a
     * guarded place over what it may have now, with every game's losses, are removed instead; nobody has seen
     * them. Returns the fleets removed, which the caller must not bring back.
     */
    static Set<CampaignFleetAPI> trimHidden(Set<CampaignFleetAPI> hidden) {
        Set<CampaignFleetAPI> gone = new HashSet<CampaignFleetAPI>();
        if (hidden.isEmpty() || !ready()) return gone;
        CampaignFleetAPI me = Global.getSector().getPlayerFleet();
        if (me == null) return gone;
        for (SourceBasedFleetManager m : managers()) {
            try {
                @SuppressWarnings("unchecked")
                List<CampaignFleetAPI> fleets = new ArrayList<CampaignFleetAPI>((List<CampaignFleetAPI>) getFleets.invoke(m));
                List<CampaignFleetAPI> ours = new ArrayList<CampaignFleetAPI>();
                int shown = 0;
                for (CampaignFleetAPI f : fleets) {
                    if (f == null || !f.isAlive()) continue;
                    if (hidden.contains(f)) ours.add(f);
                    else shown++;
                }
                if (ours.isEmpty()) continue;
                int keep = Math.max(0, cap(m, me) - shown);
                if (ours.size() <= keep) continue;
                int removed = 0;
                for (int i = keep; i < ours.size(); i++) {
                    CampaignFleetAPI f = ours.get(i);
                    LocationAPI loc = f.getContainingLocation();
                    f.despawn(FleetDespawnReason.OTHER, null); // not a loss: the count isn't raised
                    if (loc != null) loc.removeEntity(f);
                    gone.add(f);
                    removed++;
                }
                log.info("[MultiSector] " + m.getSource().getName() + ": " + removed + " of our hidden fleets removed"
                        + " before showing ours (it may have " + keep + " more now, with every game's losses)");
            } catch (Throwable t) {
                broken(t);
                break;
            }
        }
        return gone;
    }

    /** As the manager works it out: more fleets the closer the player, fewer for each lost lately. */
    private static int cap(SourceBasedFleetManager m, CampaignFleetAPI me) throws Throwable {
        SectorEntityToken src = m.getSource();
        if (src == null || !src.isAlive()) return 0;
        float threshold = (Float) getThreshold.invoke(m);
        int min = (Integer) getMin.invoke(m);
        int max = (Integer) getMax.invoke(m);
        float destroyed = (Float) getDestroyed.invoke(m);
        float dist = Misc.getDistanceLY(me.getLocationInHyperspace(), src.getLocationInHyperspace());
        float f = 0f;
        if (dist < threshold && threshold > 0f) f = Math.min(1f, (threshold - dist) / (threshold * 0.1f));
        return Math.max(0, min + Math.round((max - min) * f) - (int) Math.ceil(destroyed));
    }

    // ---------------------------------------------------------------- finding them

    private static List<SourceBasedFleetManager> managers() {
        List<SourceBasedFleetManager> out = new ArrayList<SourceBasedFleetManager>();
        for (LocationAPI loc : Global.getSector().getAllLocations()) {
            for (EveryFrameScript sc : loc.getScripts()) {
                if (sc instanceof SourceBasedFleetManager && !sc.isDone()) out.add((SourceBasedFleetManager) sc);
            }
        }
        for (EveryFrameScript sc : Global.getSector().getScripts()) {
            if (sc instanceof SourceBasedFleetManager && !sc.isDone()) out.add((SourceBasedFleetManager) sc);
        }
        return out;
    }

    private static String sourceId(SourceBasedFleetManager m) {
        SectorEntityToken src = m.getSource();
        return src == null ? null : src.getId();
    }

    private static boolean ready() {
        if (noAccess) return false;
        if (getDestroyed != null) return true;
        try {
            MethodHandles.Lookup l = MethodHandles.privateLookupIn(SourceBasedFleetManager.class, MethodHandles.lookup());
            Class<SourceBasedFleetManager> c = SourceBasedFleetManager.class;
            getDestroyed = l.findGetter(c, "destroyed", float.class);
            setDestroyed = l.findSetter(c, "destroyed", float.class);
            getFleets = l.findGetter(c, "fleets", List.class);
            getMin = l.findGetter(c, "minFleets", int.class);
            getMax = l.findGetter(c, "maxFleets", int.class);
            getRespawn = l.findGetter(c, "respawnDelay", float.class);
            getThreshold = l.findGetter(c, "thresholdLY", float.class);
            return true;
        } catch (Throwable t) {
            broken(t);
            return false;
        }
    }

    private static void broken(Throwable t) {
        if (noAccess) return;
        noAccess = true;
        getDestroyed = null;
        log.warn("[MultiSector] can't read guarded places' fleet counts; each game keeps its own", t);
    }
}
