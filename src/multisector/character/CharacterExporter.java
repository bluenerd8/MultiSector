package multisector.character;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.ModSpecAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CargoStackAPI;
import com.fs.starfarer.api.campaign.SpecialItemData;
import com.fs.starfarer.api.characters.FullName;
import com.fs.starfarer.api.characters.MutableCharacterStatsAPI;
import com.fs.starfarer.api.characters.OfficerDataAPI;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.combat.ShipVariantAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Collection;
import java.util.List;

/**
 * Exports the current player character, fleet, officers and cargo to
 * saves/common/multisector_character.json.data, so it can be brought into
 * another world (a host's MultiSector world).
 *
 * Everything goes through the game's API, so modded ships, weapons, hullmods
 * and skills export like vanilla ones. Things tied to this world (colonies,
 * story progress) stay behind. Storage at ports goes with the fleet (written
 * at the same moment, so the two always match), and is put back only in the
 * same world, like standing and position.
 */
public final class CharacterExporter {

    public static final String EXPORT_FILE = "multisector_character.json";
    public static final int FORMAT = 1;

    private CharacterExporter() {
    }

    /**
     * Your character as it is in one shared world, saved by MultiSector
     * itself (every save, and when a session ends). Kept apart from the
     * export you make by hand, so playing together never overwrites it.
     */
    public static String worldFile(String seed) {
        StringBuilder b = new StringBuilder("multisector_world_");
        for (char c : (seed == null ? "" : seed).toCharArray()) {
            b.append(Character.isLetterOrDigit(c) || c == '-' ? c : '_');
        }
        return b.append(".json").toString();
    }

    /** Writes the export and returns a one-line summary for the player. */
    public static String export() throws Exception {
        return export(EXPORT_FILE);
    }

    /** Writes the export to that common file and returns a one-line summary for the player. */
    public static String export(String file) throws Exception {
        CampaignFleetAPI fleet = Global.getSector().getPlayerFleet();
        PersonAPI player = Global.getSector().getPlayerPerson();

        JSONObject root = new JSONObject();
        root.put("format", FORMAT);
        root.put("exportedAt", System.currentTimeMillis());
        root.put("gameVersion", Global.getSettings().getVersionString());
        root.put("sourceWorld", Global.getSector().getSeedString());
        root.put("characterId", ProfileApplier.characterId()); // which character this is, in the host's save
        JSONArray mods = new JSONArray();
        for (ModSpecAPI m : Global.getSettings().getModManager().getEnabledModsCopy()) mods.put(m.getId());
        root.put("mods", mods);

        JSONObject ch = person(player, Global.getSector().getPlayerStats());
        root.put("character", ch);
        root.put("credits", (long) fleet.getCargo().getCredits().get());
        float stipend = Stipend.current();
        if (stipend > 0f) root.put(Stipend.KEY, stipend); // our Galatia Academy stipend's days left
        JSONObject commission = Commission.current();
        if (commission != null) root.put(Commission.KEY, commission); // our commission, taken up again in this world
        JSONObject crisis = multisector.sync.Crises.current();
        if (crisis != null) root.put(multisector.sync.Crises.KEY, crisis); // our colony crisis meter, in this world
        root.put(Doctrine.KEY, Doctrine.current()); // our fleet doctrine and priority picks

        // Officers first, so ships can point at them by index.
        List<OfficerDataAPI> officers = fleet.getFleetData().getOfficersCopy();
        JSONArray officerArr = new JSONArray();
        for (OfficerDataAPI o : officers) officerArr.put(person(o.getPerson(), o.getPerson().getStats()));
        root.put("officers", officerArr);

        JSONArray ships = new JSONArray();
        for (FleetMemberAPI m : fleet.getFleetData().getMembersListCopy()) {
            if (m.isFighterWing()) continue;
            JSONObject s = ship(m);
            int officer = -1;
            for (int i = 0; i < officers.size(); i++) {
                if (officers.get(i).getPerson() == m.getCaptain()) officer = i;
            }
            s.put("officer", officer);
            // An AI core commanding a ship isn't one of the fleet's officers: it goes with its ship.
            PersonAPI c = m.getCaptain();
            if (officer < 0 && !m.isFlagship() && c != null && c.isAICore()) s.put("aiCaptain", person(c, c.getStats()));
            ships.put(s);
        }
        root.put("fleet", ships);
        root.put("cargo", cargo(fleet));
        // Where you were and how the factions see you: brought back only into this same world.
        if (fleet.getContainingLocation() != null) {
            root.put("where", new JSONObject()
                    .put("loc", fleet.getContainingLocation().isHyperspace() ? multisector.net.FleetState.HYPERSPACE
                            : fleet.getContainingLocation().getId())
                    .put("x", fleet.getLocation().x).put("y", fleet.getLocation().y));
        }
        JSONObject relations = new JSONObject();
        com.fs.starfarer.api.campaign.FactionAPI me = Global.getSector().getPlayerFaction();
        for (com.fs.starfarer.api.campaign.FactionAPI f : Global.getSector().getAllFactions()) {
            if (f == me || f.isPlayerFaction()) continue;
            relations.put(f.getId(), me.getRelationship(f.getId()));
        }
        root.put("relations", relations);
        // Storage, with the fleet. A copy whose storage still holds the host's things keeps the file's last one.
        JSONObject storage = multisector.sync.WorldBound.storageForExport();
        if (storage == null && !EXPORT_FILE.equals(file)) {
            try {
                String prev = Global.getSettings().readTextFileFromCommon(file);
                if (prev != null && !prev.trim().isEmpty()) storage = new JSONObject(prev).optJSONObject("storage");
            } catch (Exception ignored) {
                // no file yet, or unreadable: nothing to keep
            }
        }
        if (storage != null) root.put("storage", storage);

        String text = root.toString();
        if (text.length() > 1000000) {
            throw new IllegalStateException("the export is too big (" + text.length() / 1024 + " KB, the limit is 1 MB)");
        }
        Global.getSettings().writeTextFileToCommon(file, text);
        return player.getNameString() + ", level " + ch.getInt("level") + ", " + ships.length() + " ships, "
                + officerArr.length() + " officers, " + root.getLong("credits") + " credits";
    }

    private static JSONObject person(PersonAPI p, MutableCharacterStatsAPI stats) throws Exception {
        return ShipJson.person(p, stats);
    }

    private static JSONObject ship(FleetMemberAPI m) throws Exception {
        return ShipJson.ship(m);
    }

    private static JSONArray cargo(CampaignFleetAPI fleet) throws Exception {
        JSONArray out = new JSONArray();
        for (CargoStackAPI st : fleet.getCargo().getStacksCopy()) {
            if (st.isNull() || st.getSize() <= 0) continue;
            JSONObject o = new JSONObject();
            if (st.isCommodityStack()) {
                o.put("type", "commodity");
                o.put("id", st.getCommodityId());
            } else if (st.isWeaponStack() && st.getWeaponSpecIfWeapon() != null) {
                o.put("type", "weapon");
                o.put("id", st.getWeaponSpecIfWeapon().getWeaponId());
            } else if (st.isFighterWingStack() && st.getFighterWingSpecIfWing() != null) {
                o.put("type", "wing");
                o.put("id", st.getFighterWingSpecIfWing().getId());
            } else if (st.getHullModSpecIfHullMod() != null) {
                o.put("type", "hullmod");
                o.put("id", st.getHullModSpecIfHullMod().getId());
            } else if (st.isSpecialStack() && st.getSpecialDataIfSpecial() != null) {
                SpecialItemData d = st.getSpecialDataIfSpecial();
                o.put("type", "special");
                o.put("id", d.getId());
                o.put("data", d.getData() == null ? JSONObject.NULL : d.getData());
            } else {
                continue;
            }
            o.put("qty", st.getSize());
            out.put(o);
        }
        return out;
    }

    private static JSONArray array(Collection<String> c) {
        JSONArray a = new JSONArray();
        if (c != null) for (String s : c) a.put(s);
        return a;
    }
}
