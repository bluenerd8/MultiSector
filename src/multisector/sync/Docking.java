package multisector.sync;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;

/**
 * Keeps a player's fleet with the planet or station they're docked at.
 *
 * While you're in a planet's dialog your game is paused, but the shared
 * clock isn't, so on everyone else's game the planet keeps orbiting. Two
 * fixes:
 * <ul>
 * <li>Your position packets say what you're docked at and where you are
 *     relative to it, so other games draw your fleet riding along with it.</li>
 * <li>When you close the dialog, your date catches up and the planet's orbit
 *     is turned forward ({@link ClockAccess}). Your fleet is then put back at
 *     the same spot relative to the planet, instead of left in empty space.</li>
 * </ul>
 * Only for things that move with time (planets, stations, anything in
 * orbit). A dialog with a moving fleet doesn't count.
 */
final class Docking {

    /** After the dialog closes, the catch-up happens on the next map frame; this is plenty. */
    private static final long KEEP_NANOS = 5_000_000_000L;

    private static SectorEntityToken last;
    private static float dx, dy;
    private static long seenNanos;
    /** Where we last put the fleet beside it: the fleet's course still pointing there means no new order yet. */
    private static org.lwjgl.util.vector.Vector2f placed;

    private Docking() {
    }

    /** What the local player is docked at right now, or null. */
    static SectorEntityToken current() {
        CampaignUIAPI ui = Global.getSector().getCampaignUI();
        InteractionDialogAPI dialog = ui == null ? null : ui.getCurrentInteractionDialog();
        SectorEntityToken t = dialog == null ? null : dialog.getInteractionTarget();
        CampaignFleetAPI me = Global.getSector().getPlayerFleet();
        if (t == null || me == null || t == me) return null;
        if (t instanceof CampaignFleetAPI && !((CampaignFleetAPI) t).isStationMode()) return null;
        if (t.getContainingLocation() != me.getContainingLocation()) return null;
        return t;
    }

    /** Every frame: remember where we are relative to what we're docked at. */
    static void track() {
        SectorEntityToken t = current();
        if (t == null) return;
        CampaignFleetAPI me = Global.getSector().getPlayerFleet();
        last = t;
        dx = me.getLocation().x - t.getLocation().x;
        dy = me.getLocation().y - t.getLocation().y;
        seenNanos = System.nanoTime();
        placed = null;
    }

    /**
     * After orbits were turned forward: put the fleet back beside what it was docked at, and stopped there.
     * Its course was still the spot it flew to when it docked (where the planet was then): left as it was,
     * the fleet flew off to that empty spot as soon as the dialog closed. Once the player sets a course of
     * their own, it's let go (no pulling it back for the rest of the few seconds).
     */
    static void reattach() {
        SectorEntityToken t = last;
        if (t == null || System.nanoTime() - seenNanos > KEEP_NANOS) return;
        CampaignFleetAPI me = Global.getSector().getPlayerFleet();
        if (me == null || t.getContainingLocation() != me.getContainingLocation()) return;
        if (current() == null && placed != null) {
            org.lwjgl.util.vector.Vector2f dest = me.getMoveDestination();
            if (dest != null && Math.abs(dest.x - placed.x) + Math.abs(dest.y - placed.y) > 1f) {
                last = null; // a course of the player's own: theirs from here
                return;
            }
        }
        float x = t.getLocation().x + dx, y = t.getLocation().y + dy;
        me.setLocation(x, y);
        if (current() == null) {
            // Out of the dialog: stopped beside it, not flying to where it was.
            me.setMoveDestination(x, y);
            me.getVelocity().set(0f, 0f);
            placed = new org.lwjgl.util.vector.Vector2f(x, y);
        }
    }

    /** A save is loading: the remembered entity belonged to the old world. */
    static void forget() {
        last = null;
        placed = null;
    }
}
