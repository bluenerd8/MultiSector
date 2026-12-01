package multisector.sync;

import com.fs.starfarer.api.EveryFrameScript;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.SettingsAPI;
import com.fs.starfarer.api.campaign.CampaignClockAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.util.Misc;
import multisector.net.ClockState;
import multisector.net.Session;
import multisector.net.SharedClock;
import multisector.ui.MultiSectorConfig;
import org.apache.log4j.Logger;
import org.lwjgl.input.Keyboard;

import java.util.Locale;

/**
 * Keeps every player on one campaign date, and shares pause and fast-forward.
 *
 * <ul>
 * <li><b>Host:</b> feeds its own clock into the {@link SharedClock} while on
 *     the map, and catches up to it after a menu or dialog (the shared clock
 *     kept running meanwhile).</li>
 * <li><b>Friends:</b> follow the clock the host sends. A date that drifts
 *     too far is set to the host's, so nobody runs ahead or falls behind,
 *     however long their game spent loading or in a market.</li>
 * <li><b>Pause:</b> pressing pause on the map pauses everyone, and anyone
 *     can resume. Pauses caused by your own menus and dialogs stay local.</li>
 * <li><b>Fast-forward:</b> the host's (unless friendsCanFastForward is
 *     on). Everyone is told. A friend who holds fast-forward too runs at the
 *     host's speed; one who doesn't follows the host's date in small steps
 *     every frame, the planets around them with it (a game's fast-forward
 *     can't be switched on for it).</li>
 * <li><b>Nobody on the map:</b> the world waits (Session, on the host's
 *     network thread, since campaigns don't run during battles).</li>
 * </ul>
 *
 * Transient: added on each load, never saved.
 */
public class ClockSync implements EveryFrameScript {

    private static final long HOUR = 3600L * 1000L;
    private static final long DAY = 24L * HOUR;
    /** Host: after a menu, catch up if the shared clock got this far ahead. */
    private static final long HOST_CATCH_UP = HOUR;
    /** Host, while a friend fast-forwards: the date steps forward in pieces this big (planets with it). */
    private static final long BOOST_CATCH_UP = 6 * HOUR;
    /** Most extra game time the host's fleets get in one frame of a friend's fast-forward. */
    private static final float MAX_BOOST_SECONDS = 1f;
    /** Friends: correct the date when it's this far from the host's (ping jitter stays well under it). */
    private static final long CLIENT_DRIFT = 3 * HOUR;
    /** While stopped nothing moves, so line up exactly. */
    private static final long STOPPED_SNAP = 60L * 1000L;
    private static final String SPEEDUP = "campaignSpeedupMult";

    private final Logger log = Global.getLogger(ClockSync.class);

    private Session.State lastState = Session.State.IDLE;
    private boolean wasMapView;
    private boolean lastLocalPaused;

    // friends
    private Boolean pendingPause;
    private long pendingUntil;
    private boolean synced;
    private int lastSeq = -1;
    private ClockState lastShown;
    private Float originalSpeedup;
    private float appliedSpeedup = -1f;
    private boolean speedupHintShown;
    private boolean sentFast;
    private long nextFastSend;
    private long hostOnlyHintAt;
    private LocationAPI followedIn;
    // host
    private int shownFastBy = -1;
    private long ownFastNoticeAt;
    private boolean wasHostFast;

    public ClockSync() {
        ClockAccess.forget(); // a new world loading: nothing owed from the last one
    }

    public boolean isDone() {
        return false;
    }

    public boolean runWhilePaused() {
        return true;
    }

    public void advance(float amount) {
        Session session = Session.get();
        session.gameAlive(); // this world is open (the host tells friends when it closes)
        Session.State state = session.getState();
        if (state != Session.State.IDLE) Docking.track(); // before any catch-up below moves the planets
        if (state == Session.State.HOSTING || state == Session.State.CONNECTED) dialogPauseKey(session);
        if (state != lastState) {
            lastState = state;
            resetFriendState();
            wasMapView = false;
        }
        long nanos = System.nanoTime();
        try {
            if (state == Session.State.HOSTING) {
                host(session, nanos, amount);
            } else if (state == Session.State.CONNECTED) {
                friend(session, nanos, amount);
            }
        } catch (RuntimeException e) {
            log.warn("[MultiSector] clock sync failed this frame", e);
        }
    }

    // ================================================================ host

    private void host(Session session, long nanos, float amount) {
        SharedClock clock = session.getSharedClock();
        SectorAPI sector = Global.getSector();
        CampaignClockAPI c = sector.getClock();
        long local = c.getTimestamp();
        boolean map = isMapView();
        if (map || inMenu()) {
            session.markOnMap(); // a menu counts: our fleet keeps flying there
            clock.setIdle(false, nanos); // we're back on the map: the world runs again now, not at the next report
        }
        if (!clock.isStarted()) {
            if (!map) return; // start from a moment on the map, where pause means "the player paused"
            clock.anchor(local, nanos);
            clock.setPaused(sector.isPaused(), session.getMyId(), nanos);
            lastLocalPaused = sector.isPaused();
            wasMapView = true;
        }
        clock.setSecondsPerDay(c.getSecondsPerDay(), nanos);
        for (String gone : clock.expireHolds(nanos)) {
            session.notice("Stopped waiting for " + gone + " to join (it took too long).");
        }

        if (map) {
            boolean localPaused = sector.isPaused();
            if (wasMapView && localPaused != lastLocalPaused) {
                boolean waited = clock.isHeld();
                if (clock.setPaused(localPaused, session.getMyId(), nanos) && !localPaused && waited) {
                    session.notice("Stopped waiting for joining players.");
                }
            }
            boolean running = clock.isRunning();
            if (localPaused == running) sector.setPaused(!running);
            CampaignUIAPI ui = sector.getCampaignUI();
            boolean hostFast = ui.isFastForward();
            if (hostFast && !wasHostFast && running && session.getPlayers().size() > 1
                    && nanos - ownFastNoticeAt > 60_000_000_000L) {
                ownFastNoticeAt = nanos;
                session.notice("You're fast-forwarding: the world speeds up for everyone.");
            }
            wasHostFast = hostFast;
            float[] asked = MultiSectorConfig.isFriendsCanFastForward() ? session.fastRequest(nanos) : null;
            // A friend fast-forwarding while we aren't: the world speeds up anyway, and this game keeps up below.
            boolean boosted = running && !hostFast && asked != null;
            float mult = hostFast ? Global.getSettings().getFloat(SPEEDUP) : asked != null ? asked[1] : 1f;
            int by = hostFast ? session.getMyId() : asked != null ? (int) asked[0] : -1;
            clock.setFast(running && (hostFast || asked != null), mult, by, nanos);
            if (boosted && shownFastBy != by) {
                session.notice(session.playerName(by) + " is fast-forwarding, so the world speeds up for everyone.");
            }
            shownFastBy = boosted ? by : -1;

            if (!boosted) ClockAccess.settle(false); // what following the clock in a menu owes the rest of the sector
            long shared = clock.now(nanos);
            long behind = shared - local;
            if (boosted) {
                // Our fast-forward key can't be pressed for us, so our fleets get the extra time directly,
                // and the date (with the planets) steps forward to the shared clock in small pieces.
                NpcSync.boostLocalFleets(Math.min(amount * (mult - 1f), MAX_BOOST_SECONDS));
                if (behind > BOOST_CATCH_UP) ClockAccess.set(shared, true);
            } else if (running ? behind > HOST_CATCH_UP : Math.abs(behind) > STOPPED_SNAP) {
                // The world clock kept going while this game sat in a menu.
                ClockAccess.set(shared);
                if (behind > DAY) log.info("[MultiSector] caught up " + days(behind) + " days to the shared clock");
            } else if (running) {
                clock.anchor(local, nanos); // on the map, the host's game is the truth
            }
            lastLocalPaused = sector.isPaused();
        } else {
            // Our fast-forward goes on in a menu or dialog only while we still hold the key (or the game's own
            // toggle has it on). Before, it stayed on for everyone until we were back on the map.
            if (clock.isFast() && clock.getFastBy() == session.getMyId()) {
                CampaignUIAPI ui = sector.getCampaignUI();
                if (!((ui != null && ui.isFastForward()) || fastKeyHeld())) {
                    clock.setFast(false, 1f, -1, nanos);
                    wasHostFast = false;
                }
            }
            // In a menu, or docked, our game stands still but the world doesn't: our date (and the planets here)
            // follow it, a small step each frame.
            if ((inMenu() || docked()) && clock.isRunning()) {
                long shared = clock.now(nanos);
                long behind = shared - local;
                if (behind > 0 && behind < DAY) ClockAccess.follow(shared);
            }
        }
        wasMapView = map;
    }

    private static int fastKey = -1;

    /** The fast-forward key (the game's binding for it; Shift if it names something we can't read) is held. */
    private static boolean fastKeyHeld() {
        if (fastKey < 0) {
            int k = 0;
            try {
                k = JointCombat.Mirror.keyOf(Global.getSettings().getControlStringForEnumName("FAST_FORWARD"));
            } catch (RuntimeException ignored) {
                // not a control this game has
            }
            fastKey = k > 0 ? k : Keyboard.KEY_LSHIFT;
        }
        return Keyboard.isKeyDown(fastKey) || (fastKey == Keyboard.KEY_LSHIFT && Keyboard.isKeyDown(Keyboard.KEY_RSHIFT));
    }

    /**
     * Docked: in a dialog with a planet or station (not another fleet). Our game stands still there, but the
     * world doesn't: the date follows it in small steps, the planets here keep orbiting, and the fleet rides
     * along with what it's docked at (Docking). Before, everything here froze until the dialog closed, then
     * jumped.
     */
    static boolean docked() {
        return !isMapView() && !inMenu() && Docking.current() != null;
    }

    /**
     * A menu rather than the map, where our game stands still but the world (and our fleet) goes on: a core
     * screen (map, cargo, refit, character, intel...), the Esc menu, or one of this mod's windows (F8, players,
     * chat: dialogs on our own fleet, a core screen opened from them too). Not a dialog with a planet, station
     * or another fleet: docked, the fleet rides with the planet instead (docked()); in an encounter it stays put.
     */
    static boolean inMenu() {
        CampaignUIAPI ui = Global.getSector().getCampaignUI();
        CampaignFleetAPI me = Global.getSector().getPlayerFleet();
        if (ui == null || me == null || me.getBattle() != null) return false;
        com.fs.starfarer.api.campaign.InteractionDialogAPI d = ui.getCurrentInteractionDialog();
        if (d != null) return d.getInteractionTarget() == me;
        return ui.getCurrentCoreTab() != null || ui.isShowingMenu();
    }

    // ================================================================ friends

    private void friend(Session session, long nanos, float amount) {
        ClockState.Received r = session.getRemoteClock();
        if (r == null) return; // nothing from the host yet
        ClockState st = r.state;
        if (st.seq != lastSeq) {
            lastSeq = st.seq;
            announce(session, st);
        }

        boolean map = isMapView();
        boolean menu = !map && inMenu();
        boolean docked = !map && !menu && docked();
        if (!map && !menu && !docked) {
            wasMapView = false; // a dialog with another fleet: the date catches up once it closes
            return;
        }
        SectorAPI sector = Global.getSector();
        boolean following = false;
        if (map) {
            boolean localPaused = sector.isPaused();
            if (wasMapView && localPaused != lastLocalPaused) {
                // The player pressed pause: ask the host to do it for everyone.
                session.requestPause(localPaused);
                pendingPause = localPaused;
                pendingUntil = nanos + 3_000_000_000L;
            }
            if (pendingPause != null && (st.isStopped() == pendingPause || nanos - pendingUntil > 0)) pendingPause = null;
            boolean wantPaused = pendingPause != null ? pendingPause : st.isStopped();
            if (localPaused != wantPaused) sector.setPaused(wantPaused);

            capSpeedup(st.isFast() ? st.fastMult : 1f);
            askToFastForward(session, sector, nanos);
            CampaignUIAPI fui = sector.getCampaignUI();
            boolean holdingFast = fui != null && fui.isFastForward();
            if (holdingFast && !st.isFast() && !MultiSectorConfig.isFriendsCanFastForward()
                    && nanos - hostOnlyHintAt > 60_000_000_000L) {
                hostOnlyHintAt = nanos;
                session.notice("Only the host can fast-forward. When they do, hold fast-forward too to move at their speed.");
            }
            // Someone else is fast-forwarding and we aren't: our game's own fast-forward can't be switched on for us,
            // so the date follows the host's in a small step every frame, with the planets here (see ClockAccess).
            following = st.isFast() && st.fastBy != session.getMyId() && !sector.isPaused() && !holdingFast;
        }

        int ping = session.getPingMs();
        long target = st.extrapolate(r.arrivedNanos, nanos, ping > 0 ? ping / 2f : 0f);
        long local = sector.getClock().getTimestamp();
        long diff = target - local;
        if (!synced) {
            synced = true;
            if (Math.abs(diff) > DAY) {
                session.notice((diff > 0 ? "Moved the date forward " : "Moved the date back ") + days(Math.abs(diff))
                        + " days to match the host's world.");
            }
            log.info("[MultiSector] first clock sync: " + days(diff) + " days off the host");
        }
        CampaignFleetAPI me = sector.getPlayerFleet();
        LocationAPI here = me == null ? null : me.getContainingLocation();
        if (here != followedIn) {
            followedIn = here;
            ClockAccess.payUp(here); // somewhere new: its planets are where they'd be by now
        }
        // In a menu our game stands still, but the world goes on (fast-forward too): the date follows it the same way.
        boolean smooth = following || ((menu || docked) && !st.isStopped());
        if (smooth && diff > 0 && diff < DAY) {
            ClockAccess.follow(target);
        } else if (Math.abs(diff) > (st.isStopped() ? STOPPED_SNAP : CLIENT_DRIFT)) {
            ClockAccess.set(target, smooth);
        }
        if (map && !following) ClockAccess.settle(false); // back to normal on the map: the rest of the sector catches up once
        if (map) {
            lastLocalPaused = sector.isPaused();
            wasMapView = true;
        } else {
            wasMapView = false; // a pause in a menu is the menu's, not the player's
        }
    }

    /**
     * We're holding fast-forward: ask the host to speed the world up for
     * everyone (our own speed-up stays off until it does, so we never run
     * ahead). Repeated every second while held, so a lost or stale request
     * just ends.
     */
    private void askToFastForward(Session session, SectorAPI sector, long nanos) {
        if (!MultiSectorConfig.isFriendsCanFastForward()) return;
        CampaignUIAPI ui = sector.getCampaignUI();
        boolean want = ui != null && ui.isFastForward() && !sector.isPaused();
        float mult = originalSpeedup != null ? originalSpeedup : Global.getSettings().getFloat(SPEEDUP);
        if (want == sentFast && (!want || nanos - nextFastSend < 0)) return;
        sentFast = want;
        nextFastSend = nanos + 1_000_000_000L;
        session.requestFast(want, mult);
    }

    /** "Alice paused the game", "waiting for Bob", and so on, when the shared state changes. */
    private void announce(Session session, ClockState st) {
        ClockState prev = lastShown;
        lastShown = st;
        if (prev == null) {
            if (st.isHeld()) session.notice(waitingText(st));
            return;
        }
        boolean byMe = st.changedBy == session.getMyId();
        if (!prev.isPaused() && st.isPaused() && !byMe) {
            session.notice(session.playerName(st.changedBy) + " paused the game.");
        } else if (prev.isPaused() && !st.isPaused() && !byMe) {
            session.notice(session.playerName(st.changedBy) + " resumed the game.");
        }
        if (!prev.isHeld() && st.isHeld()) session.notice(waitingText(st));
        if (prev.isHeld() && !st.isHeld() && !st.isPaused()) session.notice("Done waiting; the game carries on.");
        if ((!prev.isFast() || prev.fastBy != st.fastBy) && st.isFast() && st.fastBy != session.getMyId()) {
            session.notice(session.playerName(st.fastBy < 0 ? 0 : st.fastBy) + " is fast-forwarding (x"
                    + JointCombat.speedText(st.fastMult) + "), so the world speeds up for everyone."
                    + " Hold fast-forward too to move at their speed.");
        }
    }

    private static String waitingText(ClockState st) {
        return "Paused while " + st.heldFor + " joins. Unpause to stop waiting.";
    }

    /**
     * Fast-forward multiplies how many times the game advances per frame by
     * campaignSpeedupMult. Setting it to 1 makes a friend's fast-forward do
     * nothing while the host isn't fast-forwarding, so they can't run ahead.
     * Kept every frame: a campaign speed-up mod (SpeedUp and the like) writes
     * the same setting when its key is pressed.
     */
    private void capSpeedup(float mult) {
        SettingsAPI settings = Global.getSettings();
        float m = mult <= 1f ? 1f : mult;
        if (mult == appliedSpeedup && settings.getFloat(SPEEDUP) == m) return;
        if (originalSpeedup == null) originalSpeedup = settings.getFloat(SPEEDUP);
        settings.setFloat(SPEEDUP, m);
        appliedSpeedup = mult;
        if (m <= 1f && !speedupHintShown && originalSpeedup > 1f) {
            speedupHintShown = true;
            log.info("[MultiSector] fast-forward follows the host now (" + SPEEDUP + " " + originalSpeedup + " -> 1)");
        }
    }

    private void resetFriendState() {
        ClockAccess.settle(false); // nothing owed into another session, or none at all
        pendingPause = null;
        sentFast = false;
        followedIn = null;
        shownFastBy = -1;
        synced = false;
        lastSeq = -1;
        lastShown = null;
        if (originalSpeedup != null) {
            Global.getSettings().setFloat(SPEEDUP, originalSpeedup);
            originalSpeedup = null;
        }
        appliedSpeedup = -1f;
    }

    // ================================================================ pause from inside a dialog

    private boolean keyWasDown;

    /**
     * Ctrl+Space inside a dialog, market or menu pauses or resumes the shared
     * world for everyone. (On the map, the game's own pause key already does.)
     * The game routes input to the open dialog, so the keyboard is read
     * directly. Plain Space would fire while typing a ship name, so it
     * needs Ctrl.
     */
    private void dialogPauseKey(Session session) {
        boolean ctrl = Keyboard.isKeyDown(Keyboard.KEY_LCONTROL) || Keyboard.isKeyDown(Keyboard.KEY_RCONTROL);
        boolean down = ctrl && Keyboard.isKeyDown(Keyboard.KEY_SPACE);
        boolean pressed = down && !keyWasDown;
        keyWasDown = down;
        if (!pressed || isMapView()) return;

        boolean pause;
        if (session.getState() == Session.State.HOSTING) {
            SharedClock clock = session.getSharedClock();
            pause = clock.isRunning();
            clock.setPaused(pause, session.getMyId(), System.nanoTime());
        } else {
            ClockState.Received r = session.getRemoteClock();
            pause = r == null || !r.state.isStopped();
            session.requestPause(pause);
        }
        String text = pause ? "Paused the game for everyone (Ctrl+Space resumes)."
                : "Resumed the game for everyone.";
        CampaignUIAPI ui = Global.getSector().getCampaignUI();
        if (ui != null && ui.getCurrentInteractionDialog() != null) {
            ui.getCurrentInteractionDialog().getTextPanel().addPara("MultiSector: " + text, Misc.getGrayColor());
        } else {
            session.notice(text);
        }
    }

    // ================================================================ shared

    /** "Febl is fast-forwarding (x3)", or "You're fast-forwarding (x3)", for the players panel; else null. */
    public static String fastText() {
        Session s = Session.get();
        int by;
        float mult;
        if (s.getState() == Session.State.HOSTING) {
            SharedClock c = s.getSharedClock();
            if (!c.isFast()) return null;
            by = c.getFastBy();
            mult = c.getFastMult();
        } else {
            ClockState.Received r = s.getRemoteClock();
            if (r == null || !r.state.isFast()) return null;
            by = r.state.fastBy;
            mult = r.state.fastMult;
        }
        if (by < 0) return null;
        if (by == s.getMyId()) return "You're fast-forwarding (x" + JointCombat.speedText(mult) + "): everyone speeds up";
        return s.playerName(by) + " is fast-forwarding (x" + JointCombat.speedText(mult) + ")";
    }

    /** On the campaign map itself: no dialog, menu or core screen (cargo, refit, intel...) open. */
    public static boolean isMapView() {
        CampaignUIAPI ui = Global.getSector().getCampaignUI();
        return ui != null && !ui.isShowingDialog() && !ui.isShowingMenu() && ui.getCurrentCoreTab() == null;
    }

    private static String days(long gameMillis) {
        return String.format(Locale.ROOT, "%.1f", gameMillis / (double) DAY);
    }
}
