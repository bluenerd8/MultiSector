package multisector.sync;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.impl.campaign.fleets.RouteManager;
import com.fs.starfarer.api.impl.campaign.ids.MemFlags;
import org.apache.log4j.Logger;

/**
 * A fleet made from a route gets an id made from that route's source and seed (design section 77, step 0.2.4a).
 *
 * <p>The game gives each new fleet a random id. So the same route (one every game has, from the save) made two
 * different fleets on two games, and the fleet sync saw them as two: the driver's shown as a stand-in, the
 * follower's own hidden. With the same id, a follower steers its own copy, as with fleets from the save. A fleet
 * made again from its route after being dropped (far from the player for a month) gets its old id back too.
 *
 * <p>Run before the fleet sync publishes (each of its frames), so a new fleet is only ever published under its
 * route id. Fleets in a battle, held for another player, or made important by a mission keep the id they have.
 */
final class RouteIds {

    private static final Logger log = Global.getLogger(RouteIds.class);
    static final String PREFIX = "msr_";
    private static final String DONE_FLAG = "$multisector_routeId";
    private static final long EVERY_NANOS = 250_000_000L;

    private static long next;
    private static int stamped;

    private RouteIds() {
    }

    static void frame(long now) {
        if (now - next < 0) return;
        next = now + EVERY_NANOS;
        try {
            for (RouteManager.RouteData r : RouteManager.getInstance().getRoutes()) {
                CampaignFleetAPI f = r.getActiveFleet();
                if (f == null || f.getMemoryWithoutUpdate().getBoolean(DONE_FLAG)) continue;
                stamp(r, f);
            }
        } catch (RuntimeException e) {
            log.warn("[MultiSector] couldn't give route fleets their route ids", e);
            next = now + 60_000_000_000L; // not every frame, if something's wrong
        }
    }

    private static void stamp(RouteManager.RouteData r, CampaignFleetAPI f) {
        if (r.getSeed() == null || r.getSource() == null) return;
        if (f.getBattle() != null || FleetLocks.isHeld(f)) return;
        if (f.getMemoryWithoutUpdate().getBoolean(MemFlags.ENTITY_MISSION_IMPORTANT)) return;
        String id = idOf(r.getSource(), r.getSeed());
        f.getMemoryWithoutUpdate().set(DONE_FLAG, true);
        if (id.equals(f.getId())) return;
        LocationAPI loc = f.getContainingLocation();
        if (loc != null) {
            for (CampaignFleetAPI o : loc.getFleets()) {
                if (o != f && id.equals(o.getId())) {
                    log.warn("[MultiSector] two fleets for route " + r.getSource() + " (" + r.getSeed() + "): "
                            + f.getName() + " keeps its own id");
                    return;
                }
            }
        }
        f.setId(id);
        if (stamped++ < 20) log.info("[MultiSector] " + f.getName() + " goes by its route's id " + id + " (" + r.getSource() + ")");
        else if (stamped % 200 == 0) log.info("[MultiSector] " + stamped + " route fleets given their route's id");
    }

    /** The same on every game for the same route. */
    static String idOf(String source, long seed) {
        long h = 1125899906842597L;
        String s = source + "|" + seed;
        for (int i = 0; i < s.length(); i++) h = 31 * h + s.charAt(i);
        return PREFIX + Long.toHexString(h ^ (seed * 0x9E3779B97F4A7C15L));
    }
}
