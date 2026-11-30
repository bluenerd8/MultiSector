package multisector.ui;

import com.fs.starfarer.api.GameState;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.BaseEveryFrameCombatPlugin;
import com.fs.starfarer.api.combat.ViewportAPI;
import com.fs.starfarer.api.input.InputEventAPI;
import com.fs.starfarer.api.ui.LabelAPI;
import multisector.net.NetConfig;
import org.json.JSONObject;

import java.awt.Color;
import java.util.List;

/**
 * The MultiSector launcher's progress, shown on Starsector's main menu: a
 * friend waiting there (for the host to load a save, or for a fresh copy)
 * sees what the launcher is doing without leaving the game.
 *
 * <p>The launcher writes {@code {"kind","text","at"}} to a common file
 * ({@link NetConfig#LAUNCHER_STATUS_FILE}): "wait" (refreshed every 10 s while
 * it waits), "busy" (a download, every second), "ready" (click Continue) or
 * "error" (it needs them). This reads it twice a second while the main menu
 * is up and draws one line at its top left: the main menu's battle runs the
 * mod's combat plugins ({@code settings.json}). An old line goes: "ready"
 * after 30 minutes, the others after 2. Joining a world clears it.
 */
public final class MenuStatus extends BaseEveryFrameCombatPlugin {

    private static final String FONT = "graphics/fonts/orbitron20aabold.fnt";
    private static final long FRESH_MS = 2L * 60L * 1000L;
    private static final long READY_MS = 30L * 60L * 1000L;
    private static boolean fontTried;

    private float sinceRead = 99f;
    private String text = "";
    private Color color = Color.WHITE;
    private LabelAPI label;
    private String shown = "";

    @Override
    public void advance(float amount, List<InputEventAPI> events) {
        if (Global.getCurrentState() != GameState.TITLE) return;
        sinceRead += amount;
        if (sinceRead < 0.5f) return;
        sinceRead = 0f;
        read();
    }

    private void read() {
        try {
            String t = Global.getSettings().readTextFileFromCommon(NetConfig.LAUNCHER_STATUS_FILE);
            if (t == null || t.trim().isEmpty()) {
                text = "";
                return;
            }
            JSONObject j = new JSONObject(t);
            String kind = j.optString("kind", "wait");
            long age = System.currentTimeMillis() - j.optLong("at", 0);
            if (age > ("ready".equals(kind) ? READY_MS : FRESH_MS) || age < -60000L) {
                text = "";
                return;
            }
            text = "MultiSector: " + j.optString("text", "");
            color = "error".equals(kind) ? new Color(255, 110, 90)
                    : "ready".equals(kind) ? new Color(120, 230, 120) : new Color(240, 210, 90);
        } catch (Exception e) {
            text = "";
        }
    }

    @Override
    public void renderInUICoords(ViewportAPI viewport) {
        if (Global.getCurrentState() != GameState.TITLE || text.isEmpty()) return;
        try {
            if (label == null) {
                if (!fontTried) {
                    fontTried = true;
                    try {
                        Global.getSettings().loadFont(FONT);
                    } catch (Exception ignored) {
                        // already loaded, or the label falls back
                    }
                }
                label = Global.getSettings().createLabel(text, FONT);
                shown = text;
            }
            if (!text.equals(shown)) {
                label.setText(text);
                shown = text;
            }
            label.setColor(color);
            label.autoSizeToWidth(Math.max(400f, Global.getSettings().getScreenWidth() - 80f));
            // UI coordinates run up from the bottom left: near the top left corner, clear of the title.
            label.getPosition().setLocation(40f, Global.getSettings().getScreenHeight() - 70f);
            label.render(1f);
        } catch (Exception e) {
            text = ""; // never let the main menu break over this
        }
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
