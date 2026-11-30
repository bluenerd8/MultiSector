package multisector.ui;

import com.fs.starfarer.api.GameState;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.BaseCustomUIPanelPlugin;
import com.fs.starfarer.api.combat.BaseEveryFrameCombatPlugin;
import com.fs.starfarer.api.input.InputEventAPI;
import com.fs.starfarer.api.ui.ButtonAPI;
import com.fs.starfarer.api.ui.CustomPanelAPI;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import com.fs.starfarer.api.ui.UIPanelAPI;
import com.fs.starfarer.api.util.Misc;
import multisector.net.NetConfig;
import org.apache.log4j.Logger;
import org.json.JSONObject;

import java.awt.Color;
import java.util.List;

/**
 * MultiSector on Starsector's main menu, top right (LunaLib's buttons are top
 * left): "Join the host's world", "Get a fresh copy", and the launcher's
 * progress under them.
 *
 * <ul>
 * <li><b>Progress:</b> the launcher writes {@code {"kind","text","at"}} to a
 *     common file ({@link NetConfig#LAUNCHER_STATUS_FILE}): "wait", "busy",
 *     "ready" or "error". Read twice a second while the main menu is up; an
 *     old one goes ("ready" after 30 minutes, the others after 2); loading a
 *     world clears it.</li>
 * <li><b>Join the host's world</b>, live once the world is ready: the launcher
 *     has pointed the game's Continue at the download (Java preferences, read
 *     when Continue is used), and this picks the main menu's own CONTINUE.</li>
 * <li><b>Get a fresh copy</b> writes the same request as the game's F8 "Get a
 *     fresh copy" ({@link NetConfig#REJOIN_FILE}), with the launcher's last host.</li>
 * </ul>
 * A real game panel ({@code createCustom}) added to the screen: its buttons are
 * clicked through the UI's own input, as the main menu's are. (The first try
 * drew a button by hand and loaded from the main menu battle's update, which
 * crashed another mod's combat plugin, GraphicsLib, mid-frame.) Only during a
 * MultiSector join: the launcher's last session is a join from the last day,
 * or it has something to say.
 */
public final class MenuStatus extends BaseEveryFrameCombatPlugin {

    private static final Logger log = Global.getLogger(MenuStatus.class);
    private static final long FRESH_MS = 2L * 60L * 1000L;
    private static final long READY_MS = 30L * 60L * 1000L;
    private static final float W = 320f;
    private static final float H = 170f;

    private static UIPanelAPI attachedTo;
    private static CustomPanelAPI panel;
    private static TooltipMakerAPI content;
    private static String built = "";

    private static String kind = "";
    private static String text = "";
    private static String joinAddress = "";
    private static String joinName = "";
    private static boolean clicked;
    private static long freshAskedAt;
    private float sinceRead = 99f;

    @Override
    public void advance(float amount, List<InputEventAPI> events) {
        if (Global.getCurrentState() != GameState.TITLE) return;
        sinceRead += amount;
        if (sinceRead < 0.5f) return;
        sinceRead = 0f;
        try {
            readSession();
            readStatus();
            show();
        } catch (Throwable t) {
            log.warn("[MultiSector] main menu panel failed", t);
        }
    }

    // ================================================================ what to show

    private static void readStatus() {
        try {
            String t = Global.getSettings().readTextFileFromCommon(NetConfig.LAUNCHER_STATUS_FILE);
            if (t == null || t.trim().isEmpty()) {
                kind = "";
                text = "";
                return;
            }
            JSONObject j = new JSONObject(t);
            String k = j.optString("kind", "wait");
            long age = System.currentTimeMillis() - j.optLong("at", 0);
            if (age > ("ready".equals(k) ? READY_MS : FRESH_MS) || age < -60000L) {
                kind = "";
                text = "";
                return;
            }
            kind = k;
            text = j.optString("text", "");
        } catch (Exception e) {
            kind = "";
            text = "";
        }
    }

    /** The launcher's last join (its session file): whom a fresh copy comes from. */
    private static void readSession() {
        try {
            String t = Global.getSettings().readTextFileFromCommon(NetConfig.SESSION_FILE);
            JSONObject s = t == null || t.trim().isEmpty() ? null : new JSONObject(t);
            boolean recent = s != null && System.currentTimeMillis() - s.optLong("createdAt", 0) < 24L * 60L * 60L * 1000L;
            if (s == null || !"join".equals(s.optString("mode")) || s.optString("host", "").isEmpty() || !recent) {
                joinAddress = "";
                return;
            }
            int port = s.optInt("port", NetConfig.DEFAULT_PORT);
            joinAddress = s.optString("host") + (port != NetConfig.DEFAULT_PORT ? ":" + port : "");
            joinName = s.optString("name", "Player");
        } catch (Exception e) {
            joinAddress = "";
        }
    }

    private static boolean ready() {
        return "ready".equals(kind) && !clicked;
    }

    private static boolean freshLive() {
        return !joinAddress.isEmpty() && !clicked && !"busy".equals(kind)
                && System.currentTimeMillis() - freshAskedAt > 15000L;
    }

    // ================================================================ the panel

    private static void show() {
        UIPanelAPI screen = Global.getSettings().getScreenPanel();
        boolean wanted = !kind.isEmpty() || !joinAddress.isEmpty();
        if (screen == null) return;
        if (!wanted) {
            if (panel != null && attachedTo == screen) screen.removeComponent(panel);
            panel = null;
            attachedTo = null;
            built = "";
            return;
        }
        if (panel == null || attachedTo != screen) {
            // A new main menu (or our first look): a new panel on it.
            panel = Global.getSettings().createCustom(W, H, new Plugin());
            screen.addComponent(panel).inTR(10f, 10f);
            attachedTo = screen;
            content = null;
            built = "";
        }
        String line = clicked ? "Loading the host's world..." : !text.isEmpty() ? text
                : "Get a fresh copy downloads the host's world as it is now (keep the launcher open).";
        String sig = ready() + "|" + freshLive() + "|" + kind + "|" + line;
        if (sig.equals(built)) return;
        built = sig;
        if (content != null) panel.removeComponent(content);
        content = panel.createUIElement(W, H, false);
        content.addSectionHeading("MultiSector", com.fs.starfarer.api.ui.Alignment.MID, 0f);
        ButtonAPI join = content.addButton("Join the host's world", "join", W - 10f, 34f, 8f);
        join.setEnabled(ready());
        ButtonAPI fresh = content.addButton("Get a fresh copy", "fresh", W - 10f, 26f, 6f);
        fresh.setEnabled(freshLive());
        Color c = "error".equals(kind) ? new Color(255, 110, 90) : "ready".equals(kind) ? new Color(120, 230, 120)
                : kind.isEmpty() ? Misc.getGrayColor() : new Color(240, 210, 90);
        content.addPara(line, c, 8f);
        panel.addUIElement(content).inTL(0f, 0f);
    }

    /** The panel's buttons: clicked through the UI's own input, as the main menu's own are. */
    private static final class Plugin extends BaseCustomUIPanelPlugin {
        @Override
        public void buttonPressed(Object id) {
            if ("join".equals(id)) join();
            else if ("fresh".equals(id)) askFresh();
            built = ""; // redraw with the new state
        }
    }

    /** What the main menu's Continue does, with the launcher's download as the save Continue names. */
    private static void join() {
        if (!ready()) return;
        try {
            Object state = com.fs.state.AppDriver.getInstance().getCurrentState();
            if (!(state instanceof com.fs.starfarer.title.TitleScreenState)) return;
            for (com.fs.starfarer.title.C.o.o item : com.fs.starfarer.title.C.o.o.values()) {
                if (!"CONTINUE".equals(item.name())) continue;
                clicked = true;
                log.info("[MultiSector] main menu: joining the host's world (Continue, pointed at the download)");
                ((com.fs.starfarer.title.TitleScreenState) state).menuItemSelected(item);
                return;
            }
            log.warn("[MultiSector] main menu: no Continue item in this game version; use Continue or Load");
        } catch (Throwable t) {
            clicked = false;
            log.warn("[MultiSector] main menu: couldn't start the host's world; use Continue or Load", t);
        }
    }

    /** Asks the MultiSector launcher for a fresh copy of the host's world (as the game's F8 does). */
    private static void askFresh() {
        if (!freshLive()) return;
        try {
            Global.getSettings().writeTextFileToCommon(NetConfig.REJOIN_FILE, new JSONObject()
                    .put("address", joinAddress).put("name", joinName).put("wait", false)
                    .put("at", System.currentTimeMillis()).toString());
            freshAskedAt = System.currentTimeMillis();
            kind = "busy";
            text = "asked the launcher for a fresh copy of the host's world (keep it open)...";
            log.info("[MultiSector] main menu: asked the launcher for a fresh copy (" + joinAddress + ")");
        } catch (Exception e) {
            log.warn("[MultiSector] main menu: couldn't ask the launcher for a fresh copy", e);
        }
    }

    /** Joined (or hosting) a world: the launcher's last line is done with, and the panel goes with the menu. */
    public static void clear() {
        clicked = false;
        panel = null;
        attachedTo = null;
        built = "";
        try {
            Global.getSettings().writeTextFileToCommon(NetConfig.LAUNCHER_STATUS_FILE, "");
        } catch (Exception ignored) {
            // nothing to clear
        }
    }
}
