package multisector.ui;

import com.fs.starfarer.api.Global;
import multisector.net.NetConfig;
import org.apache.log4j.Logger;
import org.json.JSONObject;
import org.lwjgl.input.Keyboard;

/** Settings from data/config/multisector.json, loaded once at startup. */
public final class MultiSectorConfig {

    public static final String MOD_ID = "multisector";
    private static final String PATH = "data/config/multisector.json";

    private static int hotkey = Keyboard.KEY_F8;
    private static String hotkeyName = "F8";
    private static int port = NetConfig.DEFAULT_PORT;
    private static boolean showHintOnLoad = true;
    private static boolean holdWhileJoining = true;
    private static int hostAutosaveMinutes = 10;
    private static boolean syncNpcFleets = true;
    private static boolean moveFleetsDuringHostDialogs = true;
    private static boolean showPlayersHud = true;
    private static boolean jointBattleView = true;
    private static boolean jointBattleDeployAll = true;
    private static boolean jointBattleChecks = true;
    private static boolean holdWhileEveryoneBusy = true;
    private static boolean routesCatchUp = true;
    private static boolean friendsCanFastForward = false;
    private static boolean waitForHost = true;
    private static boolean endWhenHostLeaves = true;
    private static boolean saveWithHost = false;
    private static boolean allowOldCopy = false;
    private static boolean viewModSystems = true;
    private static boolean viewSystemEffects = true;
    private static boolean friendHomeworldAvoidClaimed = true;
    private static String friendHomeworldNeighbours = "emptyFirst";
    private static final java.util.Set<String> friendHomeworldExclude = new java.util.HashSet<String>();
    private static boolean waitForAllPlayers = false;
    private static boolean shareSurveys = true;
    private static boolean keepMovingInMenus = true;
    private static boolean joinNpcBattles = true;
    private static boolean shareRaids = true;
    private static boolean shareSystemBounties = true;
    private static boolean shareBases = true;
    private static final java.util.List<String> hostOnlyEventManagers = new java.util.ArrayList<String>();
    private static boolean sharePersonBounties = true;
    private static boolean keepWorldProgress = true;
    private static boolean shareLogWithHost = true;
    private static boolean nexerelinFromHost = true;
    private static boolean protectOfflineColonies = true;
    private static boolean shareFactionRelations = true;
    private static boolean shareStoryRewards = true;
    private static boolean shareStoryProgress = true;
    private static long hostSettingsReadAt;
    private static int hudHotkey = Keyboard.KEY_F7;
    private static String hudHotkeyName = "F7";
    private static int chatHotkey = Keyboard.KEY_RETURN;
    private static String chatHotkeyName = "Enter";
    private static int playersHotkey = Keyboard.KEY_F6;
    private static String playersHotkeyName = "F6";
    private static String hudCorner = "topRight";
    private static float hudOffsetX = 0f;
    private static float hudOffsetY = 0f;

    private MultiSectorConfig() {
    }

    public static void load() {
        Logger log = Global.getLogger(MultiSectorConfig.class);
        try {
            JSONObject json = Global.getSettings().loadJSON(PATH, MOD_ID);
            String key = json.optString("hotkey", "F8").trim().toUpperCase();
            int idx = Keyboard.getKeyIndex(key);
            if (idx != Keyboard.KEY_NONE) {
                hotkey = idx;
                hotkeyName = key;
            } else {
                log.warn("[MultiSector] unknown hotkey \"" + key + "\" in " + PATH + ", using F8");
            }
            int p = json.optInt("port", NetConfig.DEFAULT_PORT);
            port = p > 0 && p < 65536 ? p : NetConfig.DEFAULT_PORT;
            showHintOnLoad = json.optBoolean("showHintOnLoad", true);
            holdWhileJoining = json.optBoolean("holdWhileJoining", true);
            hostAutosaveMinutes = Math.max(0, json.optInt("hostAutosaveMinutes", 10));

            syncNpcFleets = json.optBoolean("syncNpcFleets", true);
            moveFleetsDuringHostDialogs = json.optBoolean("moveFleetsDuringHostDialogs", true);
            showPlayersHud = json.optBoolean("showPlayersHud", true);
            jointBattleView = json.optBoolean("jointBattleView", true);
            jointBattleDeployAll = json.optBoolean("jointBattleDeployAll", true);
            jointBattleChecks = json.optBoolean("jointBattleChecks", true);
            holdWhileEveryoneBusy = json.optBoolean("holdWhileEveryoneBusy", true);
            routesCatchUp = json.optBoolean("routesCatchUp", true);
            friendsCanFastForward = json.optBoolean("friendsCanFastForward", false);
            waitForHost = json.optBoolean("waitForHost", true);
            endWhenHostLeaves = json.optBoolean("endWhenHostLeaves", true);
            saveWithHost = json.optBoolean("saveWithHost", false);
            allowOldCopy = json.optBoolean("allowOldCopy", false);
            viewModSystems = json.optBoolean("viewModSystems", true);
            viewSystemEffects = json.optBoolean("viewSystemEffects", true);
            waitForAllPlayers = json.optBoolean("waitForAllPlayers", false);
            shareSurveys = json.optBoolean("shareSurveys", true);
            keepMovingInMenus = json.optBoolean("keepMovingInMenus", true);
            joinNpcBattles = json.optBoolean("joinNpcBattles", true);
            shareRaids = json.optBoolean("shareRaids", true);
            shareSystemBounties = json.optBoolean("shareSystemBounties", true);
            shareBases = json.optBoolean("shareBases", true);
            hostOnlyEventManagers.clear();
            org.json.JSONArray hm = json.optJSONArray("hostOnlyEventManagers");
            for (int i = 0; hm != null && i < hm.length(); i++) {
                String k = hm.optString(i, "").trim();
                if (!k.isEmpty()) hostOnlyEventManagers.add(k);
            }
            sharePersonBounties = json.optBoolean("sharePersonBounties", true);
            keepWorldProgress = json.optBoolean("keepWorldProgress", true);
            shareLogWithHost = json.optBoolean("shareLogWithHost", true);
            nexerelinFromHost = json.optBoolean("nexerelinFromHost", true);
            protectOfflineColonies = json.optBoolean("protectOfflineColonies", true);
            shareFactionRelations = json.optBoolean("shareFactionRelations", true);
            shareStoryRewards = json.optBoolean("shareStoryRewards", true);
            shareStoryProgress = json.optBoolean("shareStoryProgress", true);
            int[] ck = key(json.optString("chatHotkey", "ENTER"), Keyboard.KEY_RETURN);
            chatHotkey = ck[0];
            chatHotkeyName = chatHotkey == Keyboard.KEY_RETURN ? "Enter" : Keyboard.getKeyName(chatHotkey);
            int[] pk = key(json.optString("playersHotkey", "F6"), Keyboard.KEY_F6);
            playersHotkey = pk[0];
            playersHotkeyName = Keyboard.getKeyName(playersHotkey);
            String hk = json.optString("hudHotkey", "F7").trim().toUpperCase();
            int hidx = Keyboard.getKeyIndex(hk);
            if (hidx != Keyboard.KEY_NONE) {
                hudHotkey = hidx;
                hudHotkeyName = hk;
            } else {
                log.warn("[MultiSector] unknown hudHotkey \"" + hk + "\" in " + PATH + ", using F7");
            }
            String corner = json.optString("hudCorner", "topRight").trim();
            if (corner.equals("topLeft") || corner.equals("topRight") || corner.equals("bottomLeft")
                    || corner.equals("bottomRight")) {
                hudCorner = corner;
            } else {
                log.warn("[MultiSector] hudCorner should be topLeft, topRight, bottomLeft or bottomRight; using topRight");
            }
            friendHomeworldAvoidClaimed = json.optBoolean("friendHomeworldAvoidClaimed", true);
            String nb = json.optString("friendHomeworldNeighbours", "emptyFirst").trim();
            if (nb.equals("emptyOnly") || nb.equals("emptyFirst") || nb.equals("allow")) {
                friendHomeworldNeighbours = nb;
            } else {
                log.warn("[MultiSector] friendHomeworldNeighbours should be emptyOnly, emptyFirst or allow; using emptyFirst");
            }
            friendHomeworldExclude.clear();
            org.json.JSONArray ex = json.optJSONArray("friendHomeworldExclude");
            for (int i = 0; ex != null && i < ex.length(); i++) {
                String id = ex.optString(i, "").trim().toLowerCase(java.util.Locale.ROOT);
                if (!id.isEmpty()) friendHomeworldExclude.add(id);
            }
            hudOffsetX = (float) json.optDouble("hudOffsetX", 0);
            hudOffsetY = (float) json.optDouble("hudOffsetY", 0);
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't read " + PATH + ", using defaults: " + e);
        }
    }

    public static int getHotkey() { return hotkey; }
    public static String getHotkeyName() { return hotkeyName; }
    public static int getPort() { return port; }
    public static boolean isShowHintOnLoad() { return showHintOnLoad; }
    /** Host: pause the shared world from a friend's download until they connect. */
    public static boolean isHoldWhileJoining() { return holdWhileJoining; }

    /** Host: save every this many minutes while friends are on (0: never). */
    public static int getHostAutosaveMinutes() { return hostAutosaveMinutes; }
    /** In a star system shared with the host, show the host's NPC fleets instead of this game's own. */
    public static boolean isSyncNpcFleets() { return syncNpcFleets; }
    /** Host: keep NPC fleets in the host's system moving for friends while the host is in a dialog. */
    public static boolean isMoveFleetsDuringHostDialogs() { return moveFleetsDuringHostDialogs; }
    /** Whether the players panel starts shown. */
    public static boolean isShowPlayersHud() { return showPlayersHud; }
    public static int getChatHotkey() { return chatHotkey; }
    public static String getChatHotkeyName() { return chatHotkeyName; }
    public static int getPlayersHotkey() { return playersHotkey; }
    public static String getPlayersHotkeyName() { return playersHotkeyName; }

    /** A key by name ("F6", "ENTER"/"RETURN", "Y"); the fallback if it isn't one. */
    private static int[] key(String name, int fallback) {
        String n = name == null ? "" : name.trim().toUpperCase();
        if (n.equals("ENTER")) n = "RETURN";
        int k = n.isEmpty() ? 0 : Keyboard.getKeyIndex(n);
        if (k <= 0) {
            com.fs.starfarer.api.Global.getLogger(MultiSectorConfig.class).warn("[MultiSector] unknown key \"" + name + "\" in " + PATH + ", using " + Keyboard.getKeyName(fallback));
            k = fallback;
        }
        return new int[]{k};
    }
    /** Joining someone's battle opens a live view of it, where you pilot one of your ships. */
    public static boolean isJointBattleView() { return jointBattleView; }
    /** The leader's game deploys every combat-ready ship of a player who joined (not just what fits). */
    public static boolean isJointBattleDeployAll() { return jointBattleDeployAll; }
    /** Joint battles write comparison tables of every ship to starsector.log, on both games. */
    public static boolean isJointBattleChecks() { return jointBattleChecks; }
    /** Host: the shared world waits while nobody is on the map (everyone in a battle, dialog or menu). */
    public static boolean isHoldWhileEveryoneBusy() { return holdWhileEveryoneBusy; }
    /** Every game: when the date jumps (after a battle, a menu, docking), routes move on by the days it skipped. */
    public static boolean isRoutesCatchUp() { return routesCatchUp; }
    /** Host: a friend's fast-forward speeds the world up for everyone, the host's game included. */
    public static boolean isFriendsCanFastForward() { return friendsCanFastForward; }
    /** Friends: a shared world loaded before the host is up waits, paused, and keeps trying to join. */
    public static boolean isWaitForHost() { return waitForHost; }
    /** Friends: when the host ends the session, your character is saved and you go back to the main menu. */
    public static boolean isEndWhenHostLeaves() { return endWhenHostLeaves; }
    /** Friends: when the host saves, your game saves too (your copy of the world and your character). */
    public static boolean isSaveWithHost() { return saveWithHost; }
    /** Friends: offer "Play on in this copy" when a copy is behind the host's world (off: only a fresh copy). */
    public static boolean isAllowOldCopy() { return allowOldCopy; }
    public static boolean isViewModSystems() { return viewModSystems; }
    public static boolean isViewSystemEffects() { return viewSystemEffects; }
    /**
     * The launcher's Host settings tab (a common file) over multisector.json: read again each time it's
     * needed, so a change there applies at once, game running or not.
     */
    public static void refreshHostSettings() {
        try {
            String t = Global.getSettings().readTextFileFromCommon(multisector.net.NetConfig.HOST_SETTINGS_FILE);
            if (t == null || t.trim().isEmpty()) return;
            JSONObject j = new JSONObject(t);
            if (j.has("shareStoryRewards")) shareStoryRewards = j.optBoolean("shareStoryRewards", shareStoryRewards);
            // Avoiding claimed systems isn't the launcher's to change: only multisector.json.
            String nb = j.optString("friendHomeworldNeighbours", "");
            if (nb.equals("emptyOnly") || nb.equals("emptyFirst") || nb.equals("allow")) friendHomeworldNeighbours = nb;
            org.json.JSONArray ex = j.optJSONArray("friendHomeworldExclude");
            if (ex != null) {
                friendHomeworldExclude.clear();
                for (int i = 0; i < ex.length(); i++) {
                    String id = ex.optString(i, "").trim().toLowerCase(java.util.Locale.ROOT);
                    if (!id.isEmpty()) friendHomeworldExclude.add(id);
                }
            }
        } catch (Exception e) {
            Global.getLogger(MultiSectorConfig.class).warn("[MultiSector] the launcher's host settings couldn't be read: " + e);
        }
    }

    /** The launcher's host settings again, at most every 10 seconds (the host's own game, while hosting). */
    public static void refreshHostSettingsSoon(long nanos) {
        if (nanos - hostSettingsReadAt < 10_000_000_000L && hostSettingsReadAt != 0) return;
        hostSettingsReadAt = nanos;
        refreshHostSettings();
    }

    /** Host: once a big story is finished, every other player may claim its final reward once (players window). */
    public static boolean isShareStoryRewards() { return shareStoryRewards; }

    /** One story for everyone: the flags the game's story quests run on are kept the same on every game (StoryFlags). */
    public static boolean isShareStoryProgress() { return shareStoryProgress; }

    /** Host: friends' own-faction homeworlds stay out of systems a faction claims (last resort only). */
    public static boolean isFriendHomeworldAvoidClaimed() { return friendHomeworldAvoidClaimed; }
    /** Host: "emptyOnly", "emptyFirst" or "allow" (systems with colonies, as Nexerelin's own default). */
    public static String getFriendHomeworldNeighbours() { return friendHomeworldNeighbours; }
    /** Host: planets (id or name, lower case) never given to a friend as a homeworld. */
    public static java.util.Set<String> getFriendHomeworldExclude() { return friendHomeworldExclude; }
    /** Host: after loading, the world waits until everyone who was playing at the last save has joined. */
    public static boolean isWaitForAllPlayers() { return waitForAllPlayers; }
    /** Planet surveys, explored ruins and similar one-off finds are shared by every player. */
    public static boolean isShareSurveys() { return shareSurveys; }
    /** Raids and bombardments on planets reach everyone's world. */
    public static boolean isShareRaids() { return shareRaids; }
    /** Faction bounties on star systems are the host's, on every player's world. */
    public static boolean isShareSystemBounties() { return shareSystemBounties; }
    public static boolean isShareBases() { return shareBases; }
    /** Sector memory keys of mods' event managers (BaseEventManager) that make things only on the host's game. */
    public static java.util.List<String> getHostOnlyEventManagers() { return hostOnlyEventManagers; }
    /** Person bounties are posted by the host's world only, and each friend's game shows the host's. */
    public static boolean isSharePersonBounties() { return sharePersonBounties; }
    /** A friend's contacts and learned blueprints in this world are kept in the host's save (WorldBound). */
    public static boolean isKeepWorldProgress() { return keepWorldProgress; }
    /** Friend: MultiSector's log lines (and any warnings or errors) go to the host, for finding bugs (LogShare). */
    public static boolean isShareLogWithHost() { return shareLogWithHost; }
    /** Relations between NPC factions (wars, peace, Nexerelin diplomacy) follow the host's world. */
    public static boolean isShareFactionRelations() { return shareFactionRelations; }
    /** Friend: Nexerelin's world decisions (invasions, diplomacy, expeditions...) are the host's while connected. */
    public static boolean isNexerelinFromHost() { return nexerelinFromHost; }
    /** Host: NPC factions leave a player's colonies and faction alone while that player is offline. */
    public static boolean isProtectOfflineColonies() { return protectOfflineColonies; }
    /** Your fleet keeps flying its course while the cargo, refit, character or map screen is open. */
    public static boolean isKeepMovingInMenus() { return keepMovingInMenus; }
    /** Owner: a friend can join a battle between NPC fleets in our world (it's held for them while they do). */
    public static boolean isJoinNpcBattles() { return joinNpcBattles; }
    public static int getHudHotkey() { return hudHotkey; }
    public static String getHudHotkeyName() { return hudHotkeyName; }
    /** topLeft, topRight, bottomLeft or bottomRight. */
    public static String getHudCorner() { return hudCorner; }
    /** Nudges the panel right by this many pixels. */
    public static float getHudOffsetX() { return hudOffsetX; }
    /** Nudges the panel down by this many pixels. */
    public static float getHudOffsetY() { return hudOffsetY; }
}
