package multisector.character;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.CargoStackAPI;
import com.fs.starfarer.api.campaign.FleetDataAPI;
import com.fs.starfarer.api.characters.FullName;
import com.fs.starfarer.api.characters.FullName.Gender;
import com.fs.starfarer.api.characters.MutableCharacterStatsAPI;
import com.fs.starfarer.api.characters.OfficerDataAPI;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.characters.SkillSpecAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.fleet.FleetMemberType;
import com.fs.starfarer.api.impl.campaign.ids.Commodities;
import com.fs.starfarer.api.impl.campaign.ids.Personalities;
import com.fs.starfarer.api.impl.campaign.ids.Ranks;
import com.fs.starfarer.api.impl.campaign.ids.Skills;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Turns the host's character into the joining player's own, on the joiner's
 * copy of the host's save. The world (map, factions, markets) stays exactly
 * as the host has it; only the player character and their fleet change.
 *
 * Either the result of the game's own starting-options dialog (run by
 * {@link multisector.ui.StartOptionsDialog}) or a character exported from the
 * player's own save.
 */
public final class ProfileApplier {

    private static final String APPLIED_KEY = "multisector_profileAppliedFor";

    private ProfileApplier() {
    }

    /** True if this download already had a character chosen (the marker is saved in the save). */
    public static boolean isApplied(String downloadId) {
        Object done = Global.getSector().getPersistentData().get(APPLIED_KEY);
        return done != null && (downloadId == null || downloadId.isEmpty() || downloadId.equals(done));
    }

    /** Which download this copy's character was chosen for ("unknown" if it didn't say), or null if none yet. */
    public static String appliedFor() {
        Object done = Global.getSector().getPersistentData().get(APPLIED_KEY);
        return done == null ? null : done.toString();
    }

    private static void markApplied(String downloadId) {
        // The copy's recovery offers were the host's character's, not ours.
        multisector.sync.JointBattle.dropOffers();
        // So were its income report, commission, deals, production orders and agents.
        multisector.sync.HostLeftovers.clear();
        Global.getSector().getPersistentData().put(APPLIED_KEY,
                downloadId == null || downloadId.isEmpty() ? "unknown" : downloadId);
    }

    /** The exported character (F8, Export character), or null if there's none. */
    public static JSONObject readExport() {
        try {
            String text = Global.getSettings().readTextFileFromCommon(CharacterExporter.EXPORT_FILE);
            return text == null || text.trim().isEmpty() ? null : new JSONObject(text);
        } catch (Exception e) {
            return null;
        }
    }

    /** Your character from your last session in this world (saved by MultiSector), or null. */
    public static JSONObject readWorldExport() {
        try {
            String text = Global.getSettings().readTextFileFromCommon(
                    CharacterExporter.worldFile(Global.getSector().getSeedString()));
            return text == null || text.trim().isEmpty() ? null : new JSONObject(text);
        } catch (Exception e) {
            return null;
        }
    }

    // ================================================================ import

    /** Brings in the exported character, optionally renamed. Returns a message for the player. */
    public static String applyImport(JSONObject export, String name, String downloadId) throws Exception {
        String msg = new CharacterImporter().apply(export, name);
        setCharacterId(export.optString("characterId", "")); // the same character, wherever it's brought in
        markApplied(downloadId);
        CharacterImporter.putBackRelations(export); // ending the host's commission moved our standing
        Stipend.startFrom(export); // our own stipend, if it has time left (the host's was just taken out)
        String commission = Commission.startFrom(export); // and our own commission (the host's was ended)
        multisector.sync.Crises.startFrom(export); // our colony crisis meter (the host's was taken out)
        if (!commission.isEmpty()) msg += " " + Character.toUpperCase(commission.charAt(0)) + commission.substring(1) + ".";
        return msg;
    }

    /**
     * The name to join a session with from this copy. Once a character is chosen here, it's that character's
     * name (as the character chooser joins with), so every way back in (reloading this copy, the F8 window,
     * reconnecting) is the same player to the host: colonies, contacts and blueprints are kept under it.
     * Before a character is chosen, {@code fallback} (the launcher's name).
     */
    public static String sessionName(String fallback) {
        if (appliedFor() == null) return fallback;
        PersonAPI p = Global.getSector().getPlayerPerson();
        String n = p == null || p.getName() == null ? "" : p.getName().getFullName();
        n = n == null ? "" : n.trim().replaceAll("\\s+", " ");
        return n.isEmpty() ? fallback : n;
    }

    // ================================================================ which character

    private static final String CHARACTER_ID_KEY = "multisector_characterId";

    /**
     * This copy's player character's own id: made once when the character is made, carried in every export,
     * and kept with it in the host's save. It's how a character is told apart from the others there (not by
     * the player's name, which anyone can change).
     */
    public static String characterId() {
        Object o = Global.getSector().getPersistentData().get(CHARACTER_ID_KEY);
        if (o instanceof String && !((String) o).isEmpty()) return (String) o;
        return setCharacterId("");
    }

    /** Sets it (a new one if empty) and returns it. */
    static String setCharacterId(String id) {
        if (id == null || id.isEmpty()) id = java.util.UUID.randomUUID().toString();
        Global.getSector().getPersistentData().put(CHARACTER_ID_KEY, id);
        return id;
    }

    // ========================================================= new character

    /** Which kind of start the player picked, read from the dialog's memory flags. */
    public static final class StartFlags {
        public boolean explorer;
        public boolean merc;
        public boolean spacer;
        public boolean addOfficer;
        /** Officers a mod's start comes with (Nexerelin's Lieutenant and Commander), or 0. */
        public int officers;
        /** Nexerelin's own-faction start: a homeworld colony once connected (multisector.sync.Homeworld). */
        public boolean homeworld;
    }

    /**
     * Builds a fresh captain and fleet from the game's starting-options dialog.
     * Mirrors what a real new game does for your fleet and cargo, but none of
     * the world changes (tutorial missions, contacts, reputation).
     */
    public static String applyCreation(JoinCreationData data, String name, Gender gender, String portrait,
                                       StartFlags flags, String downloadId) throws Exception {
        PersonAPI person = Global.getSector().getPlayerPerson();
        String n = name == null || name.trim().isEmpty() ? "Captain" : name.trim();
        int space = n.indexOf(' ');
        person.setName(new FullName(space > 0 ? n.substring(0, space) : n,
                space > 0 ? n.substring(space + 1).trim() : "", gender));
        person.setGender(gender);
        if (portrait != null && !portrait.isEmpty()) person.setPortraitSprite(portrait);

        // A fresh captain at the chosen start's level (1, or Nexerelin's Lieutenant 3 and Commander 6), with the
        // skills, skill points and story points it grants. The game levels the start's character up as XP is added.
        MutableCharacterStatsAPI stats = Global.getSector().getPlayerStats();
        MutableCharacterStatsAPI chosen = data.getPerson().getStats();
        stats.resetSkills();
        stats.setLevel(Math.max(1, chosen.getLevel()));
        stats.setXP(Math.max(0, chosen.getXP()));
        stats.setPoints(0);
        stats.setStoryPoints(Math.max(0, chosen.getStoryPoints()));
        for (MutableCharacterStatsAPI.SkillLevelAPI s : chosen.getSkillsCopy()) {
            SkillSpecAPI spec = s.getSkill();
            if (spec == null || s.getLevel() <= 0) continue;
            if (spec.isAptitudeEffect()) stats.setAptitudeLevel(spec.getId(), s.getLevel());
            else stats.setSkillLevel(spec.getId(), s.getLevel());
        }
        if (chosen.getPoints() > 0) stats.addPoints(chosen.getPoints());
        stats.refreshCharacterStatsEffects();

        // Fleet
        CampaignFleetAPI fleet = Global.getSector().getPlayerFleet();
        FleetDataAPI fd = fleet.getFleetData();
        for (FleetMemberAPI m : fd.getMembersListCopy()) fd.removeFleetMember(m);
        for (OfficerDataAPI o : fd.getOfficersCopy()) fd.removeOfficer(o.getPerson());
        FleetMemberAPI flagship = null;
        for (JoinCreationData.Ship s : data.ships()) {
            if (s.type != FleetMemberType.SHIP) continue; // fighter wings aren't fleet members anymore
            FleetMemberAPI m;
            try {
                m = fd.addFleetMember(s.specId);
            } catch (Exception e) {
                m = null;
            }
            if (m == null) continue;
            m.setShipName(Global.getSector().getPlayerFaction().pickRandomShipName());
            if (flagship == null) {
                flagship = m;
                m.setCaptain(Global.getSector().getPlayerPerson());
                fd.setFlagship(m);
            }
        }
        if (flagship == null) throw new IllegalStateException("the chosen start gave no ships");

        // Cargo: what the start granted (credits, items), then the game's standard top-up.
        CargoAPI cargo = fleet.getCargo();
        cargo.clear();
        cargo.initPartialsIfNeeded();
        CargoAPI granted = data.getStartingCargo();
        cargo.getCredits().set(granted.getCredits().get());
        for (CargoStackAPI st : granted.getStacksCopy()) {
            if (!st.isNull() && st.getSize() > 0) cargo.addItems(st.getType(), st.getData(), st.getSize());
        }
        topUp(fleet, cargo, flags);

        // Officers the start comes with: on ships other than the flagship while there are any, then waiting.
        int officers = Math.max(flags.addOfficer ? 1 : 0, flags.officers);
        List<FleetMemberAPI> free = new ArrayList<FleetMemberAPI>();
        for (FleetMemberAPI m : fd.getMembersListCopy()) if (m != flagship) free.add(m);
        for (int i = 0; i < officers; i++) {
            PersonAPI officer = Global.getSector().getPlayerFaction().createRandomPerson(new Random());
            officer.getStats().setSkillLevel(Skills.HELMSMANSHIP, 1);
            officer.setRankId(Ranks.SPACE_LIEUTENANT);
            officer.setPostId(Ranks.POST_OFFICER);
            officer.setPersonality(Personalities.STEADY);
            officer.getStats().refreshCharacterStatsEffects();
            fd.addOfficer(officer);
            if (i < free.size()) free.get(i).setCaptain(officer);
        }
        for (FleetMemberAPI m : fd.getMembersListCopy()) m.getRepairTracker().setCR(m.getRepairTracker().getMaxCR());
        fd.setSyncNeeded();
        fd.syncIfNeeded();

        setCharacterId(""); // a new character: its own id
        markApplied(downloadId);
        // The game starts the Galatia Academy stipend as the tutorial is skipped (not for a Spacer, or a
        // Nexerelin start, which skips that step). The host's was just taken out of this copy; this one is ours.
        if (!flags.spacer && !multisector.nex.Nex.enabled()) Stipend.startNew();
        if (flags.homeworld) multisector.sync.Homeworld.want();
        int ships = fd.getMembersListCopy().size();
        Global.getLogger(ProfileApplier.class).info("[MultiSector] new character \"" + n + "\": level " + stats.getLevel()
                + ", " + ships + " ships, " + officers + " officers, " + (int) cargo.getCredits().get() + " credits");
        return "you're now " + n + ", with " + ships + (ships == 1 ? " ship." : " ships.");
    }

    /**
     * The supplies, fuel, crew and machinery a real new game adds once you've
     * picked your ships (NGCAddStandardStartingScript, as if skipping the
     * tutorial), without its world changes.
     */
    private static void topUp(CampaignFleetAPI fleet, CargoAPI cargo, StartFlags f) {
        int crew = 0;
        for (FleetMemberAPI m : fleet.getFleetData().getMembersListCopy()) {
            crew += Math.ceil(m.getMinCrew() + (m.getMaxCrew() - m.getMinCrew()) * 0.5f);
        }
        cargo.addCrew(crew);
        cargo.addSupplies(10);
        cargo.addCommodity(Commodities.HEAVY_MACHINERY, 10);
        cargo.addFuel(cargo.getMaxFuel() * 0.5f);
        if (f.explorer) {
            cargo.addCommodity(Commodities.HEAVY_MACHINERY, 50);
            cargo.addSupplies(150);
            cargo.removeFuel(cargo.getMaxFuel() * 0.2f);
        } else if (f.merc) {
            cargo.addSupplies(100);
            cargo.removeFuel(cargo.getMaxFuel() * 0.2f);
        }

        if (f.spacer) {
            cargo.clear();
            cargo.addCrew(2);
            cargo.addSupplies(15);
            cargo.addFuel(cargo.getMaxFuel());
            return;
        }
        float free = cargo.getSpaceLeft();
        float machinery = Math.min(free, 15);
        if (machinery > 0) {
            cargo.addCommodity(Commodities.HEAVY_MACHINERY, machinery);
            free -= machinery;
        }
        float supplies = Math.min(free, 70);
        if (supplies > 0) cargo.addSupplies(supplies);
        float fuel = Math.min(cargo.getFreeFuelSpace() - 10f, 70);
        if (fuel > 0) cargo.addFuel(fuel);
        float addCrew = Math.min(cargo.getFreeCrewSpace() - 10, 100f);
        if (addCrew > 0) cargo.addCrew((int) addCrew);
    }
}
