package multisector.sync;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.BaseCampaignEventListener;
import com.fs.starfarer.api.campaign.BattleAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CombatDamageData;
import com.fs.starfarer.api.campaign.EngagementResultForFleetAPI;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.combat.EngagementResultAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.impl.campaign.FleetEncounterContext;
import com.fs.starfarer.api.impl.campaign.FleetInteractionDialogPluginImpl;
import com.fs.starfarer.api.impl.campaign.ids.Tags;
import multisector.net.Session;
import org.apache.log4j.Logger;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Rewards of a joint battle, shared the way the game shares them with allies.
 *
 * <p>When the player fights beside allied fleets, the game counts the hull damage each side's ships did to the
 * enemy, by fleet points ({@code FleetEncounterContext.computeFPHullDamage}). The player's part of it
 * ({@code computePlayerContribFraction}) scales their experience, salvage, loot credits and the battle's
 * involvement (system and commission bounties). It only does that for a battle that started with allies.
 *
 * <ul>
 * <li><b>The leader:</b> a joiner's ships fight as allies, so the game already counts their damage as the
 *     allies'. Their fleet is put in the battle's list of who started on the player's side, so the game's own
 *     share applies to the leader, as it would with any allied fleet.</li>
 * <li><b>Each joiner:</b> the leader's game counts the same damage per joiner, and sends them their part of what
 *     the game would have given the whole battle: experience as {@code gainXP} works it out, and loot credits
 *     as {@code generatePlayerLoot} does (credits only for a won battle).</li>
 * </ul>
 *
 * The enemy isn't made stronger for more players. Person bounties pay their full amount to whoever's game
 * claims them, as the game does with allies; the joiners get loot credits and experience.
 */
public final class JointShares extends BaseCampaignEventListener {

    private static final Logger log = Global.getLogger(JointShares.class);

    private static final class Part {
        final int id;
        final String name;
        final CampaignFleetAPI fleet;
        float damage;

        Part(int id, String name, CampaignFleetAPI fleet) {
            this.id = id;
            this.name = name;
            this.fleet = fleet;
        }
    }

    private static BattleAPI battle;
    private static int battleNumber;
    private static final Map<Integer, Part> parts = new LinkedHashMap<Integer, Part>();
    /** Fleet-point hull damage to the enemy by the player's side: everyone, the leader, and fighters of no fleet. */
    private static float total, leader, unattributed;
    /** The enemy's losses, as the game counts them for experience and for salvage. */
    private static float xpPoints, salvagePoints;
    private static float difficulty = 1f;
    private static boolean won;

    public JointShares() {
        super(false);
    }

    public static void forget() {
        battle = null;
        parts.clear();
        total = leader = unattributed = xpPoints = salvagePoints = 0f;
        difficulty = 1f;
        won = false;
    }

    /** Leader: a joiner's ships came into our battle. */
    static void joined(int id, String name, CampaignFleetAPI fleet) {
        CampaignFleetAPI me = Global.getSector().getPlayerFleet();
        BattleAPI b = me == null ? null : me.getBattle();
        if (b == null) return;
        if (battle != b) {
            forget();
            battle = b;
            battleNumber = JointBattle.battleNumber();
        }
        Part p = parts.get(id);
        if (p == null || p.fleet != fleet) {
            float had = p == null ? 0f : p.damage;
            p = new Part(id, name, fleet);
            p.damage = had; // the same player, back for the next engagement
            parts.put(id, p);
        }
        try {
            List<CampaignFleetAPI> started = b.getPlayerSideSnapshot();
            if (started != null && !started.contains(fleet)) {
                started.add(fleet);
                log.info("[MultiSector] " + name + "'s fleet counts as an ally in this battle (" + started.size()
                        + " fleets on our side): the game shares the rewards by damage done");
            }
        } catch (RuntimeException e) {
            log.warn("[MultiSector] couldn't count " + name + "'s fleet as an ally: our rewards stay whole", e);
        }
    }

    // ---------------------------------------------------------------- counting, after each engagement

    @Override
    public void reportPlayerEngagement(EngagementResultAPI result) {
        if (battle == null || parts.isEmpty() || result == null) return;
        if (result.getBattle() != null && result.getBattle() != battle) return;
        try {
            count(result);
        } catch (RuntimeException e) {
            log.warn("[MultiSector] couldn't count the joiners' part of this engagement", e);
        }
    }

    private static void count(EngagementResultAPI result) {
        CombatDamageData data = result.getLastCombatDamageData();
        if (data != null) {
            for (Map.Entry<FleetMemberAPI, CombatDamageData.DealtByFleetMember> e : data.getDealt().entrySet()) {
                FleetMemberAPI dealer = e.getKey();
                if (dealer == null || dealer.getOwner() != 0) continue;
                float dam = 0f;
                for (Map.Entry<FleetMemberAPI, CombatDamageData.DamageToFleetMember> t : e.getValue().getDamage().entrySet()) {
                    FleetMemberAPI target = t.getKey();
                    if (target == null || target.getOwner() != 1 || battle.getSourceFleet(target) == null) continue;
                    // As FleetEncounterContext.computeFPHullDamage: the share of its hull, times its fleet points.
                    float maxHull = target.getStats().getHullBonus().computeEffective(target.getHullSpec().getHitpoints());
                    if (maxHull <= 0) continue;
                    if (target.isFighterWing()) maxHull *= target.getNumFightersInWing();
                    dam += Math.min(t.getValue().hullDamage, maxHull) / maxHull * target.getFleetPointCost();
                }
                if (dam <= 0f) continue;
                total += dam;
                Part p = partOf(dealer);
                if (p != null) {
                    p.damage += dam;
                } else if (!dealer.isAlly()) {
                    leader += dam;
                } else if (battle.getSourceFleet(dealer) == null) {
                    unattributed += dam; // a joiner's fighters, most likely
                }
            }
        }
        EngagementResultForFleetAPI enemy = result.getWinnerResult() != null && result.getWinnerResult().isPlayer()
                ? result.getLoserResult() : result.getWinnerResult();
        if (enemy != null) {
            List<FleetMemberAPI> lost = new ArrayList<FleetMemberAPI>(enemy.getDestroyed());
            lost.addAll(enemy.getDisabled());
            for (FleetMemberAPI m : lost) {
                if (m == null || m.isFighterWing()) continue;
                float fp = m.getFleetPointCost();
                int level = m.getCaptain() == null ? 0 : m.getCaptain().getStats().getLevel();
                xpPoints += fp * (1f + level / 5f); // as gainXP
                if (!m.getHullSpec().hasTag(Tags.NO_BATTLE_SALVAGE)) salvagePoints += fp; // as generatePlayerLoot
            }
        }
        won = result.didPlayerWin();
        InteractionDialogAPI d = Global.getSector().getCampaignUI() == null ? null
                : Global.getSector().getCampaignUI().getCurrentInteractionDialog();
        if (d != null && d.getPlugin() instanceof FleetInteractionDialogPluginImpl) {
            Object c = ((FleetInteractionDialogPluginImpl) d.getPlugin()).getContext();
            if (c instanceof FleetEncounterContext) difficulty = ((FleetEncounterContext) c).getDifficulty();
        }
    }

    private static Part partOf(FleetMemberAPI m) {
        for (Part p : parts.values()) {
            if (p.fleet != null && p.fleet.getFleetData().getMembersListCopy().contains(m)) return p;
        }
        return null;
    }

    // ---------------------------------------------------------------- paying, once the battle is over

    /** Leader, every campaign frame: our battle is over, so the joiners get their parts. */
    static void frame(Session s) {
        if (battle == null) return;
        CampaignFleetAPI me = Global.getSector().getPlayerFleet();
        if (me != null && me.getBattle() == battle && !battle.isDone()) return;
        try {
            pay(s);
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't send the joiners their part of the battle", e);
        } finally {
            try {
                List<CampaignFleetAPI> started = battle.getPlayerSideSnapshot();
                if (started != null) for (Part p : parts.values()) started.remove(p.fleet);
            } catch (RuntimeException ignored) {
                // the battle is over anyway
            }
            forget();
        }
    }

    private static void pay(Session s) throws Exception {
        if (parts.isEmpty() || total <= 0f) return;
        float attributed = 0f;
        for (Part p : parts.values()) attributed += p.damage;
        float xpMult = Global.getSettings().getFloat("xpGainMult");
        float perFp = Global.getSettings().getFloat("salvageValuePerFP");
        float creditsFraction = (Global.getSettings().getFloat("salvageFractionCreditsMin")
                + Global.getSettings().getFloat("salvageFractionCreditsMax")) / 2f;
        StringBuilder said = new StringBuilder();
        for (Part p : parts.values()) {
            float dam = p.damage + (attributed > 0f ? unattributed * p.damage / attributed : unattributed / parts.size());
            float share = Math.max(0f, Math.min(1f, dam / total));
            // As gainXP, with their part instead of ours.
            long xp = (long) (xpPoints * 500f * Math.max(1f, difficulty) * share * xpMult);
            // As generatePlayerLoot: the salvage counts their part, and so does the credits fraction.
            int credits = won ? Math.round(salvagePoints * share * perFp * creditsFraction * share) : 0;
            said.append(said.length() == 0 ? "" : ", ").append(p.name).append(' ').append(pct(share));
            if (xp <= 0 && credits <= 0) continue;
            s.sendBattleMessage(p.id, JointBattle.msg("share", battleNumber).put("xp", xp).put("cr", credits)
                    .put("pct", Math.round(share * 100f)).toString());
            log.info("[MultiSector] " + p.name + "'s part of the battle: " + pct(share) + " of the damage, "
                    + credits + " credits, " + xp + " experience");
        }
        log.info("[MultiSector] the battle's rewards, by damage to the enemy: you " + pct(leader / total) + ", " + said
                + (won ? "" : " (lost: no loot)"));
        List<String> names = new ArrayList<String>();
        for (Part p : parts.values()) if (p.damage > 0f || unattributed > 0f) names.add(p.name);
        CampaignFleetAPI me = Global.getSector().getPlayerFleet();
        StoryQuests.helped(s, me == null ? null : me.getContainingLocation(), names); // a story quest's fight?
    }

    private static String pct(float f) {
        return String.format(Locale.ROOT, "%.0f%%", f * 100f);
    }

    // ---------------------------------------------------------------- joiner

    /** Joiner: our part of a battle we fought in, from its leader. */
    static void received(String leaderName, JSONObject j) {
        long xp = j.optLong("xp");
        int credits = j.optInt("cr");
        CampaignFleetAPI me = Global.getSector().getPlayerFleet();
        if (credits > 0 && me != null) me.getCargo().getCredits().add(credits);
        if (xp > 0) {
            Global.getSector().getPlayerStats().addXP(xp);
            Global.getSector().getPlayerStats().levelUpIfNeeded();
        }
        String text = "Your part of " + leaderName + "'s battle (" + j.optInt("pct") + "% of the damage): "
                + (credits > 0 ? com.fs.starfarer.api.util.Misc.getDGSCredits(credits) + " and " : "") + xp + " experience.";
        Session.get().notice(text);
        log.info("[MultiSector] " + text);
        // The leader fought beside us in a story quest of ours here?
        CampaignFleetAPI here = Global.getSector().getPlayerFleet();
        StoryQuests.helped(Session.get(), here == null ? null : here.getContainingLocation(),
                java.util.Collections.singletonList(leaderName));
    }
}
