package multisector.sync;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.BattleAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import multisector.net.Session;
import org.apache.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Other players' battles, shown on our map as the game shows a battle between NPC fleets: the fleets in it are
 * drawn in together, flashes go off over them, and their tooltips say they're in a battle.
 *
 * <p>Only a look. The fight itself happens on its leader's game, and nothing is decided here: the game's own
 * settling of a battle (ships lost every so often) is skipped for these ({@code NpcInteractionGuard}'s
 * autoresolver), so no fleet dwindles while it's shown. What the battle did comes afterwards, the usual way
 * (the owner's fleets lose their ships through {@code FleetLocks}, the players' fleets show their own).
 *
 * <p>Who's in it comes with the leader's "fight" message ({@link JointBattle}): their own fleet, the NPC fleets of
 * the world shown here by owner and handle, and the players fighting with them. Shown once the leader is really
 * fighting (in combat), until their battle is over. Nobody else joins it while it's shown, as in the game: a
 * fleet that tries is taken straight back out. Never saved: taken down before every save, put back after.
 */
final class BattleView {

    private static final Logger log = Global.getLogger(BattleView.class);

    private static final class View {
        final int leader;
        final int b;
        BattleAPI battle;
        /** The fleets we put in it. */
        final Set<CampaignFleetAPI> fleets = Collections.newSetFromMap(new IdentityHashMap<CampaignFleetAPI, Boolean>());
        /** Others kept out of it (logged once each). */
        final Set<String> keptOut = new HashSet<String>();

        View(int leader, int b) {
            this.leader = leader;
            this.b = b;
        }
    }

    /** By leader. */
    private static final Map<Integer, View> views = new HashMap<Integer, View>();

    private BattleView() {
    }

    /** Is this one of the battles we show for another player? */
    static boolean isView(BattleAPI b) {
        return leaderOf(b) >= 0;
    }

    /** Is this fleet in one of them? */
    static boolean isShown(CampaignFleetAPI f) {
        return f != null && isView(f.getBattle());
    }

    /** The player whose battle this is, if it's one we show; else -1. */
    static int leaderOf(BattleAPI b) {
        if (b == null) return -1;
        for (View v : views.values()) if (v.battle == b) return v.leader;
        return -1;
    }

    /** Every campaign frame. */
    static void frame(Session s) {
        CampaignFleetAPI me = Global.getSector().getPlayerFleet();
        LocationAPI here = me == null ? null : me.getContainingLocation();
        Set<Integer> want = new HashSet<Integer>();
        if (here != null && multisector.ui.MultiSectorConfig.isSyncNpcFleets()) {
            for (Integer id : JointBattle.fightLeaders()) {
                JointBattle.Fight f = JointBattle.fightOf(id);
                if (id == s.getMyId() || f == null || f.sides == null || f.foughtB == 0 || f.foughtB != f.b) continue;
                View v = views.get(id);
                if (v != null && v.b != f.b) {
                    end(v); // a new battle of theirs
                    views.remove(id);
                    v = null;
                }
                if (v == null) {
                    v = new View(id, f.b);
                    views.put(id, v);
                }
                want.add(id);
                update(s, v, f, here);
            }
        }
        for (Iterator<Map.Entry<Integer, View>> it = views.entrySet().iterator(); it.hasNext(); ) {
            View v = it.next().getValue();
            if (want.contains(v.leader)) continue;
            end(v); // over (or out of sight)
            it.remove();
        }
    }

    private static void update(Session s, View v, JointBattle.Fight f, LocationAPI here) {
        List<CampaignFleetAPI> one = new ArrayList<CampaignFleetAPI>(), two = new ArrayList<CampaignFleetAPI>();
        int leaderSide = 0;
        for (int side = 0; side < 2 && side < f.sides.length(); side++) {
            JSONArray list = f.sides.optJSONArray(side);
            for (int i = 0; list != null && i < list.length(); i++) {
                JSONObject o = list.optJSONObject(i);
                if (o == null) continue;
                if (o.has("p") && o.optInt("p") == v.leader) leaderSide = side + 1;
                add(side == 0 ? one : two, resolve(s, o), here);
            }
        }
        // The players fighting with them: on their side.
        if (leaderSide != 0) {
            for (Integer id : f.with) {
                if (id == s.getMyId()) continue;
                add(leaderSide == 1 ? one : two, PuppetManager.fleetOf(id), here);
            }
        }

        if (v.battle != null && v.battle.isDone()) {
            v.battle = null; // the game ended it (one side emptied): set up again
            v.fleets.clear();
        }
        if (v.battle != null) {
            // Gone from it, or no longer in it on the leader's game.
            for (CampaignFleetAPI g : new ArrayList<CampaignFleetAPI>(v.fleets)) {
                if (g.getBattle() == v.battle && (one.contains(g) || two.contains(g))) continue;
                if (g.getBattle() == v.battle) leave(v.battle, g);
                v.fleets.remove(g);
            }
            // Nobody else joins while it's fought, as in the game.
            for (CampaignFleetAPI g : new ArrayList<CampaignFleetAPI>(v.battle.getBothSides())) {
                if (v.fleets.contains(g)) continue;
                leave(v.battle, g);
                if (v.keptOut.add(g.getId())) {
                    log.info("[MultiSector] kept " + g.getName() + " out of " + s.playerName(v.leader) + "'s battle");
                }
            }
            if (v.battle.isDone()) {
                v.battle = null;
                v.fleets.clear();
            }
        }
        if (v.battle == null) {
            CampaignFleetAPI a = firstFree(one), b = firstFree(two);
            if (a == null || b == null) return; // nothing to show yet (or here)
            v.battle = Global.getFactory().createBattle(a, b);
            v.fleets.add(a);
            v.fleets.add(b);
            log.info("[MultiSector] showing " + s.playerName(v.leader) + "'s battle here: " + one.size() + " vs "
                    + two.size() + " fleets");
        }
        join(v, one, BattleAPI.BattleSide.ONE);
        join(v, two, BattleAPI.BattleSide.TWO);
    }

    private static CampaignFleetAPI resolve(Session s, JSONObject o) {
        if (o.has("p")) {
            int id = o.optInt("p");
            return id == s.getMyId() ? null : PuppetManager.fleetOf(id);
        }
        return NpcSync.fleetFor(o.optInt("o", -1), o.optInt("h", -1));
    }

    private static void add(List<CampaignFleetAPI> side, CampaignFleetAPI f, LocationAPI here) {
        if (f == null || f.getContainingLocation() != here || f.getFleetData() == null) return;
        if (f.getFleetData().getNumMembers() <= 0 || side.contains(f)) return;
        side.add(f);
    }

    /** One that isn't in any battle yet (it may be in a battle of this game's own: left alone). */
    private static CampaignFleetAPI firstFree(List<CampaignFleetAPI> side) {
        for (CampaignFleetAPI f : side) if (f.getBattle() == null) return f;
        return null;
    }

    private static void join(View v, List<CampaignFleetAPI> side, BattleAPI.BattleSide which) {
        for (CampaignFleetAPI f : side) {
            if (f.getBattle() != null) continue;
            try {
                if (v.battle.join(f, which)) v.fleets.add(f);
            } catch (RuntimeException e) {
                log.warn("[MultiSector] couldn't show " + f.getName() + " in a battle", e);
            }
        }
    }

    private static void leave(BattleAPI b, CampaignFleetAPI f) {
        try {
            b.leave(f, false);
        } catch (RuntimeException e) {
            // already out
        }
    }

    /** Takes a shown battle down: everyone out, nothing decided. */
    private static void end(View v) {
        BattleAPI b = v.battle;
        v.battle = null;
        v.fleets.clear();
        if (b == null || b.isDone()) return;
        try {
            b.finish(BattleAPI.BattleSide.NO_JOIN, false); // no winner, no fighting recorded: everyone just leaves
        } catch (RuntimeException e) {
            for (CampaignFleetAPI f : new ArrayList<CampaignFleetAPI>(b.getBothSides())) leave(b, f);
        }
    }

    /** Before a save, or when the session ends: every shown battle comes down (put back next frame if still on). */
    static void releaseAll() {
        for (View v : views.values()) end(v);
        views.clear();
    }

    /** A save is loading: the old world's battles went with it. */
    static void forget() {
        views.clear();
    }
}
