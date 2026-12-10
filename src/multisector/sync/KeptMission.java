package multisector.sync;

import com.fs.starfarer.api.EveryFrameScript;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.BattleAPI;
import com.fs.starfarer.api.campaign.CampaignEventListener.FleetDespawnReason;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.FleetAssignment;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.PlayerMarketTransaction;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin.ListInfoMode;
import com.fs.starfarer.api.campaign.econ.CommoditySpecAPI;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.campaign.listeners.ColonyInteractionListener;
import com.fs.starfarer.api.campaign.listeners.FleetEventListener;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.impl.campaign.ids.MemFlags;
import com.fs.starfarer.api.impl.campaign.ids.Tags;
import com.fs.starfarer.api.impl.campaign.intel.BaseIntelPlugin;
import com.fs.starfarer.api.ui.SectorMapAPI;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import com.fs.starfarer.api.util.Misc;
import multisector.net.Session;
import org.apache.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONObject;

import java.awt.Color;
import java.util.Set;

/**
 * A friend's delivery or bounty, brought back after a rejoin ({@link MissionsKept}).
 * The game's own mission lives only in the copy it was taken in; this stands
 * in for it with the same terms, on the friend's own game only.
 * <ul>
 * <li><b>Delivery</b> (a bar delivery, a procurement, a smuggling run): when
 *     they open the destination's market with the goods in their cargo, the
 *     goods are taken and the reward paid. It runs out at the deadline the
 *     mission had left.</li>
 * <li><b>Bounty</b> (a contact's custom bounty): the target fleet is made
 *     again, exactly (ships, loadouts, captains, damage), with its id, where
 *     it was. Beating it (its target no longer commands the flagship) pays
 *     the reward. It runs out at the deadline, and the fleet goes.</li>
 * </ul>
 */
public final class KeptMission extends BaseIntelPlugin implements EveryFrameScript, ColonyInteractionListener, FleetEventListener {

    private static final Logger log = Global.getLogger(KeptMission.class);

    static final String DELIVER = "deliver", BOUNTY = "bounty";

    private final String kind;
    private final String uid;
    private final String title;
    private final int reward;
    private final double by; // deadline, in days since the epoch (MissionsKept.today)
    private final String contact;
    // delivery
    private final String commodity;
    private final int quantity;
    private final String market;
    // bounty
    private final String fleetId;
    private final String targetId;
    private final String targetName;
    private final String fac;
    private final String loc;
    private JSONObject fleetJson; // as recorded, then as it came out of each fight it survived
    private CampaignFleetAPI fleet;
    private float x, y;
    private boolean finished;

    KeptMission(JSONObject j) {
        kind = j.optString("kind");
        uid = j.optString("uid");
        title = j.optString("title", BOUNTY.equals(kind) ? "Bounty" : "Delivery");
        reward = j.optInt("reward");
        by = MissionsKept.deadline(j, 30);
        contact = j.optString("contact", "");
        commodity = j.optString("commodity", "");
        quantity = j.optInt("quantity");
        market = j.optString("market", "");
        fleetId = j.optString("fleetId", "");
        targetId = j.optString("targetId", "");
        targetName = j.optString("targetName", "");
        fac = j.optString("fac", "");
        loc = j.optString("loc", "");
        x = (float) j.optDouble("x", 0);
        y = (float) j.optDouble("y", 0);
        fleetJson = j.optJSONObject("fleet");
    }

    static boolean valid(JSONObject j) {
        String k = j.optString("kind");
        if (j.optString("uid").isEmpty() || MissionsKept.deadline(j, 0) - MissionsKept.today() <= 0) return false;
        if (DELIVER.equals(k)) {
            return j.optInt("quantity") > 0 && Global.getSettings().getCommoditySpec(j.optString("commodity")) != null
                    && Global.getSector().getEconomy().getMarket(j.optString("market")) != null;
        }
        if (BOUNTY.equals(k)) {
            JSONObject f = j.optJSONObject("fleet");
            return f != null && f.optJSONArray("ships") != null && f.optJSONArray("ships").length() > 0
                    && Global.getSector().getFaction(j.optString("fac")) != null
                    && FleetSync.findLocation(j.optString("loc")) != null;
        }
        return false;
    }

    /** Puts it in this copy. Returns false (and adds nothing) if it can't be. */
    boolean start() throws Exception {
        if (BOUNTY.equals(kind) && !spawn()) return false;
        Global.getSector().getIntelManager().addIntel(this, true);
        Global.getSector().addScript(this);
        if (DELIVER.equals(kind)) Global.getSector().getListenerManager().addListener(this);
        return true;
    }

    String uid() {
        return uid;
    }

    private float daysToGo() {
        return (float) (by - MissionsKept.today());
    }

    JSONObject toJson() throws Exception {
        JSONObject j = new JSONObject().put("kind", kind).put("uid", uid).put("title", title).put("reward", reward)
                .put("by", by).put("contact", contact).put("kept", true);
        if (DELIVER.equals(kind)) {
            j.put("commodity", commodity).put("quantity", quantity).put("market", market);
        } else {
            // Where it was put, and its ships as of its last fight: steady, so the record isn't sent again for nothing.
            j.put("loc", loc).put("x", Math.round(x)).put("y", Math.round(y));
            j.put("fleetId", fleetId).put("targetId", targetId).put("targetName", targetName).put("fac", fac).put("fleet", fleetJson);
        }
        return j;
    }

    // ---------------------------------------------------------------- bounty

    private boolean spawn() throws Exception {
        LocationAPI where = FleetSync.findLocation(loc);
        if (where == null) return false;
        String name = fleetJson.optString("name", targetName.isEmpty() ? "Bounty target" : targetName + "'s Fleet");
        CampaignFleetAPI f = Global.getFactory().createEmptyFleet(fac, name, true);
        if (!fleetId.isEmpty()) f.setId(fleetId);
        FleetMemberAPI flag = FleetLocks.fillExact(f, fleetJson.getJSONArray("ships"), null);
        if (flag == null) return false;
        if (flag.getCaptain() != null && !flag.getCaptain().isDefault()) f.setCommander(flag.getCaptain());
        f.setName(name);
        Misc.makeImportant(f, "multisector_keptBounty", Math.max(1f, daysToGo()) + 20f);
        f.getMemoryWithoutUpdate().set(MemFlags.FLEET_IGNORES_OTHER_FLEETS, true); // as the game's: only the player
        where.addEntity(f);
        f.setLocation(x, y);
        SectorEntityToken spot = where.createToken(x, y);
        f.getAI().addAssignment(FleetAssignment.ORBIT_AGGRESSIVE, spot, 1000000f, null);
        f.addEventListener(this);
        fleet = f;
        log.info("[MultiSector] kept bounty " + uid + ": its target fleet is back (" + f.getFleetData().getNumMembers()
                + " ships, " + where.getName() + ")");
        return true;
    }

    private boolean targetStillCommands(CampaignFleetAPI f) {
        if (targetId.isEmpty()) return f.getFlagship() != null;
        return f.getFlagship() != null && f.getFlagship().getCaptain() != null
                && targetId.equals(f.getFlagship().getCaptain().getId());
    }

    @Override
    public void reportBattleOccurred(CampaignFleetAPI f, CampaignFleetAPI primaryWinner, BattleAPI battle) {
        if (finished || f == null || f != fleet || !battle.isInvolved(f)) return;
        CampaignFleetAPI player = Global.getSector().getPlayerFleet();
        float dist = player == null ? Float.MAX_VALUE : Misc.getDistance(f, player);
        boolean ours = battle.isPlayerInvolved() || (f.isInCurrentLocation() && dist < 2000f); // joint battles too
        if (battle.onPlayerSide(f)) return;
        if (targetStillCommands(f)) {
            fleetJson = FleetLocks.exactCopy(f); // it got away: kept as it is now, losses and damage
            return;
        }
        if (!ours) {
            finish(false, "Someone else got the target of your bounty (" + title + ").");
            return;
        }
        if (player != null) player.getCargo().getCredits().add(reward);
        finish(true, "Bounty complete (" + title + "): " + Misc.getDGSCredits(reward) + " paid.");
    }

    @Override
    public void reportFleetDespawnedToListener(CampaignFleetAPI f, FleetDespawnReason reason, Object param) {
        if (finished || f != fleet) return;
        if (reason == FleetDespawnReason.DESTROYED_BY_BATTLE) return; // the battle report decides
        finish(false, "The target of your bounty (" + title + ") is gone.");
    }

    // ---------------------------------------------------------------- delivery

    @Override
    public void reportPlayerOpenedMarket(MarketAPI m) {
        if (finished || m == null || !DELIVER.equals(kind) || !market.equals(m.getId())) return;
        CargoAPI cargo = Global.getSector().getPlayerFleet().getCargo();
        float have = cargo.getCommodityQuantity(commodity);
        if (have < quantity) {
            say("Your delivery to " + m.getName() + " needs " + quantity + " " + name() + "; you have "
                    + (int) have + ".");
            return;
        }
        cargo.removeCommodity(commodity, quantity);
        cargo.getCredits().add(reward);
        finish(true, "Delivered " + quantity + " " + name() + " to " + m.getName() + ": " + Misc.getDGSCredits(reward) + " paid.");
    }

    @Override
    public void reportPlayerClosedMarket(MarketAPI m) {
    }

    @Override
    public void reportPlayerOpenedMarketAndCargoUpdated(MarketAPI m) {
    }

    @Override
    public void reportPlayerMarketTransaction(PlayerMarketTransaction t) {
    }

    private String name() {
        CommoditySpecAPI s = Global.getSettings().getCommoditySpec(commodity);
        return s == null ? commodity : s.getLowerCaseName();
    }

    private String marketName() {
        MarketAPI m = Global.getSector().getEconomy().getMarket(market);
        return m == null ? market : m.getName();
    }

    // ---------------------------------------------------------------- both

    @Override
    protected void advanceImpl(float amount) {
        if (finished) return;
        if (daysToGo() <= 0) {
            CampaignFleetAPI f = fleet;
            finish(false, (BOUNTY.equals(kind) ? "Your bounty (" : "Your delivery (") + title + ") ran out of time."); // first, so the despawn below isn't taken for the target being gone
            if (f != null && f.isAlive()) f.despawn(FleetDespawnReason.PLAYER_FAR_AWAY, null);
        }
    }

    private void finish(boolean done, String text) {
        if (finished) return;
        finished = true;
        if (DELIVER.equals(kind)) Global.getSector().getListenerManager().removeListener(this);
        if (fleet != null) {
            fleet.removeEventListener(this);
            Misc.makeUnimportant(fleet, "multisector_keptBounty");
        }
        say(text);
        log.info("[MultiSector] kept " + kind + " " + uid + " " + (done ? "completed" : "ended") + ": " + text);
        endAfterDelay();
    }

    @Override
    public boolean isDone() {
        return isEnded();
    }

    @Override
    public boolean runWhilePaused() {
        return false;
    }

    private static void say(String text) {
        try {
            Session.get().notice(text);
        } catch (RuntimeException e) {
            log.info("[MultiSector] " + text);
        }
    }

    // ---------------------------------------------------------------- intel screen

    @Override
    protected String getName() {
        return title + (isEnding() || isEnded() ? " - Ended" : "");
    }

    @Override
    protected void addBulletPoints(TooltipMakerAPI info, ListInfoMode mode, boolean isUpdate, Color tc, float initPad) {
        Color h = Misc.getHighlightColor();
        if (DELIVER.equals(kind)) {
            info.addPara("Deliver %s to %s", initPad, tc, h, quantity + " " + name(), marketName());
        } else {
            info.addPara("Target: %s", initPad, tc, h, targetName.isEmpty() ? "the fleet" : targetName);
        }
        info.addPara("%s reward", 0f, tc, h, Misc.getDGSCredits(reward));
        if (!finished) info.addPara("%s days left", 0f, tc, h, "" + Math.max(0, Math.round(daysToGo())));
    }

    @Override
    public void createSmallDescription(TooltipMakerAPI info, float width, float height) {
        float opad = 10f;
        String who = contact.isEmpty() ? "" : " for " + contact;
        if (DELIVER.equals(kind)) {
            info.addPara("Deliver " + quantity + " " + name() + " to " + marketName() + who
                    + ". Open its market with the goods in your cargo to complete it.", opad);
        } else {
            info.addPara("Defeat " + (targetName.isEmpty() ? "the target's fleet" : targetName + "'s fleet") + who
                    + ", last seen in " + (FleetSync.findLocation(loc) == null ? "?" : FleetSync.findLocation(loc).getName()) + ".", opad);
        }
        addBulletPoints(info, ListInfoMode.IN_DESC);
        info.addPara("Kept from before you rejoined: the game's own mission lives only in the copy it was taken in, "
                + "so MultiSector keeps its terms here.", Misc.getGrayColor(), opad);
    }

    @Override
    public SectorEntityToken getMapLocation(SectorMapAPI map) {
        if (fleet != null && fleet.isAlive()) return fleet;
        if (DELIVER.equals(kind)) {
            MarketAPI m = Global.getSector().getEconomy().getMarket(market);
            return m == null ? null : m.getPrimaryEntity();
        }
        return null;
    }

    @Override
    public String getIcon() {
        if (DELIVER.equals(kind)) {
            CommoditySpecAPI s = Global.getSettings().getCommoditySpec(commodity);
            if (s != null) return s.getIconName();
        }
        if (fleet != null && fleet.getFlagship() != null && fleet.getFlagship().getCaptain() != null) {
            return fleet.getFlagship().getCaptain().getPortraitSprite();
        }
        return null;
    }

    @Override
    public Set<String> getIntelTags(SectorMapAPI map) {
        Set<String> tags = super.getIntelTags(map);
        tags.add(Tags.INTEL_MISSIONS);
        tags.add(Tags.INTEL_ACCEPTED);
        if (BOUNTY.equals(kind)) tags.add(Tags.INTEL_BOUNTY);
        return tags;
    }
}
