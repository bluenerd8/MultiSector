package multisector.ui;

import com.fs.starfarer.api.ui.ButtonAPI;

import java.util.List;
import java.util.Set;

/**
 * The game's own screens have no API, but their panels are a tree of UI
 * components ({@code com.fs.starfarer.ui.interfacenew}, with public
 * {@code getChildrenCopy()}), and their buttons are {@link ButtonAPI}s in it.
 * Walked directly, never with java.lang.reflect: the game refuses to load mod
 * classes that use it ("File access and reflection are not allowed to scripts").
 */
public final class UiWalk {

    private UiWalk() {
    }

    /** The buttons under a panel (itself included), whose label is one of these. */
    public static void buttons(Object node, Set<String> labels, List<ButtonAPI> out, Object skip, int depth) {
        if (node == null || node == skip || depth > 10) return;
        if (node instanceof ButtonAPI) {
            ButtonAPI b = (ButtonAPI) node;
            String t = b.getText();
            if (t != null && labels.contains(t.trim()) && !out.contains(b)) out.add(b);
        }
        if (node instanceof com.fs.starfarer.ui.interfacenew) {
            for (Object c : ((com.fs.starfarer.ui.interfacenew) node).getChildrenCopy()) {
                buttons(c, labels, out, skip, depth + 1);
            }
        }
    }

    /** The panels directly on a screen panel. */
    public static List<?> children(Object panel) {
        if (panel instanceof com.fs.starfarer.ui.interfacenew) {
            return ((com.fs.starfarer.ui.interfacenew) panel).getChildrenCopy();
        }
        return java.util.Collections.emptyList();
    }
}
