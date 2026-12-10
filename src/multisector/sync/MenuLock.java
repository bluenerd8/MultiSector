package multisector.sync;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.ui.ButtonAPI;
import multisector.net.Session;
import multisector.ui.UiWalk;
import org.apache.log4j.Logger;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The game's Esc menu in a friend's copy of the host's world: Save, Save As, Load Game and Save &amp; Exit are
 * greyed out. Only the host's save is the world; a friend's own save (or an older one loaded) is how a copy and a
 * character fall behind everyone. F5 still asks the host to save; Exit leaves without saving (the character is
 * kept, on this PC and in the host's save).
 *
 * <p>The menu is the game's own panel on the campaign screen (a class in {@code com.fs.starfarer.campaign.save},
 * no API for it). Its buttons are found by label in its UI tree ({@link UiWalk}) and disabled while it's up,
 * every frame, from {@link SessionGuard}'s script (which runs while the game is paused). Anything not found
 * (another game version) leaves the menu as it is, and the after-load checks still catch a load.
 */
final class MenuLock {

    private static final Logger log = Global.getLogger(MenuLock.class);
    private static final Set<String> SAVING = new HashSet<String>(Arrays.asList("Save", "Save As", "Save & Exit"));
    private static final Set<String> SAVING_AND_LOAD = new HashSet<String>(Arrays.asList("Save", "Save As", "Save & Exit", "Load Game"));
    private static final String MENU_PACKAGE = "com.fs.starfarer.campaign.save.";

    private static Object lockedMenu;
    private static boolean warnedMissing;

    private MenuLock() {
    }

    /** Every frame (paused too): while the Esc menu is up in a friend's copy, its save and load buttons are off. */
    static void advance(boolean friendsCopy) {
        CampaignUIAPI ui = Global.getSector().getCampaignUI();
        if (ui == null || !ui.isShowingMenu()) {
            lockedMenu = null;
            return;
        }
        if (!friendsCopy) return;
        try {
            Object state = com.fs.state.AppDriver.getInstance().getCurrentState();
            if (!(state instanceof com.fs.starfarer.campaign.CampaignState)) return;
            Object screen = ((com.fs.starfarer.campaign.CampaignState) state).getScreenPanel();
            Set<String> labels = multisector.ui.MultiSectorConfig.isAllowOldCopy() ? SAVING : SAVING_AND_LOAD;
            Object menu = null;
            List<ButtonAPI> found = new ArrayList<ButtonAPI>();
            for (Object child : UiWalk.children(screen)) {
                if (child == null || !child.getClass().getName().startsWith(MENU_PACKAGE)) continue;
                UiWalk.buttons(child, labels, found, null, 0);
                if (!found.isEmpty()) {
                    menu = child;
                    break;
                }
            }
            if (menu == null) {
                if (!warnedMissing) {
                    warnedMissing = true;
                    log.warn("[MultiSector] Esc menu: no Save/Load buttons found to turn off (another game version?)");
                }
                return;
            }
            for (ButtonAPI b : found) if (b.isEnabled()) b.setEnabled(false);
            if (menu != lockedMenu) {
                lockedMenu = menu;
                log.info("[MultiSector] Esc menu in a friend's copy: " + found.size() + " save/load buttons off");
                SessionGuard.exportCharacter("Esc menu"); // Exit doesn't save: our character is kept anyway
                Session.get().notice("Saving and loading are the host's: F5 asks the host to save the world. "
                        + "Exit leaves without saving; your character is kept.");
                String missions = MissionsKept.leaveWarning();
                if (!missions.isEmpty()) Session.get().notice(missions);
            }
        } catch (Throwable t) {
            if (!warnedMissing) {
                warnedMissing = true;
                log.warn("[MultiSector] Esc menu: couldn't turn off its save/load buttons", t);
            }
        }
    }
}
