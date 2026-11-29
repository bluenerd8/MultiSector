package multisector.sync;

import com.fs.starfarer.api.EveryFrameScript;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.RepLevel;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.util.WeightedRandomPicker;
import multisector.net.Session;
import multisector.nex.Nex;
import org.apache.log4j.Logger;

/**
 * Where a joining player's new character starts, as Nexerelin starts a new
 * game: at their faction's home (its spawn point, Avesta for the Association
 * and so on, if that faction still holds it in the host's world; else one of
 * its markets, the bigger the likelier). Their own faction starts at its
 * homeworld once the host has picked it ({@link Homeworld}): until then, and
 * for a free start, at a market that isn't hostile. Before, a new character
 * started wherever the host's fleet was in the save.
 */
public final class StartLocation {

    private static final Logger log = Global.getLogger(StartLocation.class);
    /** A friend's copy: move to the homeworld once it's founded. */
    static final String TO_HOMEWORLD_KEY = "$multisector_startAtHomeworld";

    private StartLocation() {
    }

    /** The new character's start: moves the fleet there once the dialog has closed. */
    public static void place(String factionId, boolean homeworld) {
        SectorEntityToken at = null;
        if (factionId != null && !Factions.PLAYER.equals(factionId)) {
            String id = Nex.spawnEntityId(factionId);
            SectorEntityToken home = id == null ? null : Global.getSector().getEntityById(id);
            if (home != null && home.getMarket() != null && factionId.equals(home.getMarket().getFactionId())) at = home;
            if (at == null) at = market(factionId);
        }
        // Own faction (until its homeworld) and the free start: an independent port, as neutral as it gets.
        if (at == null && (factionId == null || Factions.PLAYER.equals(factionId))) at = market(Factions.INDEPENDENT);
        if (at == null) at = market(null);
        if (homeworld) Global.getSector().getPersistentData().put(TO_HOMEWORLD_KEY, Boolean.TRUE);
        if (at != null) moveSoon(at, homeworld ? "until your homeworld is ready" : null);
    }

    /** Our homeworld was just founded: start there if this character was waiting for it. */
    static void homeworldFounded(SectorEntityToken planet) {
        if (Global.getSector().getPersistentData().remove(TO_HOMEWORLD_KEY) == null) return;
        moveSoon(planet, null);
    }

    /** A market of that faction (any faction if null) that isn't hostile to us, the bigger the likelier. */
    private static SectorEntityToken market(String factionId) {
        WeightedRandomPicker<SectorEntityToken> picker = new WeightedRandomPicker<SectorEntityToken>();
        for (MarketAPI m : Global.getSector().getEconomy().getMarketsCopy()) {
            if (factionId != null && !factionId.equals(m.getFactionId())) continue;
            if (m.isHidden() || m.isPlayerOwned() || m.getPrimaryEntity() == null || m.getContainingLocation() == null) continue;
            if (m.getContainingLocation().hasTag("do_not_respawn_player_in")) continue;
            if (ColonySync.isPlayersFaction(m.getFactionId()) || m.getMemoryWithoutUpdate().contains(ColonySync.OWNER)) continue;
            if (m.getFaction().isAtBest(Factions.PLAYER, RepLevel.INHOSPITABLE)) continue;
            picker.add(m.getPrimaryEntity(), m.getSize());
        }
        return picker.pick();
    }

    /** Moves the player fleet next to it as soon as no dialog or menu is open. */
    private static void moveSoon(final SectorEntityToken to, final String why) {
        Global.getSector().addTransientScript(new EveryFrameScript() {
            private boolean done;

            public boolean isDone() {
                return done;
            }

            public boolean runWhilePaused() {
                return true;
            }

            public void advance(float amount) {
                if (done) return;
                CampaignUIAPI ui = Global.getSector().getCampaignUI();
                CampaignFleetAPI fleet = Global.getSector().getPlayerFleet();
                if (ui == null || fleet == null || ui.isShowingDialog() || ui.isShowingMenu() || fleet.getBattle() != null) return;
                done = true;
                LocationAPI dest = to.getContainingLocation();
                if (dest == null) return;
                if (fleet.getContainingLocation() != dest) {
                    if (fleet.getContainingLocation() != null) fleet.getContainingLocation().removeEntity(fleet);
                    dest.addEntity(fleet);
                    Global.getSector().setCurrentLocation(dest);
                }
                fleet.setLocation(to.getLocation().x, to.getLocation().y);
                log.info("[MultiSector] new character starts at " + to.getName() + " in " + dest.getName());
                Session.get().notice("You start at " + to.getName() + " in " + dest.getName()
                        + (why == null ? "." : ", " + why + "."));
            }
        });
    }
}
