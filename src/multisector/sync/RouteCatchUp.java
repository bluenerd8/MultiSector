package multisector.sync;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.impl.campaign.fleets.RouteManager;
import multisector.net.Session;
import multisector.ui.MultiSectorConfig;
import org.apache.log4j.Logger;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * Routes move on by the days the date jumped (design: plan-route-occupation.md, "Route planning stops whenever a game
 * isn't on the map", option 1).
 *
 * <p>A route's schedule moves by the time its game advances ({@code RouteManager.advanceRoutes(days)} adds each
 * frame's days to the route's segment), not by the date. The shared clock jumps the date instead while a player is
 * in a battle, a menu or docked ({@link ClockAccess}), so every such jump left that game's routes behind, each game
 * by a different amount. Now the skipped days go to the routes too, in steps like frames, with nothing spawned or
 * despawned: the next real frame does that, as the game would.
 *
 * <p>Left as they are:
 * <ul>
 * <li>routes whose fleet is real here: the fleet's own AI moves those along its route, and it didn't move;</li>
 * <li>on a friend's game, Nexerelin's war operations: those are the host's, held back here a day at a time
 *     ({@code NexBridge}); counting the jump off their delay would release them;</li>
 * <li>when the jump is our own paused time (a battle, a menu, docked) and we're the only player in our star system:
 *     every route in that system or on its way into it. The system waits with us, as in single player, so a
 *     player taking on an attack one fleet at a time doesn't come back from each battle to find the rest
 *     arrived (or finished) meanwhile. The rest of the sector still catches up.</li>
 * </ul>
 */
final class RouteCatchUp {

    private static final Logger log = Global.getLogger(RouteCatchUp.class);
    /** Days per step: small enough that a route passes from one leg to the next as it would in play. */
    private static final float STEP_DAYS = 0.1f;
    /** At most this many steps in one jump (a long jump takes bigger steps). */
    private static final int MAX_STEPS = 600;
    private static final String NEX_WAR = "exerelin.campaign.intel.fleets.OffensiveFleetIntel";

    private static boolean tried;
    private static MethodHandle advanceRoutes;

    private RouteCatchUp() {
    }

    private static boolean ready() {
        if (tried) return advanceRoutes != null;
        tried = true;
        try {
            MethodHandles.Lookup l = MethodHandles.privateLookupIn(RouteManager.class, MethodHandles.lookup());
            advanceRoutes = l.findVirtual(RouteManager.class, "advanceRoutes", MethodType.methodType(void.class, float.class));
        } catch (Throwable t) {
            advanceRoutes = null;
            log.warn("[MultiSector] routes can't catch up on skipped days here (" + t + "): they fall behind after battles and menus");
        }
        return advanceRoutes != null;
    }

    /** The date jumped forward by this many days with no frames in between. */
    static void skipped(float days) {
        if (!(days > 0f) || !MultiSectorConfig.isRoutesCatchUp() || !ready()) return;
        try {
            RouteManager rm = RouteManager.getInstance();
            if (rm == null) return;
            boolean friend = Session.get() != null && Session.get().getState() == Session.State.CONNECTED;
            // What has to stay as it is, put back after.
            Map<RouteManager.RouteData, Object[]> kept = new IdentityHashMap<RouteManager.RouteData, Object[]>();
            int real = 0, held = 0, waited = 0;
            LocationAPI solo = EconomyCatchUp.lastJumpWasPaused() && DockedTime.justFought() ? heldSystem() : null;
            for (RouteManager.RouteData r : new ArrayList<RouteManager.RouteData>(rm.getRoutes())) {
                if (solo != null && r.getActiveFleet() == null && touches(r, solo)) {
                    RouteManager.RouteSegment cur = r.getCurrent();
                    kept.put(r, new Object[]{cur, cur == null ? null : cur.getElapsed(), r.getDelay()});
                    waited++;
                } else if (r.getActiveFleet() != null) {
                    RouteManager.RouteSegment cur = r.getCurrent();
                    kept.put(r, new Object[]{cur, cur == null ? null : cur.getElapsed(), null});
                    real++;
                } else if (friend && r.getDelay() > 0f && isNexWar(r)) {
                    kept.put(r, new Object[]{null, null, r.getDelay()});
                    held++;
                }
            }
            int steps = Math.min(MAX_STEPS, Math.max(1, (int) Math.ceil(days / STEP_DAYS)));
            float step = days / steps;
            int before = rm.getRoutes().size();
            for (int i = 0; i < steps; i++) advanceRoutes.invoke(rm, step);
            for (Map.Entry<RouteManager.RouteData, Object[]> e : kept.entrySet()) {
                RouteManager.RouteData r = e.getKey();
                Object[] v = e.getValue();
                if (v[2] != null && v[0] != null) { // waiting with us: where it was, and its delay
                    r.setCurrent((RouteManager.RouteSegment) v[0]);
                    ((RouteManager.RouteSegment) v[0]).setElapsed((Float) v[1]);
                    r.setDelay((Float) v[2]);
                } else if (v[2] != null) {
                    r.setDelay((Float) v[2]);
                } else {
                    r.setCurrent((RouteManager.RouteSegment) v[0]);
                    if (v[0] != null) ((RouteManager.RouteSegment) v[0]).setElapsed((Float) v[1]);
                }
            }
            int ended = before - rm.getRoutes().size();
            if (days >= 0.5f) {
                log.info(String.format(java.util.Locale.ROOT,
                        "[MultiSector] the date jumped %.1f days: %d routes moved on by it (%d ended); %d with a fleet out and %d held for the host left as they were",
                        days, before - real - held - waited, Math.max(0, ended), real, held)
                        + (solo == null ? "" : "; " + waited + " in or bound for " + solo.getName()
                        + " waited with us (everyone there was fighting)"));
            }
        } catch (Throwable t) {
            log.warn("[MultiSector] couldn't move the routes on by the skipped days", t);
            advanceRoutes = null; // once is enough
        }
    }

    /** Our star system, if no other player is in it (their fleets show here as puppets); else null. */
    /**
     * The star system we're in (we've just fought), if every other player there is fighting too: nobody there
     * played on, so its routes waited with us, as the whole world does in single player. Being alone there is
     * the same rule with nobody else to ask. Menus and docking don't hold it: only battles.
     */
    private static LocationAPI heldSystem() {
        CampaignFleetAPI me = Global.getSector().getPlayerFleet();
        LocationAPI here = me == null ? null : me.getContainingLocation();
        if (here == null || here.isHyperspace()) return null;
        long now = System.nanoTime();
        for (multisector.net.FleetState.Received r : Session.get().getRemoteFleets().values()) {
            if (now - r.arrivedNanos > 10_000_000_000L) continue; // gone quiet
            if (FleetSync.findLocation(r.state.location) != here) continue;
            if (r.state.activity != multisector.net.FleetState.BATTLE) return null; // someone here plays on
        }
        return here;
    }

    /** Is this route in that system now, or travelling into it, or waiting to leave from it? */
    private static boolean touches(RouteManager.RouteData r, LocationAPI sys) {
        RouteManager.RouteSegment cur = r.getCurrent();
        if (cur == null) return r.getMarket() != null && r.getMarket().getContainingLocation() == sys && r.getDelay() > 0f;
        return cur.getCurrentContainingLocation() == sys || cur.getContainingLocationTo() == sys;
    }

    private static boolean isNexWar(RouteManager.RouteData r) {
        for (Class<?> c = r.getSpawner() == null ? null : r.getSpawner().getClass(); c != null; c = c.getSuperclass()) {
            if (NEX_WAR.equals(c.getName())) return true;
        }
        return false;
    }
}
