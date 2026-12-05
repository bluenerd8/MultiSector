package multisector.sync;

import com.fs.starfarer.api.EveryFrameScript;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.InteractionDialogPlugin;
import com.fs.starfarer.api.campaign.listeners.CampaignInputListener;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.EngagementResultAPI;
import com.fs.starfarer.api.input.InputEventAPI;
import com.fs.starfarer.api.util.Misc;
import multisector.character.CharacterExporter;
import multisector.net.Session;
import multisector.ui.MultiSectorConfig;
import org.apache.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.Map;

/**
 * One shared world, kept in step across games:
 *
 * <ul>
 * <li><b>Waiting for the host</b> (friends, {@code waitForHost}): a world we
 *     joined, or tried to, stays paused while we're not connected, and keeps
 *     trying to join every few seconds. So loading before the host, or the
 *     host's game restarting, never lets this copy run off on its own. F8
 *     and Leave stops waiting.</li>
 * <li><b>The host ends the session</b> (friends, {@code endWhenHostLeaves}):
 *     they stopped hosting, or their world closed. Our character is saved
 *     (exported, for the launcher next time) and the world saved, then we go
 *     back to the main menu.</li>
 * <li><b>Saving together</b> (friends, {@code saveWithHost}): whenever the
 *     host saves, we save too, and export our character.</li>
 * <li><b>Everyone's back</b> (host, {@code waitForAllPlayers}): the players
 *     at the host's last save are remembered in it, and after loading the
 *     world waits for them to join.</li>
 * </ul>
 *
 * Saves and the exit run from campaign input handling, outside the game's
 * own update, like {@link HostSaver}. Transient: added on each load.
 */
public final class SessionGuard implements EveryFrameScript, CampaignInputListener {

    private static final Logger log = Global.getLogger(SessionGuard.class);
    /** Saved in the host's save: who was playing, so a load can wait for them. */
    public static final String PLAYERS_KEY = "$multisector_lastPlayers";
    private static final long RETRY_NANOS = 6_000_000_000L;
    private static final long REMIND_NANOS = 20_000_000_000L;
    /** Longest the host's world waits for last session's players. */
    private static final long WAIT_ALL_NANOS = 10L * 60L * 1_000_000_000L;

    /** The world we joined this load (we keep it in step), and whether the player let it go. */
    private static boolean joinedHere;
    private static boolean letGo;
    private static boolean saveWanted;
    private static boolean exitWanted;
    private static boolean endShown;

    /** The world (seed) the running session belongs to, or null. Kept across loads, unlike the rest. */
    private static String sessionWorld;

    /**
     * This load of the world: new each time a save loads. The host writes it
     * into every save it makes, so a friend's copy says which load of the
     * host's world it came from, and the host tells friends its current one
     * as they join. A mismatch means the friend's copy is from another load
     * (the host loaded a save since): it's time for a fresh copy.
     */
    public static final String EPOCH_KEY = "$multisector_epoch";
    /**
     * Each of the host's saves has its own id too, and a load says which save
     * it came from. A friend's copy of exactly that save, not played since
     * it was downloaded, is the world the host has: not out of date, though it
     * carries the previous load's id. (Downloaded while the host's game was
     * starting, the launcher shares the save from disk, the one the host is
     * loading. Before 0.1.37 such a copy was called out of date, and the friend
     * sent back to the main menu for a "fresh copy" of the same thing.)
     */
    public static final String SAVE_ID_KEY = "$multisector_saveId";
    /** A friend's copy has been saved since it was downloaded: it's moved on from the host's save. */
    public static final String PLAYED_KEY = "$multisector_copyPlayed";
    /** The id of the save this load came from (host), or "". */
    private static String loadedFrom = "";
    private static String epoch = newEpoch();
    /** Our copy isn't from the host's current load of the world. */
    private static boolean staleCopy;
    private static boolean staleShown;
    /** The host's load our copy was found stale against, or null. */
    private static String staleAgainst;
    /** Leave for the main menu without saving (the launcher brings a fresh copy). */
    private static boolean exitNoSave;
    /** Asks the MultiSector launcher (if open) to download the host's world again. */
    public static final String REJOIN_FILE = multisector.net.NetConfig.REJOIN_FILE;

    private static String newEpoch() {
        return Long.toHexString(new java.util.Random().nextLong() & Long.MAX_VALUE);
    }

    /**
     * First thing on every load: a session from another world ends, and this
     * load gets its own id. A host who loaded its world again tells friends,
     * whose copies are now ahead of it: they're offered a fresh one.
     */
    public static void worldLoaded() {
        checkWorld();
        // A friend loaded a save themselves (the game's Load menu, or quickload rebound) while still connected:
        // the connection would carry on as if nothing happened, and the copy they loaded skips everything a load
        // goes through: choosing their character in a fresh download (else they play as the host's captain), and
        // the check for an old copy. So they leave the session first; AutoConnect then treats this load like any.
        Session st = Session.get();
        if (st.getState() == Session.State.CONNECTED || st.getState() == Session.State.CONNECTING) {
            log.info("[MultiSector] a save was loaded while connected to the host: leaving, then joining afresh");
            st.stop();
            st.notice("You loaded a save while connected: rejoining the host's world from it. If it's an old copy, "
                    + "you'll be offered a fresh one.");
        }
        epoch = newEpoch();
        String from = Global.getSector().getMemoryWithoutUpdate().getString(SAVE_ID_KEY);
        loadedFrom = from == null ? "" : from;
        Session s = Session.get();
        s.setWorldEpoch(epoch, loadedFrom);
        if (s.getState() == Session.State.HOSTING) {
            // The shared date is this save's now, not where the previous load had got to.
            s.getSharedClock().restart();
            s.sendHostOrder("{\"k\":\"epoch\",\"id\":\"" + epoch + "\",\"from\":\"" + loadedFrom + "\"}");
            log.info("[MultiSector] loaded our world again while hosting (load " + epoch + "): friends' copies are now "
                    + "out of date, and the shared date starts from this save");
            s.notice("You loaded a save while hosting: friends are asked to get a fresh copy of the world.");
        }
    }

    /** When we last saved on our own (not for the host), System.nanoTime, or 0. */
    private static long ownSaveAt;
    /** Saving because the host did: no request back to the host. */
    private static boolean savingForHost;
    /** The game's own autosave setting before we turned it off for a session (friends), or null. */
    private static Boolean autosaveWas;
    private static final String AUTOSAVE = "autosaveFeatureEnabled";

    private long nextTry;
    private long nextRemind;
    private boolean waitingShown;

    /**
     * This load is a copy we saved ourselves (a friend's copy, played and saved since it was downloaded), not a
     * fresh download. It's behind the host's world as soon as the host plays on: its date, fleets, colonies and
     * our own character are as they were when we saved. Loading it again is never the host's world.
     */
    private static boolean ownCopyLoaded;

    /** A save loaded: a new world, nothing joined yet. */
    public static void forget() {
        try {
            ownCopyLoaded = Global.getSector().getMemoryWithoutUpdate().getBoolean(PLAYED_KEY);
        } catch (RuntimeException e) {
            ownCopyLoaded = false;
        }
        joinedHere = false;
        letGo = false;
        saveWanted = false;
        exitWanted = false;
        endShown = false;
        staleCopy = false;
        staleShown = false;
        staleAgainst = null;
        exitNoSave = false;
        // Loaded from the game's own Load menu while still connected: the connection carries on, so no world id
        // comes from the host to catch it. A copy we saved ourselves is behind the host's world: say so now.
        if (ownCopyLoaded && Session.get().getState() == Session.State.CONNECTED
                && !MultiSectorConfig.isAllowOldCopy()) {
            staleCopy = true;
            log.info("[MultiSector] loaded a copy we saved ourselves while connected: behind the host's world");
        }
    }

    /**
     * A save just loaded. If a session is still running from another world
     * (the player loaded a different save while hosting or connected), it
     * ends: other players must never be attached to a world that isn't theirs.
     */
    public static void checkWorld() {
        Session s = Session.get();
        String seed = Global.getSector().getSeedString();
        if (s.isActive() && sessionWorld != null && !sessionWorld.equals(seed)) {
            log.info("[MultiSector] loaded another world (" + seed + ") during a session for " + sessionWorld + "; leaving it");
            s.stop();
            s.notice("You loaded another world, so you left the multiplayer session.");
        }
        if (!s.isActive()) sessionWorld = null;
    }

    /** The player left or stopped the session themselves (F8): don't hold the world for it. */
    public static void letGo() {
        letGo = true;
    }

    /** A world we joined this load and haven't let go of, connected right now or not. */
    static boolean joinedWorld() {
        return joinedHere && !letGo;
    }

    /**
     * This world is a friend's copy of the host's: joined (or joining) this load, our character applied to it, or
     * the character chooser still up on a fresh download. Its saves and loads aren't the world's.
     */
    static boolean friendsCopy() {
        Session.State st = Session.get().getState();
        if (st == Session.State.HOSTING) return false;
        return st == Session.State.CONNECTED || st == Session.State.CONNECTING || joinedWorld()
                || multisector.character.ProfileApplier.appliedFor() != null
                || multisector.ui.CharacterChooser.isPending();
    }

    /** Holding this world paused until we're back with the host (for the Multiplayer window). */
    public static boolean isWaiting() {
        Session s = Session.get();
        return joinedHere && !letGo && MultiSectorConfig.isWaitForHost() && s.getState() != Session.State.CONNECTED
                && s.getState() != Session.State.HOSTING && !(s.hostEnded() && MultiSectorConfig.isEndWhenHostLeaves());
    }

    public boolean isDone() {
        return false;
    }

    public boolean runWhilePaused() {
        return true;
    }

    public void advance(float amount) {
        Session s = Session.get();
        Session.State st = s.getState();
        MenuLock.advance(friendsCopy());
        friendAutosave(friendsCopy());
        if (st == Session.State.IDLE && !joinedHere) sessionWorld = null;
        else if (sessionWorld == null && st != Session.State.IDLE) sessionWorld = Global.getSector().getSeedString();
        if (st == Session.State.CONNECTING || st == Session.State.CONNECTED) {
            joinedHere = true;
            letGo = false;
        }
        if (st == Session.State.CONNECTED) waitingShown = false; // a later wait says so again
        if (st == Session.State.HOSTING) {
            joinedHere = false;
            return;
        }
        if (st == Session.State.CONNECTED) {
            String order;
            while ((order = s.pollHostOrder()) != null) hostOrder(s, order);
            // The host's world closed while their hosting runs on (back at their main menu): we're done too.
            if (s.hostEnded() && MultiSectorConfig.isEndWhenHostLeaves()) s.stop();
            if (staleCopy && !staleShown) showStale();
            return;
        }
        String order;
        while ((order = s.pollHostOrder()) != null) hostOrder(s, order); // "end" can arrive just before the drop
        if (!joinedHere || letGo) return;

        if (s.hostEnded()) {
            if (MultiSectorConfig.isEndWhenHostLeaves() && !endShown) showEnded(s);
            if (MultiSectorConfig.isEndWhenHostLeaves()) return;
        }
        if (!MultiSectorConfig.isWaitForHost() || st != Session.State.IDLE) return;
        // Not connected to the world we joined: it waits, and we keep trying.
        CampaignUIAPI ui = Global.getSector().getCampaignUI();
        if (ClockSync.isMapView() && !Global.getSector().isPaused()) Global.getSector().setPaused(true);
        long now = System.nanoTime();
        String[] to = s.getLastJoin();
        if (to == null) return;
        if (!waitingShown || now - nextRemind > 0) {
            waitingShown = true;
            nextRemind = now + REMIND_NANOS;
            if (ui != null) {
                ui.addMessage("MultiSector: waiting for the host's world (" + to[0] + "), so this one stays paused. "
                        + MultiSectorConfig.getHotkeyName() + " to stop waiting.", Misc.getHighlightColor());
            }
        }
        if (now - nextTry < 0) return;
        nextTry = now + RETRY_NANOS;
        try {
            s.clearHostEnded();
            s.join(to[0], parse(to[1]), to[2]);
        } catch (RuntimeException e) {
            log.info("[MultiSector] couldn't retry joining: " + e);
        }
    }

    private static int parse(String port) {
        try {
            return Integer.parseInt(port);
        } catch (NumberFormatException e) {
            return MultiSectorConfig.getPort();
        }
    }

    private void hostOrder(Session s, String json) {
        try {
            JSONObject o = new JSONObject(json);
            String k = o.optString("k");
            if ("save".equals(k)) {
                if (MultiSectorConfig.isSaveWithHost()) {
                    // The old way (saveWithHost: true): save this copy too.
                    if (System.nanoTime() - ownSaveAt > 90_000_000_000L || ownSaveAt == 0) saveWanted = true;
                } else {
                    // Only the host saves: our copy isn't written (that's what made old copies to load). Our
                    // character goes to the host's save instead, and stays on this PC.
                    exportCharacter("the host saved");
                }
            } else if ("epoch".equals(k)) {
                MemoryAPI sm = Global.getSector().getMemoryWithoutUpdate();
                String ours = sm.getString(EPOCH_KEY);
                String theirs = o.optString("id", "");
                // A copy from before world ids (an older save) can't tell: left as it is.
                boolean stale = ours != null && !ours.isEmpty() && !theirs.isEmpty() && !ours.equals(theirs);
                // An unplayed copy of exactly the save the host loaded is the host's world, whatever load made it.
                String from = o.optString("from", "");
                String ourSave = sm.getString(SAVE_ID_KEY);
                if (stale && !from.isEmpty() && from.equals(ourSave) && !sm.getBoolean(PLAYED_KEY)) {
                    stale = false;
                    log.info("[MultiSector] our copy is of the save the host loaded (" + from + "): up to date");
                }
                // A copy we saved ourselves and loaded again is behind the host's world, whatever the host did.
                if (ownCopyLoaded && !stale) {
                    stale = true;
                    log.info("[MultiSector] this is a copy we saved ourselves, loaded again: behind the host's world");
                }
                // Asked again each time the host loads a save, even after "Play on in this copy".
                if (stale && !theirs.equals(staleAgainst)) {
                    staleShown = false;
                    log.info("[MultiSector] our copy is from load " + ours + " of the host's world; theirs is now " + theirs);
                }
                staleAgainst = stale ? theirs : null;
                staleCopy = stale;
            }
        } catch (Exception e) {
            log.info("[MultiSector] bad order from the host: " + e);
        }
    }

    // ================================================================ host

    /** Host, before every save: tell friends to save too, and remember who's playing. */
    public static void beforeSave() {
        Session s = Session.get();
        // Only a hosting world's saves carry its load id: a friend's copy keeps the host's, whatever it saves.
        if (s.getState() == Session.State.HOSTING) {
            MemoryAPI sm = Global.getSector().getMemoryWithoutUpdate();
            sm.set(EPOCH_KEY, epoch);
            sm.set(SAVE_ID_KEY, newEpoch()); // this save's own id: a copy of it is current if the host loads it
            sm.unset(PLAYED_KEY);
        } else if (friendsCopy()) {
            // Our copy moves on from the host's save it came from, connected or not (an offline save of it is
            // just as old once loaded again).
            Global.getSector().getMemoryWithoutUpdate().set(PLAYED_KEY, true);
            if (s.getState() != Session.State.CONNECTED) log.info("[MultiSector] a friend's copy saved while not connected: marked as our own copy");
        }
        if (s.getState() == Session.State.HOSTING) {
            JSONArray names = new JSONArray();
            for (Session.Player p : s.getPlayers()) if (p.id != s.getMyId()) names.put(p.name);
            Global.getSector().getMemoryWithoutUpdate().set(PLAYERS_KEY, names.toString());
            s.sendHostOrder("{\"k\":\"save\"}");
        } else if (s.getState() == Session.State.CONNECTED) {
            exportCharacter("saving");
            if (!savingForHost) {
                // A save of our own (a friend's copy isn't the world): the host saves the real one, and so everyone.
                ownSaveAt = System.nanoTime();
                s.requestHostSave();
                log.info("[MultiSector] we saved on our own; asked the host to save the world");
            }
        }
    }

    /**
     * A friend's copy of the host's world never autosaves, connected or not:
     * it isn't the world, and saves come from the host. (Off only while
     * connected, a friend who dropped out and played on got an autosave of
     * their own: an old copy to load later.) The game's own setting is put
     * back once this isn't a friend's copy. (The game reads it fresh at every
     * autosave check.)
     */
    private static void friendAutosave(boolean connected) {
        com.fs.starfarer.api.SettingsAPI set = Global.getSettings();
        try {
            if (connected && autosaveWas == null) {
                autosaveWas = set.getBoolean(AUTOSAVE);
                set.setBoolean(AUTOSAVE, false);
                log.info("[MultiSector] autosave off in a friend's copy (the host's saves are the world's)");
            } else if (!connected && autosaveWas != null) {
                set.setBoolean(AUTOSAVE, autosaveWas);
                autosaveWas = null;
            }
        } catch (RuntimeException e) {
            autosaveWas = Boolean.TRUE; // a game without the setting: nothing to switch, and don't try again
        }
    }

    /** Host, just after starting to host this world: optionally wait for last session's players. */
    public static void waitForLastPlayers() {
        if (!MultiSectorConfig.isWaitForAllPlayers()) return;
        Session s = Session.get();
        if (s.getState() != Session.State.HOSTING) return;
        String text = Global.getSector().getMemoryWithoutUpdate().getString(PLAYERS_KEY);
        if (text == null || text.isEmpty()) return;
        StringBuilder who = new StringBuilder();
        try {
            JSONArray names = new JSONArray(text);
            for (int i = 0; i < names.length(); i++) {
                String n = names.optString(i, "");
                if (n.isEmpty()) continue;
                s.getSharedClock().hold(n, WAIT_ALL_NANOS, System.nanoTime());
                if (who.length() > 0) who.append(", ");
                who.append(n);
            }
        } catch (Exception e) {
            return;
        }
        if (who.length() > 0) {
            s.notice("Waiting for " + who + " (playing at your last save) to join. Unpause to start without them.");
        }
    }

    // ================================================================ friends: saving and leaving

    public int getListenerInputPriority() {
        return 0;
    }

    public void processCampaignInputPreCore(List<InputEventAPI> events) {
        blockQuickload(events);
        if (!ClockSync.isMapView()) return;
        CampaignUIAPI ui = Global.getSector().getCampaignUI();
        Session ses = Session.get();
        if (ses.getState() == Session.State.HOSTING) {
            // A friend saved: the world's real save is ours (and saving tells every friend to save too).
            String asked = ses.pollFriendSaveRequest();
            if (asked != null) {
                boolean saved = false;
                try {
                    saved = ui.cmdSave();
                } catch (RuntimeException e) {
                    log.warn("[MultiSector] save for " + asked + " failed", e);
                }
                log.info("[MultiSector] " + asked + " saved, so we saved the world: " + saved);
                if (saved) ses.notice(asked + " saved, so the world was saved for everyone.");
            }
            return;
        }
        if (exitWanted) {
            exitWanted = false;
            // Leaving a copy we'd saved and loaded again: its character is the old one. The newer one (on this
            // PC, and in the host's save) must not be written over with it.
            if (exitNoSave && ownCopyLoaded) log.info("[MultiSector] leaving an old copy of ours: its character isn't exported");
            else exportCharacter("leaving");
            boolean saved = false;
            try {
                // A friend's copy is never saved (it would be an old copy to load later): only with saveWithHost.
                if (!exitNoSave && MultiSectorConfig.isSaveWithHost()) saved = ui.cmdSave();
            } catch (RuntimeException e) {
                log.warn("[MultiSector] save before leaving failed", e);
            }
            log.info("[MultiSector] leaving for the main menu (" + (exitNoSave ? "for a fresh copy" : "the host ended the session")
                    + "); copy saved: " + saved);
            ui.cmdExitWithoutSaving();
            return;
        }
        if (saveWanted && Session.get().getState() == Session.State.CONNECTED) {
            saveWanted = false;
            boolean saved = false;
            savingForHost = true;
            try {
                saved = ui.cmdSave(); // our beforeGameSave exports the character too
            } catch (RuntimeException e) {
                log.warn("[MultiSector] save with the host failed", e);
            } finally {
                savingForHost = false;
            }
            log.info("[MultiSector] saved along with the host: " + saved);
            if (saved) Session.get().notice("Saved along with the host (your character too).");
        }
    }

    public void processCampaignInputPreFleetControl(List<InputEventAPI> events) {
    }

    public void processCampaignInputPostCore(List<InputEventAPI> events) {
    }

    /** After a battle: export once it's over (its result applied), and again back on the map (after salvage). */
    private static boolean afterBattle, afterBattleMap;

    /**
     * A battle is starting (ours, or our view of a friend's): our character as it is going in, so a crash during
     * the battle (the game can't save mid-battle) loses only the battle, not everything since the last save.
     */
    static void battleStarting() {
        exportCharacter("before a battle");
        afterBattle = true;
        afterBattleMap = true;
    }

    /** Every campaign frame (dialogs included): the character again once a battle is over. */
    static void afterBattleFrame() {
        if (!afterBattle && !afterBattleMap) return;
        if (Global.getCurrentState() != com.fs.starfarer.api.GameState.CAMPAIGN) return;
        if (afterBattle) {
            afterBattle = false;
            exportCharacter("a battle's result");
        }
        if (afterBattleMap && ClockSync.isMapView()) {
            afterBattleMap = false;
            exportCharacter("back on the map after a battle");
        }
    }

    /** Our character as it is now in this world, for the character chooser next time we join it. */
    static void exportCharacter(String why) {
        // Only a copy with our character in it. A fresh download, before the character chooser, has the host's
        // captain as the player: exporting that would make the host's character ours (seen 1 Dec: "chuky").
        if (Session.get().getState() != Session.State.HOSTING
                && (multisector.character.ProfileApplier.appliedFor() == null || multisector.ui.CharacterChooser.isPending())) {
            log.info("[MultiSector] not exporting (" + why + "): no character of ours in this copy yet");
            return;
        }
        try {
            String summary = CharacterExporter.export(CharacterExporter.worldFile(Global.getSector().getSeedString()));
            log.info("[MultiSector] exported our character (" + why + "): " + summary);
            CharacterVault.exported(); // and to the host's save
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't export our character (" + why + ")", e);
        }
    }

    /** "The host ended the session": back to the main menu (or, if asked, stay offline). */
    private static void showEnded(Session s) {
        CampaignUIAPI ui = Global.getSector().getCampaignUI();
        if (ui == null || ui.isShowingDialog() || ui.isShowingMenu() || !ClockSync.isMapView()) return;
        endShown = true;
        Global.getSector().setPaused(true);
        ui.showInteractionDialog(new Ended(), Global.getSector().getPlayerFleet());
    }

    /** Tells the MultiSector launcher to download the host's world again (waiting for them first if asked). */
    static void askLauncher(boolean waitForHost) {
        String[] to = Session.get().getLastJoin();
        if (to == null) return;
        try {
            String address = to[0] + (parse(to[1]) != multisector.net.NetConfig.DEFAULT_PORT ? ":" + to[1] : "");
            JSONObject j = new JSONObject().put("address", address).put("name", to[2])
                    .put("wait", waitForHost).put("at", System.currentTimeMillis());
            Global.getSettings().writeTextFileToCommon(REJOIN_FILE, j.toString());
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't ask the launcher for a fresh copy", e);
        }
    }

    /**
     * F9, the game's quickload, does nothing in a friend's copy of the host's world (unless {@code allowOldCopy}):
     * it loads an older save of the copy, which is how the world and the player's character fall behind the
     * host's. Only the default key: a player who rebinds it, or uses a Load menu, is caught when they connect
     * (the copy is then out of date). Quicksave (F5) stays: a friend's save makes the host save the world.
     */
    private static void blockQuickload(List<InputEventAPI> events) {
        if (events == null) return;
        if (!friendsCopy()) return; // the host's own world, or a game of one's own: theirs to save and load
        for (InputEventAPI e : events) {
            if (e.isConsumed() || !e.isKeyboardEvent()) continue;
            int key = e.getEventValue();
            if (quickLoadKey == 0) readQuickKeys();
            if (key == quickLoadKey && !MultiSectorConfig.isAllowOldCopy()) {
                e.consume(); // down and up both, so the game never sees it
                if (e.isKeyDownEvent()) {
                    log.info("[MultiSector] quickload blocked: this is a copy of the host's world");
                    Session.get().notice("Quickload is off in the host's world: an older save of your copy would put "
                            + "you behind everyone. " + MultiSectorConfig.getHotkeyName() + " has Get a fresh copy.");
                }
            } else if (key == quickSaveKey) {
                // Quicksave: the host saves the world, not this copy.
                e.consume();
                if (e.isKeyDownEvent()) askHostToSave();
            }
        }
    }

    private static int quickLoadKey, quickSaveKey;

    /** The game's quickload and quicksave keys as the player has them bound (F9 and F5 by default). */
    private static void readQuickKeys() {
        quickLoadKey = quickKey("QUICK_LOAD", org.lwjgl.input.Keyboard.KEY_F9);
        quickSaveKey = quickKey("QUICK_SAVE", org.lwjgl.input.Keyboard.KEY_F5);
        log.info("[MultiSector] quickload key " + org.lwjgl.input.Keyboard.getKeyName(quickLoadKey) + ", quicksave key "
                + org.lwjgl.input.Keyboard.getKeyName(quickSaveKey));
    }

    private static int quickKey(String control, int fallback) {
        try {
            int k = JointCombat.Mirror.keyOf(Global.getSettings().getControlStringForEnumName(control));
            return k > 0 ? k : fallback;
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    /**
     * A friend wants to save (F5, or the F8 window): the host's save is the world's, so the host saves it, and
     * our character (sent to the host's save first) with it. This copy isn't saved on its own.
     */
    public static void askHostToSave() {
        Session s = Session.get();
        if (s.getState() != Session.State.CONNECTED) {
            s.notice("Not connected to the host, so nothing was saved: the host's save is the world's. "
                    + "Your character is kept on this PC.");
            exportCharacter("saving while not connected");
            return;
        }
        exportCharacter("asked the host to save"); // and to the host's save, before they save
        s.requestHostSave();
        log.info("[MultiSector] asked the host to save the world");
        s.notice("Asked the host to save the world (with your character in it).");
    }

    /** "The host's world has moved on": get a fresh copy, or play on in this one. */
    private static void showStale() {
        CampaignUIAPI ui = Global.getSector().getCampaignUI();
        if (ui == null || ui.isShowingDialog() || ui.isShowingMenu() || !ClockSync.isMapView()) return;
        staleShown = true;
        log.info("[MultiSector] asking whether to get a fresh copy of the host's world");
        ui.showInteractionDialog(new Stale(), Global.getSector().getPlayerFleet());
    }

    private static final class Stale implements InteractionDialogPlugin {
        private InteractionDialogAPI dialog;

        public void init(InteractionDialogAPI dialog) {
            this.dialog = dialog;
            dialog.getTextPanel().addPara(ownCopyLoaded
                    ? "This is a copy of the world you saved yourself. The host's world has moved on since: its date, "
                    + "fleets and colonies, and your character as the host's save has them."
                    : "This copy of the world isn't the host's any more: they've loaded their save since it was made "
                    + "(or it's from an earlier session). Fleets, markets and events won't match.");
            dialog.getTextPanel().addPara("A fresh copy takes a moment: your character comes from the host's save, you "
                    + "go back to the main menu, and the MultiSector launcher downloads the host's world. Then click "
                    + "Continue.");
            dialog.getTextPanel().addPara("The launcher needs to be open. If it isn't, open it and click Join and launch.",
                    Misc.getGrayColor());
            dialog.getOptionPanel().addOption("Get a fresh copy", "fresh");
            if (MultiSectorConfig.isAllowOldCopy()) {
                dialog.getOptionPanel().addOption("Play on in this copy", "stay");
                dialog.setOptionOnEscape("Play on in this copy", "stay");
            } else {
                // Playing on in an old copy is how worlds and characters drift apart: not while connected.
                dialog.setOptionOnEscape("Get a fresh copy", "fresh");
            }
        }

        public void optionSelected(String optionText, Object optionData) {
            log.info("[MultiSector] out-of-date copy: " + ("fresh".equals(optionData) ? "getting a fresh one" : "playing on"));
            if ("fresh".equals(optionData)) {
                askLauncher(false);
                exitNoSave = true; // this copy is the old one: nothing in it to keep but the character
                exitWanted = true;
                Session.get().stop();
                letGo(); // leaving on purpose: don't hold this world for the host
            } else {
                Session.get().notice("Playing on in an old copy of the host's world. F8 has Get a fresh copy.");
            }
            dialog.dismiss();
        }

        public void optionMousedOver(String optionText, Object optionData) {
        }

        public void advance(float amount) {
        }

        public void backFromEngagement(EngagementResultAPI battleResult) {
        }

        public Object getContext() {
            return null;
        }

        public Map<String, MemoryAPI> getMemoryMap() {
            return null;
        }
    }

    /** F8: leave and get a fresh copy of the host's world, any time. */
    public static void freshCopyNow() {
        askLauncher(false);
        exitNoSave = true;
        exitWanted = true;
        Session.get().stop();
        letGo();
    }

    /** The host's world has moved on from our copy (for the Multiplayer window). */
    public static boolean isStaleCopy() {
        return staleCopy;
    }

    private static final class Ended implements InteractionDialogPlugin {
        private InteractionDialogAPI dialog;

        public void init(InteractionDialogAPI dialog) {
            this.dialog = dialog;
            dialog.getTextPanel().addPara("The host ended the session, so this world has nobody to keep it in step.");
            dialog.getTextPanel().addPara("Your character and this world are saved now. Your character comes along "
                    + "when you next join.");
            dialog.getTextPanel().addPara("If the MultiSector launcher is open, it waits for the host to be back and "
                    + "downloads their world again. Then click Continue.", Misc.getGrayColor());
            dialog.getOptionPanel().addOption("Return to the main menu", "exit");
            dialog.getOptionPanel().addOption("Stay here, offline", "stay");
            dialog.setOptionOnEscape("Return to the main menu", "exit");
        }

        public void optionSelected(String optionText, Object optionData) {
            if ("stay".equals(optionData)) {
                letGo();
                Session.get().notice("Playing offline. This world no longer follows the host's.");
            } else {
                askLauncher(true); // it waits for the host to be back, then fetches a fresh copy
                exitWanted = true; // carried out from the map, outside this dialog
            }
            dialog.dismiss();
        }

        public void optionMousedOver(String optionText, Object optionData) {
        }

        public void advance(float amount) {
        }

        public void backFromEngagement(EngagementResultAPI battleResult) {
        }

        public Object getContext() {
            return null;
        }

        public Map<String, MemoryAPI> getMemoryMap() {
            return null;
        }
    }
}
