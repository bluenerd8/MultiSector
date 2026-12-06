package multisector.sync;

import com.fs.starfarer.api.EveryFrameScript;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.impl.campaign.fleets.DisposableFleetManager;
import com.fs.starfarer.api.impl.campaign.fleets.RouteManager;
import com.fs.starfarer.api.impl.campaign.fleets.SourceBasedFleetManager;
import com.fs.starfarer.api.impl.campaign.ids.MemFlags;
import multisector.net.Session;
import org.apache.log4j.Logger;

import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Logging only, for the shared-routes work (design section 77, step 1): which managers make the world's fleets,
 * how many, how often, and where. Nothing is changed.
 *
 * <p>Every 5 minutes in a session (first a minute after load), the log gets:
 * <ul>
 * <li>every route by the class that spawns it: how many, how many made real, how many new since last time;</li>
 * <li>the routes passing through our current place, one by one (spawner, source, faction, real or not);</li>
 * <li>the fleets in our place that no route accounts for, by fleet type and who made them (scripts that spawn
 *     fleets directly: guarded places, "disposable" fleets around the player, missions, mods);</li>
 * <li>the guarded-place and disposable-fleet managers running, by class.</li>
 * </ul>
 * Lines start "[MultiSector] census:", to find them in the players' logs.
 */
final class RouteCensus {

    private static final Logger log = Global.getLogger(RouteCensus.class);
    private static final long FIRST_NANOS = 60_000_000_000L;
    private static final long EVERY_NANOS = 300_000_000_000L;
    private static final int MAX_HERE = 40;

    private static long next;
    /** The routes seen last time, to count new ones. */
    private static Set<Object> seen;

    private RouteCensus() {
    }

    static void forget() {
        next = 0;
        seen = null;
    }

    static void frame(Session s, long now) {
        if (next == 0) {
            next = now + FIRST_NANOS;
            return;
        }
        if (now - next < 0) return;
        next = now + EVERY_NANOS;
        try {
            take();
        } catch (RuntimeException e) {
            log.warn("[MultiSector] census: couldn't count the routes", e);
        }
    }

    private static void take() {
        CampaignFleetAPI me = Global.getSector().getPlayerFleet();
        LocationAPI here = me == null ? null : me.getContainingLocation();
        List<RouteManager.RouteData> routes = RouteManager.getInstance().getRoutes();
        Set<Object> now = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
        Map<String, int[]> bySpawner = new TreeMap<String, int[]>(); // {total, real, new, here}
        Set<CampaignFleetAPI> routed = Collections.newSetFromMap(new IdentityHashMap<CampaignFleetAPI, Boolean>());
        StringBuilder hereList = new StringBuilder();
        int hereCount = 0;
        for (RouteManager.RouteData r : routes) {
            now.add(r);
            String sp = r.getSpawner() == null ? "(none)" : r.getSpawner().getClass().getName();
            int[] c = bySpawner.get(sp);
            if (c == null) bySpawner.put(sp, c = new int[4]);
            c[0]++;
            CampaignFleetAPI f = r.getActiveFleet();
            if (f != null) {
                c[1]++;
                routed.add(f);
            }
            if (seen != null && !seen.contains(r)) c[2]++;
            LocationAPI loc = null;
            try {
                if (r.getCurrent() != null) loc = r.getCurrent().getCurrentContainingLocation();
            } catch (RuntimeException ignored) {
                // between places
            }
            if (f != null && f.getContainingLocation() != null) loc = f.getContainingLocation();
            if (here != null && loc == here) {
                c[3]++;
                if (hereCount++ < MAX_HERE) {
                    hereList.append("\n  ").append(shortName(sp)).append(" source=").append(r.getSource())
                            .append(" faction=").append(r.getFactionId())
                            .append(" seed=").append(r.getSeed())
                            .append(f == null ? " (plan)" : " real: " + f.getName() + " [" + f.getId() + "]");
                }
            }
        }
        StringBuilder sb = new StringBuilder("[MultiSector] census: ").append(routes.size()).append(" routes");
        if (seen == null) sb.append(" (first count: new ones counted from next time)");
        sb.append(", by spawner (total / real / new / here):");
        for (Map.Entry<String, int[]> e : bySpawner.entrySet()) {
            int[] c = e.getValue();
            sb.append("\n  ").append(e.getKey()).append(": ").append(c[0]).append(" / ").append(c[1])
                    .append(" / ").append(seen == null ? "-" : String.valueOf(c[2])).append(" / ").append(c[3]);
        }
        log.info(sb.toString());
        seen = now;
        if (here != null) {
            log.info("[MultiSector] census: " + hereCount + " routes in " + here.getName()
                    + (hereCount > MAX_HERE ? " (first " + MAX_HERE + ")" : "") + ":" + hereList);
            Map<String, Integer> loose = new TreeMap<String, Integer>();
            for (CampaignFleetAPI f : here.getFleets()) {
                if (f == me || f.isPlayerFleet() || routed.contains(f)) continue;
                if (f.getMemoryWithoutUpdate().contains(NpcSync.HIDDEN_FLAG)) continue; // ours, hidden while following
                String type = f.getMemoryWithoutUpdate().getString(MemFlags.MEMORY_KEY_FLEET_TYPE);
                String k = (type == null ? "(no type)" : type) + " " + f.getFaction().getId()
                        + (f.isStationMode() ? " station" : "");
                Integer n = loose.get(k);
                loose.put(k, n == null ? 1 : n + 1);
            }
            log.info("[MultiSector] census: fleets in " + here.getName() + " not from a route (type faction: count): " + loose);
        }
        Map<String, Integer> managers = new HashMap<String, Integer>();
        for (LocationAPI loc : Global.getSector().getAllLocations()) {
            for (EveryFrameScript sc : loc.getScripts()) count(managers, sc);
        }
        for (EveryFrameScript sc : Global.getSector().getScripts()) count(managers, sc);
        log.info("[MultiSector] census: fleet managers outside routes (class: count): " + new TreeMap<String, Integer>(managers));
    }

    private static void count(Map<String, Integer> into, EveryFrameScript sc) {
        String kind;
        if (sc instanceof SourceBasedFleetManager) kind = "guarded";
        else if (sc instanceof DisposableFleetManager) kind = "disposable";
        else return;
        String k = kind + " " + sc.getClass().getName();
        Integer n = into.get(k);
        into.put(k, n == null ? 1 : n + 1);
    }

    private static String shortName(String cls) {
        int dot = cls.lastIndexOf('.');
        return dot < 0 ? cls : cls.substring(dot + 1);
    }
}
