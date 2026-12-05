package multisector.sync;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.BattleAPI;
import com.fs.starfarer.api.campaign.CampaignEventListener.FleetDespawnReason;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.campaign.FleetAssignment;
import com.fs.starfarer.api.campaign.ReputationActionResponsePlugin.ReputationAdjustmentResult;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.listeners.FleetEventListener;
import com.fs.starfarer.api.characters.FullName.Gender;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.fleet.FleetMemberType;
import com.fs.starfarer.api.impl.campaign.CoreReputationPlugin;
import com.fs.starfarer.api.impl.campaign.CoreReputationPlugin.RepActionEnvelope;
import com.fs.starfarer.api.impl.campaign.CoreReputationPlugin.RepActions;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.impl.campaign.ids.Tags;
import com.fs.starfarer.api.impl.campaign.intel.BaseIntelPlugin;
import com.fs.starfarer.api.impl.campaign.intel.PersonBountyIntel.BountyResult;
import com.fs.starfarer.api.impl.campaign.intel.PersonBountyIntel.BountyResultType;
import com.fs.starfarer.api.impl.campaign.procgen.Constellation;
import com.fs.starfarer.api.impl.campaign.rulecmd.salvage.special.BreadcrumbSpecial;
import com.fs.starfarer.api.ui.SectorMapAPI;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import com.fs.starfarer.api.util.Misc;
import org.apache.log4j.Logger;

import java.awt.Color;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;

/**
 * A person bounty the host's world posted, on a friend's game. The game's own
 * {@code PersonBountyIntel} keeps its person, fleet, faction and hideout in
 * private fields with no way to set them, so it can't be made to be the
 * host's. This is the same bounty, shown and paid the same way, around this
 * game's copy of the host's target: the host's captain (same person id) on
 * the host's fleet (same fleet id, same ships), so the NPC fleet sync and the
 * fleet locks treat it like a fleet that came with the save.
 *
 * <p>Built by {@link HostBounties}. Saved with the friend's world like any
 * other intel, so it carries on if they play on offline in this copy; the
 * next session's fresh copy brings the host's own instead.
 */
public final class HostBountyIntel extends BaseIntelPlugin implements FleetEventListener {

    private static final Logger log = Global.getLogger(HostBountyIntel.class);

    /** The host's person and fleet ids: how every game knows it's the same bounty. */
    private String personId, fleetId;
    private String factionId;
    private boolean deserter;
    private int level;
    private float credits, duration, elapsed;
    private PersonAPI person;
    private CampaignFleetAPI fleet;
    private SectorEntityToken hideout;
    private BountyResult result;
    /** Who claimed it, when someone else did ("" otherwise). */
    private String claimedBy = "";

    HostBountyIntel(String personId, String fleetId, String factionId, boolean deserter, int level, float credits,
                    float duration, float elapsed, PersonAPI person, CampaignFleetAPI fleet, SectorEntityToken hideout) {
        this.personId = personId;
        this.fleetId = fleetId;
        this.factionId = factionId;
        this.deserter = deserter;
        this.level = level;
        this.credits = credits;
        this.duration = duration;
        this.elapsed = elapsed;
        this.person = person;
        this.fleet = fleet;
        this.hideout = hideout;
    }

    // ---------------------------------------------------------------- for HostBounties / BountyClaims

    String getPersonId() {
        return personId;
    }

    String getFleetId() {
        return fleetId;
    }

    PersonAPI getPerson() {
        return person;
    }

    CampaignFleetAPI getFleet() {
        return fleet;
    }

    BountyResult getResult() {
        return result;
    }

    boolean isOpen() {
        return result == null && !isEnding() && !isEnded();
    }

    /** Ours to tell the others about: we won it. */
    boolean claimedHere() {
        return result != null && (result.type == BountyResultType.END_PLAYER_BOUNTY
                || result.type == BountyResultType.END_PLAYER_NO_BOUNTY
                || result.type == BountyResultType.END_PLAYER_NO_REWARD);
    }

    /** The host's days, so it ends when the host's does. */
    void matchTime(float duration, float elapsed, float credits) {
        this.duration = duration;
        this.elapsed = elapsed;
        if (credits > 0) this.credits = credits;
    }

    /** Over on the host's world (claimed there, or by someone else, or timed out): over here too. */
    void endFromHost(String by) {
        if (!isOpen()) return;
        claimedBy = by == null ? "" : by;
        result = new BountyResult(BountyResultType.END_OTHER, 0, null);
        sendUpdateIfPlayerHasIntel(result, true);
        removeFleet();
        endAfterDelay();
    }

    /** True if the target is in a dialog or a battle here: leave it for now. */
    boolean busy() {
        if (fleet == null) return false;
        if (fleet.getBattle() != null) return true;
        SectorEntityToken talking = NpcSync.dialogTarget();
        return talking == fleet;
    }

    private void removeFleet() {
        CampaignFleetAPI f = fleet;
        fleet = null;
        if (f == null) return;
        Misc.makeUnimportant(f, "pbe");
        if (f.isExpired() || f.getContainingLocation() == null) return;
        f.removeEventListener(this);
        f.despawn(FleetDespawnReason.OTHER, null);
        if (f.getContainingLocation() != null) f.getContainingLocation().removeEntity(f);
    }

    // ---------------------------------------------------------------- the game's bounty rules

    @Override
    protected void advanceImpl(float amount) {
        elapsed += Global.getSector().getClock().convertToDays(amount);
        if (elapsed >= duration && result == null) {
            // As the game: not while its target is here. Nor while we're fighting it (the host keeps it going then).
            if (fleet == null || (!fleet.isInCurrentLocation() && !HostBounties.engagedHere(fleet))) {
                result = new BountyResult(BountyResultType.END_TIME, 0, null);
                sendUpdateIfPlayerHasIntel(result, true);
                cleanUp();
                return;
            }
        }
        if (fleet == null) return;
        if (fleet.isInCurrentLocation() && !Factions.PIRATES.equals(fleet.getFaction().getId())) {
            fleet.setFaction(Factions.PIRATES, true);
        } else if (!fleet.isInCurrentLocation() && !Factions.NEUTRAL.equals(fleet.getFaction().getId())) {
            fleet.setFaction(Factions.NEUTRAL, true);
        }
        if (result == null && (fleet.getFlagship() == null || fleet.getFlagship().getCaptain() != person)) {
            result = new BountyResult(BountyResultType.END_OTHER, 0, null);
            sendUpdateIfPlayerHasIntel(result, !fleet.isInCurrentLocation());
            cleanUp();
        }
    }

    @Override
    protected void notifyEnding() {
        super.notifyEnding();
        cleanUp();
    }

    /** As the game does: the fleet goes home to its hideout and leaves. */
    private void cleanUp() {
        if (fleet != null) {
            Misc.makeUnimportant(fleet, "pbe");
            fleet.clearAssignments();
            if (hideout != null && fleet.getAI() != null) {
                fleet.getAI().addAssignment(FleetAssignment.GO_TO_LOCATION_AND_DESPAWN, hideout, 1000000f, null);
            } else {
                fleet.despawn();
            }
            fleet = null;
        }
        if (!isEnding() && !isEnded()) endAfterDelay();
    }

    public void reportBattleOccurred(CampaignFleetAPI fleet, CampaignFleetAPI primaryWinner, BattleAPI battle) {
        if (isDone() || result != null || fleet == null) return;
        CampaignFleetAPI player = Global.getSector().getPlayerFleet();
        float dist = player == null ? Float.MAX_VALUE : Misc.getDistance(fleet, player);
        boolean involved = battle.isPlayerInvolved() || (fleet.isInCurrentLocation() && dist < 2000f);

        if (battle.isInvolved(fleet) && !involved) {
            if (fleet.getFlagship() == null || fleet.getFlagship().getCaptain() != person) {
                result = new BountyResult(BountyResultType.END_OTHER, 0, null);
                sendUpdateIfPlayerHasIntel(result, true);
                cleanUp();
            }
            return;
        }
        if (!involved || !battle.isInvolved(fleet) || battle.onPlayerSide(fleet)) return;
        if (fleet.getFlagship() != null && fleet.getFlagship().getCaptain() == person) return; // flagship got away

        int payment = (int) credits;
        if (payment <= 0) {
            result = new BountyResult(BountyResultType.END_OTHER, 0, null);
            sendUpdateIfPlayerHasIntel(result, true);
            cleanUp();
            return;
        }
        log.info("[MultiSector] paying the host's bounty on " + person.getNameString() + ": " + payment);
        if (player != null) player.getCargo().getCredits().add(payment);
        ReputationAdjustmentResult rep = Global.getSector().adjustPlayerReputation(
                new RepActionEnvelope(RepActions.PERSON_BOUNTY_REWARD, null, null, null, true, false), factionId);
        result = new BountyResult(BountyResultType.END_PLAYER_BOUNTY, payment, rep);
        Global.getSector().getIntelManager().addIntel(this, true);
        sendUpdateIfPlayerHasIntel(result, false);
        cleanUp();
    }

    public void reportFleetDespawnedToListener(CampaignFleetAPI fleet, FleetDespawnReason reason, Object param) {
        if (isDone() || result != null || this.fleet != fleet) return;
        result = new BountyResult(BountyResultType.END_OTHER, 0, null);
        sendUpdateIfPlayerHasIntel(result, true);
        this.fleet = null;
        if (!isEnding() && !isEnded()) endAfterDelay();
    }

    // ---------------------------------------------------------------- how it looks (as the game's)

    private FactionAPI faction() {
        FactionAPI f = Global.getSector().getFaction(factionId);
        return f != null ? f : Global.getSector().getFaction(Factions.INDEPENDENT);
    }

    @Override
    protected String getName() {
        String n = person.getNameString();
        if (result != null) {
            switch (result.type) {
                case END_PLAYER_BOUNTY:
                case END_PLAYER_NO_BOUNTY:
                case END_PLAYER_NO_REWARD:
                    return "Bounty Completed - " + n;
                default:
                    return "Bounty Ended - " + n;
            }
        }
        return "Personal Bounty - " + n;
    }

    @Override
    public String getSortString() {
        return "Personal Bounty";
    }

    @Override
    public String getSmallDescriptionTitle() {
        return getName();
    }

    @Override
    public FactionAPI getFactionForUIColors() {
        return faction();
    }

    @Override
    public String getIcon() {
        return person.getPortraitSprite();
    }

    @Override
    public Set<String> getIntelTags(SectorMapAPI map) {
        Set<String> tags = super.getIntelTags(map);
        tags.add(Tags.INTEL_BOUNTY);
        tags.add(faction().getId());
        return tags;
    }

    @Override
    public SectorEntityToken getMapLocation(SectorMapAPI map) {
        if (hideout == null) return null;
        Constellation c = hideout.getConstellation();
        SectorEntityToken e = c != null && map != null ? map.getConstellationLabelEntity(c) : null;
        return e != null ? e : hideout;
    }

    public void createIntelInfo(TooltipMakerAPI info, ListInfoMode mode) {
        info.addPara(getName(), getTitleColor(mode), 0f);
        bullets(info, mode);
    }

    private void bullets(TooltipMakerAPI info, ListInfoMode mode) {
        Color h = Misc.getHighlightColor();
        Color tc = getBulletColorForMode(mode);
        float pad = mode == ListInfoMode.IN_DESC ? 10f : 3f;
        bullet(info);
        if (result == null) {
            int days = Math.max(1, (int) (duration - elapsed));
            if (mode == ListInfoMode.IN_DESC) {
                info.addPara("%s reward", pad, tc, h, Misc.getDGSCredits(credits));
                addDays(info, "remaining", days, tc);
            } else {
                FactionAPI f = faction();
                info.addPara("Faction: " + f.getDisplayName(), pad, tc, f.getBaseUIColor(), f.getDisplayName());
                if (!isEnding()) {
                    info.addPara("%s reward, %s " + (days == 1 ? "day" : "days") + " remaining", 0f, tc,
                            h, Misc.getDGSCredits(credits), "" + days);
                }
            }
        } else if (result.type == BountyResultType.END_PLAYER_BOUNTY) {
            info.addPara("%s received", pad, tc, h, Misc.getDGSCredits(result.payment));
            if (result.rep != null) {
                CoreReputationPlugin.addAdjustmentMessage(result.rep.delta, faction(), null, null, null, info, tc,
                        getListInfoParam() != null, 0f);
            }
        } else if (!claimedBy.isEmpty()) {
            info.addPara("Claimed by " + claimedBy, pad, tc, h, claimedBy);
        }
        unindent(info);
    }

    @Override
    public boolean hasSmallDescription() {
        return true;
    }

    @Override
    public void createSmallDescription(TooltipMakerAPI info, float width, float height) {
        float opad = 10f;
        FactionAPI f = faction();
        info.addImage(person.getPortraitSprite(), width, 128, opad);
        String type = deserter ? "a deserter" : "a notorious pirate";
        info.addPara(Misc.ucFirst(f.getDisplayNameWithArticle()) + " " + f.getDisplayNameHasOrHave()
                        + " posted a bounty for bringing " + person.getNameString() + ", " + type + ", to justice.",
                opad, f.getBaseUIColor(), f.getDisplayNameWithArticleWithoutArticle());
        if (result != null) {
            if (claimedHere()) {
                info.addPara("You have successfully completed this bounty.", opad);
            } else if (!claimedBy.isEmpty()) {
                info.addPara(claimedBy + " completed this bounty.", opad, Misc.getHighlightColor(), claimedBy);
            } else {
                info.addPara("This bounty is no longer on offer.", opad);
            }
        }
        bullets(info, ListInfoMode.IN_DESC);
        if (result != null) return;

        if (hideout != null && hideout.getContainingLocation() != null) {
            SectorEntityToken fake = hideout.getContainingLocation().createToken(0, 0);
            fake.setOrbit(Global.getFactory().createCircularOrbit(hideout, 0, 1000, 100));
            String loc = BreadcrumbSpecial.getLocatedString(fake);
            loc = loc.replaceAll("orbiting", "hiding out near").replaceAll("located in", "hiding out in");
            info.addPara((person.getGender() == Gender.MALE ? "He is" : "She is") + " rumored to be " + loc + ".", opad);
        }
        if (fleet != null) shipList(info, width, opad);
        info.addPara("Posted on the host's world: every player hunts the same captain, and the first to bring them "
                + "down is paid.", Misc.getGrayColor(), opad);
    }

    /** The posting's partial intel on the fleet, picked the way the game picks it. */
    private void shipList(TooltipMakerAPI info, float width, float opad) {
        int cols = 7;
        List<FleetMemberAPI> list = new ArrayList<FleetMemberAPI>();
        Random random = new Random(person.getNameString().hashCode() * 170000L);
        List<FleetMemberAPI> members = fleet.getFleetData().getMembersListCopy();
        int max = 7;
        for (FleetMemberAPI m : members) {
            if (list.size() >= max) break;
            if (m.isFighterWing()) continue;
            float prob = m.getFleetPointCost() / 20f + (float) max / members.size();
            if (m.isFlagship()) prob = 1f;
            if (random.nextFloat() > prob) continue;
            FleetMemberAPI copy = Global.getFactory().createFleetMember(FleetMemberType.SHIP, m.getVariant());
            if (m.isFlagship()) copy.setCaptain(person);
            list.add(copy);
        }
        if (list.isEmpty()) return;
        String her = person.getGender() == Gender.MALE ? "his" : "her";
        info.addPara("The bounty posting also contains partial intel on some of the ships under " + her + " command.", opad);
        info.addShipList(cols, 1, width / cols, faction().getBaseUIColor(), list, opad);
        int num = members.size() - list.size();
        num = Math.round(num * (1f + random.nextFloat() * 0.5f));
        num = num < 5 ? 0 : num < 10 ? 5 : num < 20 ? 10 : 20;
        if (num > 1) {
            info.addPara("The intel assessment notes the fleet may contain upwards of %s other ships"
                    + " of lesser significance.", opad, Misc.getHighlightColor(), "" + num);
        } else {
            info.addPara("The intel assessment notes the fleet may contain several other ships"
                    + " of lesser significance.", opad);
        }
    }
}
