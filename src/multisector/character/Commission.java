package multisector.character;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.campaign.RepLevel;
import com.fs.starfarer.api.impl.campaign.intel.FactionCommissionIntel;
import com.fs.starfarer.api.util.Misc;
import org.apache.log4j.Logger;
import org.json.JSONObject;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A friend's own commission. The friend's copy of the host's world has the host's commission, which is ended
 * there ({@code HostLeftovers}); the friend's own travels with their character ({@code commission}: the faction,
 * and the standing changes it made, so resigning later undoes them as the game would) and is taken up again on
 * the copy each time the character is brought back into the same world.
 */
public final class Commission {

    private static final Logger log = Global.getLogger(Commission.class);
    static final String KEY = "commission";

    private static MethodHandle repChangesGetter;
    private static boolean noAccess;

    private Commission() {
    }

    /** Our commission now, or null if none. */
    static JSONObject current() {
        try {
            FactionCommissionIntel ci = Misc.getCommissionIntel();
            if (ci == null || ci.isEnded() || ci.isEnding() || ci.getFaction() == null) return null;
            JSONObject rep = new JSONObject();
            Map<String, FactionCommissionIntel.RepChangeData> m = repChanges(ci);
            if (m != null) {
                for (Map.Entry<String, FactionCommissionIntel.RepChangeData> e : m.entrySet()) {
                    if (e.getValue() != null) rep.put(e.getKey(), e.getValue().delta);
                }
            }
            return new JSONObject().put("faction", ci.getFaction().getId()).put("rep", rep);
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't read our commission for the character file", e);
            return null;
        }
    }

    /** The character's commission, brought back into the same world it was exported from. Returns a note or "". */
    static String startFrom(JSONObject export) {
        JSONObject c = export.optJSONObject(KEY);
        if (c == null) return "";
        String id = c.optString("faction", "");
        try {
            if (!Global.getSector().getSeedString().equals(export.optString("sourceWorld", ""))) return "";
            if (Misc.getCommissionIntel() != null) return ""; // already one (never two)
            FactionAPI f = Global.getSector().getFaction(id);
            if (f == null) {
                log.warn("[MultiSector] our commission's faction " + id + " isn't in this game (a missing mod?)");
                return "";
            }
            if (!f.getRelToPlayer().isAtWorst(RepLevel.NEUTRAL)) {
                log.info("[MultiSector] our commission with " + f.getDisplayName() + " not taken up: we're no longer welcome");
                return "";
            }
            FactionCommissionIntel ci = multisector.nex.Nex.newCommission(f);
            if (ci == null) ci = new FactionCommissionIntel(f);
            ci.missionAccepted();
            // What it changed, so ending it later undoes that (our standing itself came back with the character).
            Map<String, FactionCommissionIntel.RepChangeData> m = repChanges(ci);
            JSONObject rep = c.optJSONObject("rep");
            Iterator<?> it = rep == null || m == null ? null : rep.keys();
            while (it != null && it.hasNext()) {
                String other = (String) it.next();
                FactionAPI o = Global.getSector().getFaction(other);
                if (o == null) continue;
                FactionCommissionIntel.RepChangeData d = new FactionCommissionIntel.RepChangeData();
                d.faction = o;
                d.delta = (float) rep.optDouble(other, 0);
                m.put(other, d);
            }
            log.info("[MultiSector] our commission with " + f.getDisplayName() + " taken up again ("
                    + (m == null ? "?" : m.size()) + " standing changes it made)");
            return "your commission with " + f.getDisplayName() + " goes on";
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't take up our commission with " + id + " again", e);
            return "";
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, FactionCommissionIntel.RepChangeData> repChanges(FactionCommissionIntel ci) {
        if (noAccess) return null;
        try {
            if (repChangesGetter == null) {
                repChangesGetter = MethodHandles.privateLookupIn(FactionCommissionIntel.class, MethodHandles.lookup())
                        .findGetter(FactionCommissionIntel.class, "repChanges", LinkedHashMap.class);
            }
            return (Map<String, FactionCommissionIntel.RepChangeData>) repChangesGetter.invoke(ci);
        } catch (Throwable t) {
            noAccess = true;
            log.warn("[MultiSector] can't see a commission's standing changes; resigning won't undo them", t);
            return null;
        }
    }
}
