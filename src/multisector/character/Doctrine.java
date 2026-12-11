package multisector.character;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.campaign.FactionDoctrineAPI;
import org.apache.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collection;

/**
 * Our fleet doctrine (the Doctrine screen: fleet composition, quality, size, aggression, and the priority ships,
 * weapons, fighters and hullmods), kept in the character file. A friend's copy of the world starts with the host's
 * player faction, so without this their doctrine was the host's after every join.
 */
public final class Doctrine {

    private static final Logger log = Global.getLogger(Doctrine.class);
    public static final String KEY = "doctrine";

    private Doctrine() {
    }

    public static JSONObject current() throws Exception {
        FactionAPI pf = Global.getSector().getPlayerFaction();
        FactionDoctrineAPI d = pf.getDoctrine();
        JSONObject o = new JSONObject();
        o.put("warships", d.getWarships()).put("carriers", d.getCarriers()).put("phase", d.getPhaseShips());
        o.put("officerQuality", d.getOfficerQuality()).put("shipQuality", d.getShipQuality());
        o.put("numShips", d.getNumShips()).put("shipSize", d.getShipSize()).put("aggression", d.getAggression());
        o.put("autofitRandomize", d.getAutofitRandomizeProbability());
        o.put("ships", new JSONArray(pf.getPriorityShips()));
        o.put("weapons", new JSONArray(pf.getPriorityWeapons()));
        o.put("fighters", new JSONArray(pf.getPriorityFighters()));
        o.put("hullmods", new JSONArray(pf.getPriorityHullMods()));
        return o;
    }

    /** Ours again, from the character file (any world: a doctrine isn't tied to one). */
    public static void apply(JSONObject o) {
        if (o == null) return;
        try {
            FactionAPI pf = Global.getSector().getPlayerFaction();
            FactionDoctrineAPI d = pf.getDoctrine();
            d.setWarships(o.optInt("warships", d.getWarships()));
            d.setCarriers(o.optInt("carriers", d.getCarriers()));
            d.setPhaseShips(o.optInt("phase", d.getPhaseShips()));
            d.setOfficerQuality(o.optInt("officerQuality", d.getOfficerQuality()));
            d.setShipQuality(o.optInt("shipQuality", d.getShipQuality()));
            d.setNumShips(o.optInt("numShips", d.getNumShips()));
            d.setShipSize(o.optInt("shipSize", d.getShipSize()));
            d.setAggression(o.optInt("aggression", d.getAggression()));
            d.setAutofitRandomizeProbability((float) o.optDouble("autofitRandomize", d.getAutofitRandomizeProbability()));
            int n = 0;
            for (String id : new ArrayList<String>(pf.getPriorityShips())) pf.removePriorityShip(id);
            for (String id : ids(o, "ships")) if (hullExists(id)) { pf.addPriorityShip(id); n++; }
            for (String id : new ArrayList<String>(pf.getPriorityWeapons())) pf.removePriorityWeapon(id);
            for (String id : ids(o, "weapons")) if (ShipJson.exists("weapon", id)) { pf.addPriorityWeapon(id); n++; }
            for (String id : new ArrayList<String>(pf.getPriorityFighters())) pf.removePriorityFighter(id);
            for (String id : ids(o, "fighters")) if (ShipJson.exists("wing", id)) { pf.addPriorityFighter(id); n++; }
            for (String id : new ArrayList<String>(pf.getPriorityHullMods())) pf.removePriorityHullMod(id);
            for (String id : ids(o, "hullmods")) if (ShipJson.exists("hullmod", id)) { pf.addPriorityHullMod(id); n++; }
            log.info("[MultiSector] our fleet doctrine is back (" + n + " priority picks)");
        } catch (RuntimeException e) {
            log.warn("[MultiSector] couldn't put back our fleet doctrine", e);
        }
    }

    private static Collection<String> ids(JSONObject o, String key) {
        ArrayList<String> out = new ArrayList<String>();
        JSONArray a = o.optJSONArray(key);
        for (int i = 0; a != null && i < a.length(); i++) out.add(a.optString(i));
        return out;
    }

    private static boolean hullExists(String id) {
        try {
            return id != null && !id.isEmpty() && Global.getSettings().getHullSpec(id) != null;
        } catch (Throwable t) {
            return false;
        }
    }
}
