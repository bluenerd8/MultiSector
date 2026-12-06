package multisector.sync;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.BaseCampaignEventListener;
import com.fs.starfarer.api.campaign.BattleAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.campaign.CampaignEventListener.FleetDespawnReason;
import com.fs.starfarer.api.util.Misc;
import multisector.net.Session;
import org.apache.log4j.Logger;
import org.json.JSONObject;

/**
 * A base destroyed on one player's game is destroyed on every game.
 *
 * <p>Pirate and Luddic Path bases (and mods' bases built the same way) end when their station fleet dies in a
 * battle: the base's market is removed and its bounty pays the player who was in the battle. That happened only
 * on the game where the battle was, so on everyone else's the base, its station and its bounty lived on.
 *
 * <p>Now the game where the station died says so ({@code "station"} world event, through the host to everyone).
 * Every other game removes that base's station the quiet way ({@link FleetDespawnReason#OTHER}): its intel ends
 * the base as "destroyed by someone else", with no payment there. The bounty is paid once, on the game where it
 * was won. Only hidden markets (bases): a colony's station is rebuilt by its own industry, and isn't touched.
 */
public final class StationKills extends BaseCampaignEventListener {

    private static final Logger log = Global.getLogger(StationKills.class);

    public StationKills() {
        super(false);
    }

    /** On our game: a base's station died in a battle we were in. Tell everyone. */
    @Override
    public void reportFleetDespawned(CampaignFleetAPI fleet, FleetDespawnReason reason, Object param) {
        try {
            if (fleet == null || !fleet.isStationMode() || reason != FleetDespawnReason.DESTROYED_BY_BATTLE) return;
            if (!(param instanceof BattleAPI) || !((BattleAPI) param).isPlayerInvolved()) return;
            Session s = Session.get();
            if (!s.isActive()) return;
            MarketAPI m = Misc.getStationMarket(fleet);
            if (m == null || !m.isHidden()) return;
            JSONObject j = new JSONObject().put("e", "world").put("w", "station").put("market", BaseSync.hostId(m))
                    .put("name", m.getName()).put("by", s.playerName(s.getMyId()));
            s.sendWorldEvent(j.toString());
            log.info("[MultiSector] we destroyed " + m.getName() + "'s station: telling everyone the base is gone");
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't tell the others about a destroyed station", e);
        }
    }

    static boolean handles(String w) {
        return "station".equals(w);
    }

    /** Another player destroyed a base: it ends here too, without paying us. */
    static void apply(JSONObject j) {
        String id = j.optString("market");
        MarketAPI m = BaseSync.localMarket(id); // the host's id: a base built here from the host's has its own
        if (m == null) {
            log.info("[MultiSector] " + j.optString("by") + " destroyed " + j.optString("name") + "; it's gone here already");
            say(j);
            return;
        }
        if (!m.isHidden()) return; // a colony's station: its own industry rebuilds it
        CampaignFleetAPI station = Misc.getStationFleet(m);
        if (station == null || !station.isAlive()) {
            // Gone here already (we were in that battle, or it died here some other way): the intel only says the
            // base was abandoned, so still say who did it.
            log.info("[MultiSector] " + j.optString("by") + " destroyed " + m.getName() + "; its station is gone here already");
            say(j);
            return;
        }
        SectorEntityToken entity = m.getPrimaryEntity();
        if (entity != null && entity == NpcSync.dialogTarget()) {
            WorldState.defer(j); // we're talking to it right now: once the dialog closes
            return;
        }
        MemoryAPI mem = station.getMemoryWithoutUpdate();
        mem.set("$multisector_destroyedElsewhere", j.optString("by"));
        station.despawn(FleetDespawnReason.OTHER, null);
        log.info("[MultiSector] " + j.optString("by") + " destroyed " + m.getName() + "'s station on their game: the base"
                + " (and any bounty on it) ends here too");
        say(j);
    }

    private static void say(JSONObject j) {
        Session.get().notice(j.optString("by") + " destroyed " + j.optString("name", "a base") + ". Its bounty went to them.");
    }
}
