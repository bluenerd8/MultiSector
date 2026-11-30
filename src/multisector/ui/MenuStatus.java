package multisector.ui;

import com.fs.starfarer.api.GameState;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.BaseEveryFrameCombatPlugin;
import com.fs.starfarer.api.combat.ViewportAPI;
import com.fs.starfarer.api.input.InputEventAPI;
import com.fs.starfarer.api.ui.LabelAPI;
import com.fs.starfarer.api.util.Misc;
import multisector.net.NetConfig;
import org.apache.log4j.Logger;
import org.json.JSONObject;
import org.lwjgl.input.Mouse;
import org.lwjgl.opengl.GL11;

import java.awt.Color;
import java.util.List;

/**
 * MultiSector on Starsector's main menu: a "Join the host's world" button,
 * and the launcher's progress under it, top right (LunaLib's buttons are top
 * left).
 *
 * <ul>
 * <li><b>Progress:</b> the launcher writes {@code {"kind","text","at"}} to a
 *     common file ({@link NetConfig#LAUNCHER_STATUS_FILE}): "wait" (refreshed
 *     every 10 s while it waits), "busy" (a download, every second), "ready"
 *     or "error". This reads it twice a second while the main menu is up. An
 *     old one goes ("ready" after 30 minutes, the others after 2); loading a
 *     world clears it. Nothing shows outside a MultiSector join.</li>
 * <li><b>The button</b> is live once the launcher has the host's world ready.
 *     The launcher has pointed the game's Continue at the download (Java
 *     preferences, read when Continue is used), so the button does what
 *     Continue does: it picks the main menu's own CONTINUE item. That works
 *     even when the game was on its main menu before the download finished,
 *     when the menu's own Continue may still name the old save.</li>
 * </ul>
 * Drawn and clicked by hand, as LunaLib's main menu buttons are: the main
 * menu's background battle runs the mod's combat plugins ({@code settings.json}).
 */
public final class MenuStatus extends BaseEveryFrameCombatPlugin {

    private static final Logger log = Global.getLogger(MenuStatus.class);
    private static final String FONT = "graphics/fonts/orbitron20aabold.fnt";
    private static final String SMALL_FONT = "graphics/fonts/insignia16a.fnt";
    private static final long FRESH_MS = 2L * 60L * 1000L;
    private static final long READY_MS = 30L * 60L * 1000L;
    private static final float BUTTON_W = 260f;
    private static final float BUTTON_H = 50f;
    private static final float TEXT_W = 520f;
    private static final float MARGIN = 10f;
    private static boolean fontsTried;

    private float sinceRead = 99f;
    private String kind = "";
    private String text = "";
    private LabelAPI buttonLabel, freshLabel, statusLabel;
    private String shownStatus = "";
    private boolean wasDown;
    private boolean clicked;
    /** The host the launcher last joined ("address" for its fresh-copy request), or "" if none. */
    private String joinAddress = "";
    private String joinName = "";
    /** When we last asked the launcher for a fresh copy (System.currentTimeMillis), or 0. */
    private long freshAskedAt;

    @Override
    public void advance(float amount, List<InputEventAPI> events) {
        if (Global.getCurrentState() != GameState.TITLE) return;
        sinceRead += amount;
        if (sinceRead >= 0.5f) {
            sinceRead = 0f;
            read();
        }
        boolean down = Mouse.isButtonDown(0);
        boolean press = down && !wasDown;
        wasDown = down;
        if (press && ready() && !clicked && over(buttonY())) {
            clicked = true; // once: the world is loading
            join();
        } else if (press && freshLive() && over(freshY())) {
            askFresh();
        }
    }

    /** "Get a fresh copy" can be asked for: we joined a host from the launcher, and it isn't busy getting one. */
    private boolean freshLive() {
        return !joinAddress.isEmpty() && !clicked && !"busy".equals(kind)
                && System.currentTimeMillis() - freshAskedAt > 15000L;
    }

    /**
     * Asks the MultiSector launcher for a fresh copy of the host's world, the way the game's F8 "Get a fresh
     * copy" does (a request file it checks every second). Its progress then shows here, and "Join the host's
     * world" lights up once it's ready.
     */
    private void askFresh() {
        try {
            Global.getSoundPlayer().playUISound("ui_button_pressed", 1f, 1f);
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

    /** The launcher's last join (its session file): whom a fresh copy comes from. */
    private void readSession() {
        try {
            String t = Global.getSettings().readTextFileFromCommon(NetConfig.SESSION_FILE);
            JSONObject s = t == null || t.trim().isEmpty() ? null : new JSONObject(t);
            if (s == null) {
                joinAddress = "";
                return;
            }
            boolean recent = System.currentTimeMillis() - s.optLong("createdAt", 0) < 24L * 60L * 60L * 1000L;
            if (!"join".equals(s.optString("mode")) || s.optString("host", "").isEmpty() || !recent) {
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

    private void read() {
        readSession();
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

    private boolean ready() {
        return "ready".equals(kind);
    }

    private static float buttonX() {
        return Global.getSettings().getScreenWidth() - BUTTON_W - MARGIN;
    }

    private static float buttonY() {
        return Global.getSettings().getScreenHeight() * 0.975f - BUTTON_H; // bottom edge, UI coordinates (up from the bottom)
    }

    private static float freshY() {
        return buttonY() - BUTTON_H - 6f;
    }

    private static boolean over(float y) {
        float scale = Global.getSettings().getScreenScaleMult();
        float mx = Mouse.getX() / scale;
        float my = Mouse.getY() / scale;
        float x = buttonX();
        return mx >= x && mx <= x + BUTTON_W && my >= y && my <= y + BUTTON_H;
    }

    /** What the main menu's Continue does, with the launcher's download as the save Continue names. */
    private void join() {
        try {
            Global.getSoundPlayer().playUISound("ui_button_pressed", 1f, 1f);
            Object state = com.fs.state.AppDriver.getInstance().getCurrentState();
            if (!(state instanceof com.fs.starfarer.title.TitleScreenState)) {
                clicked = false;
                return;
            }
            for (com.fs.starfarer.title.C.o.o item : com.fs.starfarer.title.C.o.o.values()) {
                if (!"CONTINUE".equals(item.name())) continue;
                log.info("[MultiSector] main menu: joining the host's world (Continue, pointed at the download)");
                ((com.fs.starfarer.title.TitleScreenState) state).menuItemSelected(item);
                return;
            }
            log.warn("[MultiSector] main menu: no Continue item in this game version; use Continue or Load");
            clicked = false;
        } catch (Throwable t) {
            log.warn("[MultiSector] main menu: couldn't start the host's world; use Continue or Load", t);
            clicked = false;
        }
    }

    @Override
    public void renderInUICoords(ViewportAPI viewport) {
        if (Global.getCurrentState() != GameState.TITLE || (kind.isEmpty() && joinAddress.isEmpty())) return;
        try {
            loadFonts();
            float x = buttonX(), y = buttonY();
            boolean live = ready() && !clicked;
            boolean hover = live && over(y);
            // The button: dark fill, a border that lights up under the mouse; dimmed until the world is ready.
            Color fill = Misc.getDarkPlayerColor().darker();
            Color border = hover ? Misc.getBrightPlayerColor() : live ? Misc.getBasePlayerColor() : Misc.getDarkPlayerColor();
            float alpha = live ? 1f : 0.45f;
            rect(x, y, BUTTON_W, BUTTON_H, fill, alpha * 0.9f, true);
            rect(x, y, BUTTON_W, BUTTON_H, border, alpha, false);
            if (buttonLabel == null) buttonLabel = Global.getSettings().createLabel("Join the host's world", FONT);
            buttonLabel.setColor(live ? Misc.getBrightPlayerColor() : Misc.getGrayColor());
            buttonLabel.autoSizeToWidth(BUTTON_W - 20f);
            buttonLabel.getPosition().setLocation(x + 10f, y + BUTTON_H - 14f);
            buttonLabel.render(alpha);

            // Under it: ask the launcher for a fresh copy (as F8's Get a fresh copy does in the game).
            boolean freshOn = freshLive();
            float fy = freshY();
            float falpha = freshOn ? 1f : 0.45f;
            Color fborder = freshOn && over(fy) ? Misc.getBrightPlayerColor() : freshOn ? Misc.getBasePlayerColor()
                    : Misc.getDarkPlayerColor();
            rect(x, fy, BUTTON_W, BUTTON_H, fill, falpha * 0.9f, true);
            rect(x, fy, BUTTON_W, BUTTON_H, fborder, falpha, false);
            if (freshLabel == null) freshLabel = Global.getSettings().createLabel("Get a fresh copy", FONT);
            freshLabel.setColor(freshOn ? Misc.getBrightPlayerColor() : Misc.getGrayColor());
            freshLabel.autoSizeToWidth(BUTTON_W - 20f);
            freshLabel.getPosition().setLocation(x + 10f, fy + BUTTON_H - 14f);
            freshLabel.render(falpha);
            y = fy;

            // Under it: what the launcher is doing.
            String line = clicked ? "Loading the host's world..." : !text.isEmpty() ? text
                    : "Get a fresh copy downloads the host's world as it is now (the launcher must be open).";
            if (statusLabel == null) statusLabel = Global.getSettings().createLabel(line, SMALL_FONT);
            if (!line.equals(shownStatus)) {
                statusLabel.setText(line);
                shownStatus = line;
            }
            statusLabel.setColor("error".equals(kind) ? new Color(255, 110, 90)
                    : ready() ? new Color(120, 230, 120) : kind.isEmpty() ? Misc.getGrayColor() : new Color(240, 210, 90));
            statusLabel.autoSizeToWidth(TEXT_W);
            statusLabel.getPosition().setLocation(Global.getSettings().getScreenWidth() - TEXT_W - MARGIN, y - 8f);
            statusLabel.render(1f);
        } catch (Throwable t) {
            kind = ""; // never let the main menu break over this
        }
    }

    private static void loadFonts() {
        if (fontsTried) return;
        fontsTried = true;
        for (String f : new String[]{FONT, SMALL_FONT}) {
            try {
                Global.getSettings().loadFont(f);
            } catch (Exception ignored) {
                // already loaded
            }
        }
    }

    private static void rect(float x, float y, float w, float h, Color c, float alpha, boolean filled) {
        GL11.glPushAttrib(GL11.GL_ALL_ATTRIB_BITS);
        GL11.glDisable(GL11.GL_TEXTURE_2D);
        GL11.glEnable(GL11.GL_BLEND);
        GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
        GL11.glColor4f(c.getRed() / 255f, c.getGreen() / 255f, c.getBlue() / 255f, alpha);
        GL11.glBegin(filled ? GL11.GL_QUADS : GL11.GL_LINE_LOOP);
        GL11.glVertex2f(x, y);
        GL11.glVertex2f(x + w, y);
        GL11.glVertex2f(x + w, y + h);
        GL11.glVertex2f(x, y + h);
        GL11.glEnd();
        GL11.glPopAttrib();
    }

    /** Joined (or hosting) a world: the launcher's last line is done with. */
    public static void clear() {
        try {
            Global.getSettings().writeTextFileToCommon(NetConfig.LAUNCHER_STATUS_FILE, "");
        } catch (Exception ignored) {
            // nothing to clear
        }
    }
}
