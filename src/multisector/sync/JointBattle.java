package multisector.sync;

import com.fs.starfarer.api.EveryFrameScript;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.BattleAPI;
import com.fs.starfarer.api.campaign.BattleCreationPlugin;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.FleetDataAPI;
import com.fs.starfarer.api.campaign.FleetMemberPickerListener;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.InteractionDialogPlugin;
import com.fs.starfarer.api.campaign.OptionPanelAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.combat.BattleCreationContext;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatFleetManagerAPI;
import com.fs.starfarer.api.combat.EngagementResultAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.fleet.FleetGoal;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import multisector.character.ShipJson;
import multisector.net.Session;
import multisector.ui.MultiSectorConfig;
import org.apache.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * Fighting together: another player's real ships join your battle.
 *
 * <p>The battle runs on one game, the <b>leader's</b>: whoever's fleet is in
 * it. Nobody is pulled in. While the leader is in a battle, every other
 * player is told about it ({@code fight}, every 2 s: what they're fighting,
 * and whether combat has begun). A player who wants to help clicks the fight
 * (the enemy fleet, or the leader's fleet) and gets the join dialog.
 *
 * <p><b>Joining only opens once combat has begun.</b> The battle's sides,
 * deployment and enemies are settled on the leader's game first, exactly as
 * in single player; nothing about the campaign battle is changed. A joiner
 * who asks while the leader is still deploying is told to wait, and comes in
 * as soon as the leader's ships are out. A joiner comes in as reinforcements: they pick the ship they'll pilot (their
 * flagship by default) and send their fleet exactly (loadouts, officers,
 * their own character on the flagship, readiness, damage). The leader's
 * combat ({@link JointCombat.Leader}) spawns their combat-ready ships at the
 * leader's edge of the map as allies, in a fleet of their own that's never
 * part of the campaign battle (the game leaves ships like that out of the
 * battle's outcome). The leader gets a message in combat when someone joins.
 *
 * <p>During combat the joiner's game opens a live view of the battle, where
 * they fly their chosen ship; their other ships fight under the battle AI.
 * Without the view (config, or if it can't open) they get a report of each
 * ship and can order a retreat.
 *
 * <p><b>The ships stay the joiner's.</b> The leader can't pilot, recover or
 * keep them. When the engagement is over, what happened to each ship (lost,
 * hull damage, readiness) goes back to the joiner's game and is applied to
 * their real fleet. A joiner is never left without a ship: if every ship was
 * lost, the flagship limps away instead. Loot and experience are shared by
 * damage done, as the game shares them with allies ({@link JointShares}).
 *
 * Transient: added on each load.
 */
public final class JointBattle implements EveryFrameScript {

    /** A join that hears nothing from its leader for this long is over. */
    private static final long STALE_JOIN_NANOS = 30_000_000_000L;
    /** A joiner can stop waiting if they hear nothing for this long. */
    private static final long QUIET_NANOS = 120_000_000_000L;
    /** How often the leader tells everyone about their battle. */
    private static final long FIGHT_NANOS = 2_000_000_000L;
    /** A battle we haven't heard about for this long is over (or its leader is gone). */
    private static final long FIGHT_STALE_NANOS = 7_000_000_000L;

    private static final Logger log = Global.getLogger(JointBattle.class);
    private static final Random random = new Random();

    public boolean isDone() {
        return false;
    }

    /** Battle dialogs pause the game; this must keep running in them. */
    public boolean runWhilePaused() {
        return true;
    }

    public void advance(float amount) {
        Session s = Session.get();
        boolean on = s.getState() == Session.State.HOSTING
                || (s.getState() == Session.State.CONNECTED && s.getMyId() >= 0);
        try {
            JointSpoils.frame(); // ships to recover are offered offline too
        } catch (RuntimeException e) {
            log.warn("[MultiSector] couldn't offer ships to recover", e);
        }
        if (!on) {
            reset();
            return;
        }
        inCombat = false; // campaign frames don't run during combat
        handleMessages(s);
        try {
            leaderFrame(s);
            JointSpoils.leaderFrame(s);
        } catch (RuntimeException e) {
            log.warn("[MultiSector] joint battle (leader) failed this frame", e);
        }
        joinerFrame(s);
        try {
            BattleView.frame(s);
        } catch (RuntimeException e) {
            log.warn("[MultiSector] couldn't show another player's battle", e);
        }
    }

    // ================================================================ messages

    /** From the campaign script, and from the combat plugins while a battle is being fought. */
    static void handleMessages(Session s) {
        Session.PlayerMessage m;
        for (int n = 0; n < 50 && (m = s.pollBattleMessage()) != null; n++) {
            try {
                JSONObject j = new JSONObject(m.json);
                String k = j.optString("k");
                if ("left".equals(k)) {
                    leaderLost(m.from);
                    joinerLost(m.from);
                } else if ("join".equals(k) || "retreat".equals(k) || "seen".equals(k) || "cwho".equals(k)
                        || "cdeploy".equals(k) || "cpilot".equals(k) || "corders".equals(k)) {
                    toLeader(s, m, k, j);
                } else {
                    toJoiner(s, m, k, j);
                }
            } catch (Exception e) {
                log.warn("[MultiSector] bad joint battle message from " + m.fromName + ": " + e);
            }
        }
    }

    /** The number of the battle we lead (or last led). */
    static int battleNumber() {
        return battleId;
    }

    static JSONObject msg(String kind, int battle) {
        try {
            return new JSONObject().put("k", kind).put("b", battle);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** A message about the battle we lead. */
    static JSONObject msg(String kind) {
        return msg(kind, battleId);
    }

    // ================================================================ leader

    /** A player whose ships are in our combat. */
    static final class Joiner {
        final int id;
        final String name;
        /** Their ships, in a fleet of their own: never part of the campaign battle. */
        final CampaignFleetAPI fleet;
        /** Our member id -> the joiner's real member id. */
        final Map<String, String> toOwner = new HashMap<String, String>();
        final Map<String, String> names = new HashMap<String, String>();
        /** The member they pilot (our id), or null. */
        String pilotPuppetId;
        volatile boolean retreat;
        /** Their member id -> how it was doing when we last looked (state; hull and readiness). */
        final Map<String, String> lastState = new HashMap<String, String>();
        final Map<String, float[]> lastHullCr = new HashMap<String, float[]>();
        /** Our member ids already put into the fight: never twice. */
        final Set<String> spawned = new HashSet<String>();
        /** Some of their ships are in (only what they deploy from their view). */
        boolean deployed;
        long joinedAt;
        /** Their orders for their ships, by the leader's ship id (from their view's command map). */
        final Map<Integer, JSONObject> orders = new HashMap<Integer, JSONObject>();
        /** Ships whose order they took back: our assignment comes off them, and they're the ally AI's again. */
        final java.util.Set<Integer> ordersCancelled = new java.util.HashSet<Integer>();

        /** Our copy of one of their ships, by their member id. */
        FleetMemberAPI memberFor(String theirId) {
            for (Map.Entry<String, String> e : toOwner.entrySet()) {
                if (!e.getValue().equals(theirId)) continue;
                for (FleetMemberAPI m : fleet.getFleetData().getMembersListCopy()) if (m.getId().equals(e.getKey())) return m;
            }
            return null;
        }

        Joiner(int id, String name, CampaignFleetAPI fleet) {
            this.id = id;
            this.name = name;
            this.fleet = fleet;
        }
    }

    private static BattleAPI battle;
    private static int battleId;
    private static final Map<Integer, Joiner> joiners = new LinkedHashMap<Integer, Joiner>();
    /** Joiner: battles we've had our part of (leader:battle), so it's never paid twice. */
    private static final Set<String> sharesPaid = new HashSet<String>();
    /** True while a battle is being fought (set by our combat plugin, cleared by any campaign frame). */
    static volatile boolean inCombat;
    private static long nextFight;
    /** Players we've told about our battle, to tell when it's over. */
    private static final Set<Integer> told = new HashSet<Integer>();
    /** Joins that came while we were still deploying: let in once our ships are out. */
    private static final Map<Integer, Object[]> queued = new LinkedHashMap<Integer, Object[]>();

    static Collection<Joiner> joiners() {
        return joiners.values();
    }

    private static void leaderFrame(Session s) {
        JointShares.frame(s); // a battle with joiners just ended: their parts of it
        if (!joiners.isEmpty()) {
            // Combat ended without our combat plugin seeing it end: what it noted of the enemy's losses is what's left.
            JointSpoils.combatEndedUnseen();
            finishJoiners(s);
        }
        JointCombat.Leader.active = null;
        for (Object[] q : queued.values()) {
            Session.PlayerMessage m = (Session.PlayerMessage) q[0];
            s.sendBattleMessage(m.from, msg("notyet").toString()); // the fighting stopped before they got in
        }
        queued.clear();
        CampaignFleetAPI me = Global.getSector().getPlayerFleet();
        BattleAPI b = me == null ? null : me.getBattle();
        if (battle != null && (b != battle || battle.isDone())) {
            battle = null;
            fightOver(s);
        }
        if (b == null || b.isDone()) return;
        if (b != battle) {
            battle = b;
            battleId = 1 + random.nextInt(Integer.MAX_VALUE - 1);
            nextFight = 0;
        }
        tellFight(s, false);
    }

    /** Combat began: make sure there's a battle id even if no campaign frame saw the battle. */
    static void combatStarted() {
        inCombat = true;
        if (battleId == 0) battleId = 1 + random.nextInt(Integer.MAX_VALUE - 1);
        nextFight = 0;
    }

    /** Every other player hears about our battle, and whether they can join yet. */
    static void tellFight(Session s, boolean live) {
        tellFight(s, live, live);
    }

    /** {@code ready}: we've deployed, so a joiner's ships can go straight in. */
    static void tellFight(Session s, boolean live, boolean ready) {
        long now = System.nanoTime();
        if (now - nextFight < 0) return;
        nextFight = now + FIGHT_NANOS;
        String text;
        try {
            JSONArray with = new JSONArray();
            for (Joiner jn : joiners.values()) with.put(jn.id);
            text = msg("fight").put("live", live).put("ready", live && ready).put("enemy", enemyName())
                    .put("with", with).put("sides", sides()).toString();
        } catch (Exception e) {
            return;
        }
        for (Integer id : s.getRemoteFleets().keySet()) {
            if (id == s.getMyId() || !s.isPlayerHere(id)) continue;
            s.sendBattleMessage(id, text);
            told.add(id);
        }
    }

    /** The next {@link #tellFight} goes out straight away. */
    static void tellFightSoon() {
        nextFight = 0;
    }

    private static void fightOver(Session s) {
        String text = msg("fightover").toString();
        for (Integer id : told) if (s.isPlayerHere(id)) s.sendBattleMessage(id, text);
        told.clear();
    }

    /**
     * Who's in our battle, side by side, as the other games know them: {"p": player} for a player's fleet, or
     * {"o": owner, "h": handle} for an NPC fleet of the world shown here. Fleets they can't know are left out.
     * Their games show the battle on their map with these ({@link BattleView}).
     */
    private static JSONArray sides() throws Exception {
        JSONArray out = new JSONArray();
        BattleAPI b = battle;
        if (b == null) {
            CampaignFleetAPI me = Global.getSector().getPlayerFleet();
            b = me == null ? null : me.getBattle();
        }
        if (b == null || b.isDone()) return out;
        int myId = Session.get().getMyId();
        for (int side = 1; side <= 2; side++) {
            JSONArray list = new JSONArray();
            for (CampaignFleetAPI f : side == 1 ? b.getSideOne() : b.getSideTwo()) {
                if (f.isPlayerFleet()) {
                    list.put(new JSONObject().put("p", myId));
                    continue;
                }
                int[] oh = NpcSync.ownerHandleOf(f);
                if (oh != null) list.put(new JSONObject().put("o", oh[0]).put("h", oh[1]));
            }
            out.put(list);
        }
        return out;
    }

    private static String enemyName() {
        try {
            BattleAPI b = battle;
            if (b == null) {
                CampaignFleetAPI me = Global.getSector().getPlayerFleet();
                b = me == null ? null : me.getBattle();
            }
            List<CampaignFleetAPI> enemies = b == null ? null : b.getNonPlayerSide();
            if (enemies != null && !enemies.isEmpty()) return enemies.get(0).getName();
        } catch (RuntimeException ignored) {
            // a generic name
        }
        return "a hostile fleet";
    }

    private static void toLeader(Session s, Session.PlayerMessage m, String k, JSONObject j) throws Exception {
        int b = j.optInt("b");
        boolean live = battleId != 0 && (inCombat || (battle != null && !battle.isDone()));
        boolean ours = live && (b == battleId || b == 0); // 0: "whatever you're fighting"
        if ("seen".equals(k)) {
            // Only once we're fighting: nothing to say in the battle dialog, they can't join yet.
            if (ours && inCombat && !joiners.containsKey(m.from)) {
                JointCombat.Leader.message(m.fromName + " is getting ready to join your battle");
            }
            return;
        }
        if ("cdeploy".equals(k) || "cpilot".equals(k) || "corders".equals(k)) {
            Joiner jn = joiners.get(m.from);
            JointCombat.Leader lead = JointCombat.Leader.active;
            if (jn == null || lead == null) return;
            if ("cpilot".equals(k)) lead.pilotShip(jn, j.optInt("id"));
            else if ("corders".equals(k)) lead.orders(jn, j.optJSONArray("list"));
            else if (j.has("ships")) {
                log.info("[MultiSector] " + m.fromName + " deploys " + j.optJSONArray("ships").length() + " ship(s) from their view");
                lead.bringIn(jn, j.optJSONArray("ships"));
            } else {
                log.info("[MultiSector] " + m.fromName + " has nothing to deploy from (no view): bringing in their fleet");
                lead.bringIn(jn);
            }
            return;
        }
        if ("cwho".equals(k)) {
            Joiner jn = joiners.get(m.from);
            JointCombat.Leader lead = JointCombat.Leader.active;
            if (jn != null && lead != null) lead.reannounce(jn, j.optJSONArray("ids"));
            return;
        }
        if ("retreat".equals(k)) {
            // They're leaving: out of the queue if they were waiting; their ships pull out if they're in.
            if (queued.remove(m.from) != null) JointCombat.Leader.message(m.fromName + " stopped waiting to join");
            Joiner jn = joiners.get(m.from);
            if (jn != null) {
                jn.retreat = true;
                JointCombat.Leader.message(m.fromName + " leaves the battle: their ships pull out");
            }
            return;
        }
        // join
        if (!ours) {
            s.sendBattleMessage(m.from, msg("nobattle", b).toString());
            return;
        }
        JointCombat.Leader lead = JointCombat.Leader.active;
        if (!inCombat || lead == null) {
            s.sendBattleMessage(m.from, msg("notyet").toString());
            return;
        }
        Joiner already = joiners.get(m.from);
        if (already != null) {
            // Asked again: a lost answer, a view that never opened, a join that timed out on their side, or they
            // left and came back. They get the whole battle again (start and every ship), or their view never
            // opens and nothing happens. Ships of theirs already in stay in; ships that went in once never go twice.
            if (already.retreat) {
                already.retreat = false;
                JointCombat.Leader.message(m.fromName + " is coming back into the battle");
            }
            s.sendBattleMessage(m.from, msg("joined").toString());
            lead.welcome(already);
            log.info("[MultiSector] " + m.fromName + " asked to join again: sent them the battle again");
            return;
        }
        if (!lead.isReady()) {
            boolean first = queued.put(m.from, new Object[]{m, j}) == null;
            s.sendBattleMessage(m.from, msg("wait").toString()); // again if they asked again
            if (first) JointCombat.Leader.message(m.fromName + " is waiting to join: deploy your ships and theirs follow");
            return;
        }
        admit(s, lead, m, j);
    }

    /** We've deployed: let in everyone who was waiting. */
    static void admitQueued(Session s) {
        JointCombat.Leader lead = JointCombat.Leader.active;
        if (lead == null) return;
        List<Object[]> waiting = new ArrayList<Object[]>(queued.values());
        queued.clear();
        for (Object[] q : waiting) {
            Session.PlayerMessage m = (Session.PlayerMessage) q[0];
            if (joiners.containsKey(m.from) || !s.isPlayerHere(m.from)) continue;
            try {
                admit(s, lead, m, (JSONObject) q[1]);
            } catch (Exception e) {
                log.warn("[MultiSector] couldn't let " + m.fromName + " into the battle", e);
            }
        }
    }

    private static void admit(Session s, JointCombat.Leader lead, Session.PlayerMessage m, JSONObject j) throws Exception {
        Joiner jn = new Joiner(m.from, m.fromName, ownFleet(m.from, m.fromName));
        if (!buildExact(jn, j.optString("fleet", ""), j.optString("pilot", ""))) {
            s.sendBattleMessage(m.from, msg("failed").toString());
            log.warn("[MultiSector] couldn't bring " + m.fromName + "'s fleet into the battle");
            return;
        }
        joiners.put(m.from, jn);
        JointShares.joined(m.from, m.fromName, jn.fleet); // the game shares the battle's rewards with them, as with allies
        s.sendBattleMessage(m.from, msg("joined").toString());
        lead.welcome(jn);
        log.info("[MultiSector] " + m.fromName + " joined the battle with " + jn.toOwner.size() + " ships");
    }

    /** A fleet for a joiner's ships, outside any location and any battle. */
    private static CampaignFleetAPI ownFleet(int id, String name) {
        CampaignFleetAPI puppet = PuppetManager.fleetOf(id);
        String faction = puppet != null && puppet.getFaction() != null ? puppet.getFaction().getId() : Factions.PLAYER;
        CampaignFleetAPI f = Global.getFactory().createEmptyFleet(faction, name + "'s fleet", true);
        f.setNoFactionInName(true);
        return f;
    }

    /** The joiner's exact fleet: ships, loadouts, officers, readiness, damage. */
    private static boolean buildExact(Joiner jn, String json, String pilot) {
        List<String> skipped = new ArrayList<String>();
        List<FleetMemberAPI> built = new ArrayList<FleetMemberAPI>();
        List<JSONObject> source = new ArrayList<JSONObject>();
        FleetMemberAPI flagship = null;
        try {
            JSONArray ships = new JSONObject(json).getJSONArray("ships");
            for (int i = 0; i < ships.length(); i++) {
                JSONObject sj = ships.getJSONObject(i);
                FleetMemberAPI m = ShipJson.buildShip(sj, skipped);
                if (m == null) continue;
                JSONObject captain = sj.optJSONObject("captain");
                if (captain != null) {
                    PersonAPI p = Global.getFactory().createPerson();
                    p.setFaction(jn.fleet.getFaction().getId());
                    ShipJson.applyPerson(p, p.getStats(), captain, null);
                    m.setCaptain(p);
                }
                built.add(m);
                source.add(sj);
                if (sj.optBoolean("flagship")) flagship = m;
            }
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't rebuild " + jn.name + "'s fleet for the battle", e);
            return false;
        }
        if (built.isEmpty()) return false;
        FleetDataAPI data = jn.fleet.getFleetData();
        for (int i = 0; i < built.size(); i++) {
            FleetMemberAPI m = built.get(i);
            JSONObject sj = source.get(i);
            data.addFleetMember(m);
            m.getRepairTracker().setCR((float) sj.optDouble("cr", m.getRepairTracker().getMaxCR()));
            m.getStatus().setHullFraction((float) sj.optDouble("hullFraction", 1));
            if (sj.optBoolean("mothballed")) m.getRepairTracker().setMothballed(true);
            m.setAlly(true); // another player's ship: we don't command it (JointCombat.PLAYER_TAG)
            String owner = sj.optString("id", "");
            jn.toOwner.put(m.getId(), owner);
            jn.names.put(m.getId(), m.getShipName());
            if (!owner.isEmpty() && owner.equals(pilot)) jn.pilotPuppetId = m.getId();
        }
        if (flagship == null) flagship = built.get(0);
        data.setFlagship(flagship);
        if (flagship.getCaptain() != null && !flagship.getCaptain().isDefault()) jn.fleet.setCommander(flagship.getCaptain());
        data.setSyncNeeded();
        if (!skipped.isEmpty()) log.info("[MultiSector] " + jn.name + "'s fleet is missing " + skipped + " here (mods?)");
        return true;
    }

    /** The engagement is over: each joiner gets what happened to their ships. */
    static void finishJoiners(Session s) {
        // Anyone still waiting to come in: this engagement is over, they won't.
        for (Integer waiting : new ArrayList<Integer>(queued.keySet())) {
            try {
                s.sendBattleMessage(waiting, msg("nobattle").toString());
            } catch (RuntimeException ignored) {
                // gone
            }
        }
        queued.clear();
        for (Joiner jn : joiners.values()) {
            try {
                JSONArray lost = new JSONArray();
                JSONArray destroyed = new JSONArray();
                JSONArray ships = new JSONArray();
                int back = 0;
                for (Map.Entry<String, String> e : jn.lastState.entrySet()) {
                    String owner = e.getKey();
                    String state = e.getValue();
                    if ("destroyed".equals(state) || "disabled".equals(state)) {
                        lost.put(owner);
                        if ("destroyed".equals(state)) destroyed.put(owner);
                        continue;
                    }
                    float[] hc = jn.lastHullCr.get(owner);
                    if (hc == null) continue; // never deployed: as it was
                    ships.put(new JSONObject().put("id", owner).put("hull", hc[0]).put("cr", hc[1]));
                    back++;
                }
                JSONObject result = msg("result").put("lost", lost).put("destroyed", destroyed).put("ships", ships);
                JSONObject wreck = JointSpoils.wreckSpot(); // where their lost ships wait
                if (wreck != null) result.put("wreck", wreck);
                s.sendBattleMessage(jn.id, result.toString());
                log.info("[MultiSector] " + jn.name + "'s part in the battle: " + lost.length() + " ships lost, "
                        + back + " came back");
            } catch (Exception e) {
                log.warn("[MultiSector] couldn't report the battle to " + jn.name, e);
            }
        }
        joiners.clear();
    }

    private static void leaderLost(int id) {
        queued.remove(id);
        Joiner jn = joiners.remove(id);
        told.remove(id);
        JointCombat.Leader lead = JointCombat.Leader.active;
        if (jn != null && lead != null) {
            lead.retreat(jn); // nobody to report back to: their ships pull out
            JointCombat.Leader.message(jn.name + " left the game; their ships pull out");
        }
    }

    /** Into the leader's battle dialog. */
    private static void say(String text) {
        CampaignUIAPI ui = Global.getSector().getCampaignUI();
        InteractionDialogAPI d = ui == null ? null : ui.getCurrentInteractionDialog();
        if (d != null && d.getTextPanel() != null) d.getTextPanel().addPara(text);
        else if (ui != null) ui.addMessage(text);
    }

    /** How each of a joiner's ships is doing right now; also kept for the result. */
    static JSONArray status(CombatEngineAPI engine, Joiner jn) throws Exception {
        Map<String, ShipAPI> byId = new HashMap<String, ShipAPI>();
        for (ShipAPI ship : engine.getShips()) {
            FleetMemberAPI m = ship.getFleetMember();
            if (m == null || ship.getParentStation() != null) continue;
            ShipAPI had = byId.get(m.getId());
            if (had == null || (had.isHulk() && !ship.isHulk())) byId.put(m.getId(), ship);
        }
        Set<String> destroyed = new HashSet<String>();
        Set<String> disabled = new HashSet<String>();
        Set<String> retreated = new HashSet<String>();
        for (int owner = 0; owner <= 1; owner++) {
            CombatFleetManagerAPI fm = engine.getFleetManager(owner);
            if (fm == null) continue;
            for (FleetMemberAPI m : fm.getDestroyedCopy()) destroyed.add(m.getId());
            for (FleetMemberAPI m : fm.getDisabledCopy()) disabled.add(m.getId());
            for (FleetMemberAPI m : fm.getRetreatedCopy()) retreated.add(m.getId());
        }
        JSONArray a = new JSONArray();
        for (Map.Entry<String, String> e : jn.toOwner.entrySet()) {
            String id = e.getKey();
            String owner = e.getValue();
            ShipAPI ship = byId.get(id);
            String state;
            if (destroyed.contains(id)) state = "destroyed";
            else if (disabled.contains(id)) state = "disabled";
            else if (retreated.contains(id)) state = "retreated";
            else if (ship == null) state = "reserve";
            else if (ship.isHulk() || !ship.isAlive()) state = "disabled";
            else if (ship.isRetreating()) state = "retreating";
            else state = "fighting";
            if (!owner.isEmpty()) {
                jn.lastState.put(owner, state);
                if (ship != null && ship.isAlive() && !ship.isHulk()) {
                    jn.lastHullCr.put(owner, new float[]{ship.getHullLevel(), ship.getCurrentCR()});
                }
            }
            JSONObject o = new JSONObject().put("id", owner).put("name", jn.names.get(id)).put("state", state);
            if (ship != null && ship.isAlive()) o.put("hull", ship.getHullLevel()).put("cr", ship.getCurrentCR());
            a.put(o);
        }
        return a;
    }

    // ================================================================ joiner

    private enum Phase { NONE, ASKED, JOINING, IN, DONE }

    /** A battle another player is in, as they last told us. */
    static final class Fight {
        boolean live;
        /** The leader's ships are deployed: a joiner's go straight in. */
        boolean ready;
        String enemy = "a hostile fleet";
        int b;
        long heard;
        /** Players fighting in it with them. */
        Set<Integer> with = new HashSet<Integer>();
        /** Who's on each side ({@link #sides}), or null from an older version. */
        JSONArray sides;
        /** The battle number that's been fought (in combat) at least once; 0 if none yet. */
        int foughtB;
    }

    /** Battles other players are in right now, by player. */
    private static final Map<Integer, Fight> fights = new HashMap<Integer, Fight>();

    private static Phase phase = Phase.NONE;
    /** A join request with no word back for this long goes back to the join screen. */
    private static final long JOIN_ANSWER_NANOS = 15_000_000_000L;
    /** Let in, but no battle view started after this long: ask the leader again. */
    private static final long VIEW_ASK_NANOS = 8_000_000_000L;
    /** We left a battle our ships may be in: its result is still ours, from that leader, when it comes. */
    private static int resultFrom = -1;
    private static long resultSince;
    private static int leader = -1;
    private static String leaderName = "";
    private static int joinBattle;
    private static String enemy = "";
    private static long lastHeard;
    /** The leader's battle start reached us since we last asked to join. */
    private static boolean cstartSeen;
    private static JoinDialog open;
    /** The ship we'll pilot (our member id), or null for none. */
    private static String pilotId;
    /** Our member id -> what we last told the player about it. */
    private static final Map<String, String> shown = new HashMap<String, String>();
    /** A view about to open: the fleet standing in as "the enemy" for the game's battle start, and its set-up. */
    private static CampaignFleetAPI viewDummy;
    private static JointCombat.MirrorCreation viewCreation;

    /** The battle this player is in, if we've heard about it lately. */
    /** The players we've heard are in a battle (some may be stale: check with {@link #fightOf}). */
    static Set<Integer> fightLeaders() {
        return new HashSet<Integer>(fights.keySet());
    }

    static Fight fightOf(int player) {
        Fight f = fights.get(player);
        if (f == null || System.nanoTime() - f.heard > FIGHT_STALE_NANOS) return null;
        return f;
    }

    /** Sets up joining this player's battle. False if we're already in one. */
    private static boolean prepare(int leaderId, String name, String enemyName) {
        if ((phase == Phase.JOINING || phase == Phase.IN) && !stale()) return false;
        leader = leaderId;
        leaderName = name;
        Fight f = fightOf(leaderId);
        joinBattle = f != null ? f.b : 0; // 0: whatever they're fighting
        enemy = enemyName != null ? enemyName : f != null ? f.enemy : "a hostile fleet";
        lastHeard = System.nanoTime();
        shown.clear();
        return true;
    }

    /**
     * We ran into a fleet someone is already dealing with: offer to join
     * their battle. Switches the dialog over to the join dialog.
     */
    static void offerToJoin(InteractionDialogAPI dialog, int leaderId, String name, String enemyName) {
        if (!prepare(leaderId, name, enemyName)) {
            dialog.getTextPanel().addPara("You're already part of a battle.");
            return;
        }
        JoinDialog jd = new JoinDialog();
        dialog.setPlugin(jd);
        jd.init(dialog);
    }

    /**
     * Clicking a player who's in a battle, leading it or fighting in it with
     * someone: the join dialog for that battle (its leader's) instead of a
     * hail. Null if they aren't in one.
     */
    static InteractionDialogPlugin joinDialogFor(int clicked) {
        int leaderId = clicked;
        if (fightOf(clicked) == null) {
            for (Map.Entry<Integer, Fight> e : fights.entrySet()) {
                Fight lf = fightOf(e.getKey());
                if (lf != null && lf.live && lf.with.contains(clicked) && e.getKey() != Session.get().getMyId()) {
                    leaderId = e.getKey();
                    break;
                }
            }
        }
        Fight f = fightOf(leaderId);
        if (f == null || !prepare(leaderId, Session.get().playerName(leaderId), f.enemy)) return null;
        return new JoinDialog();
    }

    private static void toJoiner(Session s, Session.PlayerMessage m, String k, JSONObject j) throws Exception {
        int b = j.optInt("b");
        if ("fight".equals(k)) {
            Fight f = fights.get(m.from);
            if (f == null) fights.put(m.from, f = new Fight());
            f.live = j.optBoolean("live");
            f.ready = j.optBoolean("ready", f.live);
            f.enemy = j.optString("enemy", f.enemy);
            f.b = b;
            f.with.clear();
            JSONArray with = j.optJSONArray("with");
            for (int i = 0; with != null && i < with.length(); i++) f.with.add(with.optInt(i));
            f.sides = j.optJSONArray("sides");
            if (f.live) f.foughtB = b;
            f.heard = System.nanoTime();
            if (m.from == leader && (phase == Phase.ASKED || phase == Phase.JOINING)) joinBattle = b;
            // The leader's battle goes on: while we wait to be let in, or while they count us in it, that's word
            // from it. Without this, waiting for them to deploy timed out and "kicked" us.
            if (m.from == leader && f.live && (b == joinBattle || joinBattle == 0)
                    && (phase == Phase.JOINING || (phase == Phase.IN && f.with.contains(s.getMyId())))) {
                lastHeard = f.heard;
            }
            return;
        }
        if ("fightover".equals(k)) {
            fights.remove(m.from);
            return;
        }
        if ("share".equals(k)) {
            if (sharesPaid.add(m.from + ":" + b)) JointShares.received(m.fromName, j);
            return;
        }
        if ("spoils".equals(k)) {
            JointSpoils.leftovers(m.fromName, j);
            refresh();
            return;
        }
        if ("result".equals(k) && resultFrom == m.from && System.nanoTime() - resultSince < 30L * 60L * 1_000_000_000L) {
            resultFrom = -1; // the battle we left: what happened to our ships comes home anyway
            applyResult(j);
            return;
        }
        if (m.from != leader) return; // not ours
        if (joinBattle == 0 && "joined".equals(k)) joinBattle = b; // we asked to join "whatever they're fighting"
        if (b != joinBattle && joinBattle != 0) return;
        lastHeard = System.nanoTime();
        if ("joined".equals(k) && phase == Phase.JOINING) {
            phase = Phase.IN;
            if (!MultiSectorConfig.isJointBattleView()) bringUsIn(); // no view to catch up first
            say2("You've joined " + leaderName + "'s battle. Your ships arrive at their side of the battlefield."
                    + (MultiSectorConfig.isJointBattleView() ? " A view of it opens here and you fly your chosen ship;"
                    + " your other ships fight under the battle AI." : " Your ships fight under the battle AI."));
        } else if ("wait".equals(k) && phase == Phase.JOINING) {
            say2(leaderName + " is still deploying their fleet. Your ships go in as soon as theirs are out...");
        } else if ("notyet".equals(k) && phase == Phase.JOINING) {
            phase = Phase.ASKED;
            say2(leaderName + " hasn't started the fighting yet. You can join as soon as it begins.");
        } else if (("nobattle".equals(k) || "failed".equals(k)) && (phase == Phase.JOINING || phase == Phase.ASKED)) {
            phase = Phase.DONE;
            say2("nobattle".equals(k) ? leaderName + " isn't in a battle (any more). Your fleet is as it was."
                    : "left".equals(j.optString("why")) ? "You left " + leaderName + "'s battle; it goes on without you."
                    : "Your fleet couldn't be brought into " + leaderName + "'s battle. Your fleet is as it was.");
        } else if ("status".equals(k) && (phase == Phase.IN || phase == Phase.JOINING)) {
            phase = Phase.IN;
            showStatus(j.optJSONArray("ships"));
        } else if ("cstart".equals(k) && phase == Phase.IN) {
            cstartSeen = true;
            if (JointCombat.isViewing()) return; // the start again (we asked twice): the view we have is it
            JointCombat.pending.clear();
            openView((float) j.optDouble("w", 20000), (float) j.optDouble("h", 20000), j.optJSONArray("objs"));
        } else if ("cship".equals(k) || "cgone".equals(k) || "csys".equals(k) || "carmor".equals(k) || "cobj".equals(k)) {
            if (phase == Phase.IN) JointCombat.pending.add(j); // the view picks them up when it opens
        } else if ("cend".equals(k)) {
            JointCombat.Mirror v = JointCombat.view;
            if (v != null) v.end();
        } else if ("result".equals(k) && phase != Phase.NONE && phase != Phase.DONE) {
            phase = Phase.DONE;
            JointCombat.Mirror v = JointCombat.view;
            if (v != null) v.end();
            applyResult(j);
        }
        refresh();
    }

    /** The leader's combat is under way and we're in it: open our view of it, from the join dialog. */
    private static void openView(float w, float h, org.json.JSONArray objectives) {
        if (!MultiSectorConfig.isJointBattleView()) return;
        CampaignFleetAPI me = Global.getSector().getPlayerFleet();
        if (open == null || open.dialog == null || me == null) {
            // Nothing to open the view from. Our ships stay out rather than all going in for us.
            log.warn("[MultiSector] the join dialog closed before " + leaderName + "'s battle view could open; our ships stay out");
            say2("Couldn't open the battle view (the join dialog was closed). Your ships stay out of this one.");
            return;
        }
        try {
            JointCombat.viewOpening = System.nanoTime();
            viewCreation = new JointCombat.MirrorCreation(leader, w, h, objectives);
            viewDummy = Global.getFactory().createEmptyFleet(Factions.NEUTRAL, leaderName + "'s battle", true);
            open.dialog.startBattle(new BattleCreationContext(me, FleetGoal.ATTACK, viewDummy, FleetGoal.ATTACK));
            say2("Opening the battle view...");
        } catch (RuntimeException e) {
            viewCreation = null;
            viewDummy = null;
            JointCombat.viewOpening = 0;
            log.warn("[MultiSector] couldn't open the battle view; our ships stay out", e);
            say2("Couldn't open a view of the battle. Your ships stay out of this one (set \"jointBattleView\": false"
                    + " to fight without the view).");
        }
    }

    /** Our ships can go into the leader's battle now. */
    private static void bringUsIn() {
        log.info("[MultiSector] no battle view (jointBattleView is off): asking " + leaderName + " to bring our fleet in"
                + JointCombat.where());
        Session.get().sendBattleMessage(leader, msg("cdeploy", joinBattle).toString());
    }

    /** The set-up for our battle view, once, if that's the battle starting. */
    static BattleCreationPlugin viewFor(SectorEntityToken opponent) {
        if (viewCreation == null || opponent != viewDummy) return null;
        BattleCreationPlugin c = viewCreation;
        viewCreation = null;
        viewDummy = null;
        return c;
    }

    private static void joinerLost(int id) {
        fights.remove(id);
        if (id != leader || phase == Phase.NONE || phase == Phase.DONE) return;
        boolean wasIn = phase == Phase.JOINING || phase == Phase.IN;
        phase = Phase.DONE;
        JointCombat.Mirror v = JointCombat.view;
        if (v != null) v.end();
        say2(leaderName + " left the game" + (wasIn ? " before the battle ended" : "") + ". Your fleet is as it was.");
        refresh();
    }

    /** We think we're in a battle, but its leader has gone quiet: we're not, any more. */
    private static boolean stale() {
        return JointCombat.view == null && System.nanoTime() - lastHeard > STALE_JOIN_NANOS;
    }

    private static void joinerFrame(Session s) {
        if ((phase == Phase.JOINING || phase == Phase.IN) && stale()) {
            // No word from the leader for a while (their battle ended without a result reaching us, or we were
            // pulled away). Without this, clicking them only ever offered a hail.
            log.info("[MultiSector] no word from " + leaderName + "'s battle for a while: leaving it");
            // Tell them, so they don't keep us as a joiner who never answers; any of our ships in it pull out,
            // and what happened to them still comes back if the battle reports.
            s.sendBattleMessage(leader, msg("retreat", joinBattle).toString());
            resultFrom = leader;
            resultSince = System.nanoTime();
            Fight f = fightOf(leader);
            // Still fighting: back to the join screen, to join again from here.
            phase = open == null ? Phase.NONE : f != null && f.live ? Phase.ASKED : Phase.DONE;
            say2(leaderName + "'s battle went quiet: you're out of it. You can join again if it's still going;"
                    + " anything that happened to your ships comes back when it ends.");
            refresh();
        }
        if (open == null) {
            if (phase == Phase.DONE || phase == Phase.ASKED) phase = Phase.NONE;
            return;
        }
        CampaignUIAPI ui = Global.getSector().getCampaignUI();
        InteractionDialogAPI d = ui == null ? null : ui.getCurrentInteractionDialog();
        if (d == null || d.getPlugin() != open) {
            // Closed some other way. A battle we joined still reports back; we apply it whenever it comes.
            open = null;
            JointSpoils.offerOnMap();
            if (phase == Phase.ASKED || phase == Phase.DONE) phase = Phase.NONE;
        }
    }

    /** Only changes: a ship deploying, retreating or going down, or its hull dropping by a fifth. */
    private static void showStatus(JSONArray ships) {
        for (int i = 0; ships != null && i < ships.length(); i++) {
            JSONObject o = ships.optJSONObject(i);
            if (o == null) continue;
            String state = o.optString("state");
            int hull = (int) Math.round(o.optDouble("hull", -1) * 100);
            String key = state + (hull >= 0 ? "|" + (hull / 20) : "");
            String old = shown.put(o.optString("id"), key);
            if (key.equals(old) || (old == null && "reserve".equals(state))) continue;
            String name = o.optString("name", "a ship");
            String text;
            if ("fighting".equals(state)) text = name + ": fighting, " + hull + "% hull";
            else if ("retreating".equals(state)) text = name + ": retreating, " + hull + "% hull";
            else if ("retreated".equals(state)) text = name + ": retreated safely";
            else if ("disabled".equals(state)) text = name + ": disabled";
            else if ("destroyed".equals(state)) text = name + ": destroyed";
            else text = name + ": held in reserve";
            say2(text);
        }
    }

    /** What the battle did to our ships, onto our real fleet. */
    private static void applyResult(JSONObject j) {
        CampaignFleetAPI me = Global.getSector().getPlayerFleet();
        if (me == null) return;
        FleetDataAPI data = me.getFleetData();
        Set<String> lost = new HashSet<String>();
        JSONArray la = j.optJSONArray("lost");
        for (int i = 0; la != null && i < la.length(); i++) lost.add(la.optString(i));
        Set<String> destroyed = new HashSet<String>();
        JSONArray da = j.optJSONArray("destroyed");
        for (int i = 0; da != null && i < da.length(); i++) destroyed.add(da.optString(i));
        List<FleetMemberAPI> wrecks = new ArrayList<FleetMemberAPI>();
        Map<String, JSONObject> after = new HashMap<String, JSONObject>();
        JSONArray sa = j.optJSONArray("ships");
        for (int i = 0; sa != null && i < sa.length(); i++) {
            JSONObject o = sa.optJSONObject(i);
            if (o != null) after.put(o.optString("id"), o);
        }
        List<FleetMemberAPI> members = data.getMembersListCopy();
        int left = 0;
        for (FleetMemberAPI m : members) if (!m.isFighterWing() && !lost.contains(m.getId())) left++;
        FleetMemberAPI flag = me.getFlagship();
        boolean saved = false;
        if (left == 0 && flag != null) {
            lost.remove(flag.getId()); // never leave a player with no fleet
            saved = true;
        }
        List<String> lostNames = new ArrayList<String>();
        boolean flagLost = false;
        for (FleetMemberAPI m : members) {
            if (lost.contains(m.getId())) {
                lostNames.add(m.getShipName() + " (" + m.getHullSpec().getHullName() + ")");
                if (m == flag) flagLost = true;
                data.removeFleetMember(m);
                wrecks.add(m);
                continue;
            }
            JSONObject o = after.get(m.getId());
            if (o != null) {
                m.getStatus().setHullFraction((float) Math.max(0.01, o.optDouble("hull", m.getStatus().getHullFraction())));
                m.getRepairTracker().setCR((float) o.optDouble("cr", m.getRepairTracker().getCR()));
            }
        }
        if (saved && flag != null) {
            flag.getStatus().setHullFraction(0.1f);
            flag.getRepairTracker().setCR(0f);
        }
        if (flagLost) {
            data.ensureHasFlagship();
            FleetMemberAPI nf = me.getFlagship();
            if (nf != null) nf.setCaptain(Global.getSector().getPlayerPerson());
        }
        data.setSyncNeeded();
        me.forceSync();
        say2(lostNames.isEmpty()
                ? "The battle is over. All your ships came back."
                : "The battle is over. Lost: " + join(lostNames) + ".");
        JointSpoils.ownLost(leaderName, wrecks, destroyed, j.optJSONObject("wreck"));
        String recover = JointSpoils.summary();
        if (recover != null) say2(recover);
        if (open == null) JointSpoils.offerOnMap();
        if (saved) say2("Every ship went down, but your flagship limped away, barely holding together.");
        if (flagLost && !saved && me.getFlagship() != null) {
            say2("Your flagship was lost; you've moved to " + me.getFlagship().getShipName() + ".");
        }
        log.info("[MultiSector] " + leaderName + "'s battle: lost " + lostNames.size() + " ships");
    }

    private static String join(List<String> parts) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) b.append(", ");
            b.append(parts.get(i));
        }
        return b.toString();
    }

    private static void say2(String text) {
        if (open != null && open.dialog != null) {
            open.dialog.getTextPanel().addPara(text);
        } else {
            CampaignUIAPI ui = Global.getSector().getCampaignUI();
            if (ui != null) ui.addMessage(text);
        }
    }

    private static void refresh() {
        if (open != null) open.menu();
    }

    private static void reset() {
        BattleView.releaseAll();
        forget();
    }

    /** Another character took over this copy: offers kept in it were the previous one's. */
    public static void dropOffers() {
        JointSpoils.drop();
    }

    /** A save loaded: recovery offers still open in it come back. */
    public static void restoreOffers() {
        JointSpoils.forget(); // only here: a session ending keeps them (they're our ships)
        JointSpoils.restore();
    }

    /** A save is loading (or the session ended): nothing carries over. */
    public static void forget() {
        joiners.clear();
        JointShares.forget();
        told.clear();
        queued.clear();
        fights.clear();
        BattleView.forget();
        battle = null;
        battleId = 0;
        inCombat = false;
        JointCombat.Leader.active = null;
        phase = Phase.NONE;
        open = null;
        leader = -1;
        shown.clear();
        viewCreation = null;
        viewDummy = null;
        JointCombat.viewOpening = 0;
        JointCombat.pending.clear();
    }

    /** The joiner's dialog: waiting for the fight to start, joining, watching, and the outcome. */
    private static final class JoinDialog implements InteractionDialogPlugin {
        InteractionDialogAPI dialog;
        private boolean quietOffered;
        /** When we asked to join (nanoTime), or 0. */
        private long joinSentAt;
        /** What we last showed about the leader's battle: 0 over/unknown, 1 not fighting yet, 2 fighting. */
        private int shownState = -1;
        /** Our last join request, to ask again with if the battle view never comes. */
        private String joinText;
        private int viewAsks;

        public void init(InteractionDialogAPI dialog) {
            this.dialog = dialog;
            open = this;
            phase = Phase.ASKED;
            CampaignFleetAPI me = Global.getSector().getPlayerFleet();
            pilotId = me != null && me.getFlagship() != null ? me.getFlagship().getId() : null;
            dialog.getTextPanel().addPara(leaderName + " is in a battle with " + enemy + ".");
            dialog.getTextPanel().addPara("You can bring your fleet in once the fighting has begun: your ships "
                    + "arrive as reinforcements on " + leaderName + "'s side, on their game. What happens to them is real: "
                    + "ships lost are lost, and damage stays."
                    + (MultiSectorConfig.isJointBattleView()
                    ? " You fly one ship yourself in a live view of the battle; the rest fight under the battle AI."
                    : " They fight under the battle AI, and you can leave the battle at any time."));
            Session.get().sendBattleMessage(leader, msg("seen", joinBattle).toString());
            shownState = fightState();
            dialog.getTextPanel().addPara(describe(shownState, -1));
            menu();
        }

        /** 0 over/unknown, 1 not fighting yet, 2 fighting but still deploying, 3 fighting. */
        private int fightState() {
            Fight f = fightOf(leader);
            return f == null ? 0 : !f.live ? 1 : f.ready ? 3 : 2;
        }

        private String describe(int st, int was) {
            if (st == 3) return was == 2 ? leaderName + "'s ships are out. You can join now."
                    : "The fighting has begun. You can join now.";
            if (st == 2) return leaderName + " has started the battle and is deploying their fleet. You can join now:"
                    + " your ships go in as soon as theirs are out.";
            if (st == 1) return was >= 2 ? "That engagement is over; " + leaderName
                    + " is deciding what to do next. You can join if they fight again."
                    : "They haven't started fighting yet. Wait here: you can join once the battle begins.";
            return was < 0 ? "You haven't heard from " + leaderName + " about it yet. Wait a moment."
                    : leaderName + "'s battle is over.";
        }

        void menu() {
            OptionPanelAPI op = dialog.getOptionPanel();
            op.clearOptions();
            if (phase == Phase.ASKED) {
                if (fightState() >= 2) {
                    op.addOption("Join " + leaderName + "'s battle", "join");
                    if (MultiSectorConfig.isJointBattleView()) op.addOption("Ship you'll pilot: " + pilotName(), "pick");
                }
                op.addOption("Leave", "out");
                dialog.setOptionOnEscape("Leave", "out");
            } else if (phase == Phase.JOINING || phase == Phase.IN) {
                op.addOption("Leave the battle (your ships pull out)", "quit");
            } else {
                if (phase == Phase.DONE && JointSpoils.hasAny() && !JointSpoils.anchored()) {
                    op.addOption("Recover ships (" + JointSpoils.count() + ")", "recover");
                    op.addOption("Leave (ships not recovered are lost)", "leave");
                } else {
                    op.addOption("Leave", "leave");
                }
                dialog.setOptionOnEscape("Leave", "leave");
            }
        }

        private String pilotName() {
            CampaignFleetAPI me = Global.getSector().getPlayerFleet();
            if (me == null || pilotId == null) return "none";
            for (FleetMemberAPI m : me.getFleetData().getMembersListCopy()) {
                if (m.getId().equals(pilotId)) return m.getShipName() + " (" + m.getHullSpec().getHullName() + ")";
            }
            return "none";
        }

        public void optionSelected(String optionText, Object optionData) {
            Session s = Session.get();
            String id = String.valueOf(optionData);
            if ("join".equals(id) && phase == Phase.ASKED) {
                CampaignFleetAPI me = Global.getSector().getPlayerFleet();
                try {
                    joinText = msg("join", joinBattle)
                            .put("fleet", FleetLocks.exactCopy(me).toString())
                            .put("pilot", MultiSectorConfig.isJointBattleView() && pilotId != null ? pilotId : "")
                            .toString();
                    s.sendBattleMessage(leader, joinText);
                    phase = Phase.JOINING;
                    joinSentAt = System.nanoTime();
                    cstartSeen = false;
                    viewAsks = 0;
                    quietOffered = false;
                    // Back into a battle we left: its result is handled as this join's, which also ends the dialog.
                    if (resultFrom == leader) resultFrom = -1;
                    dialog.getTextPanel().addPara("Your fleet moves in to support " + leaderName + "...");
                } catch (Exception e) {
                    dialog.getTextPanel().addPara("Couldn't send your fleet's details.");
                    phase = Phase.DONE;
                }
            } else if ("pick".equals(id) && phase == Phase.ASKED) {
                pickPilot();
                return;
            } else if ("out".equals(id)) {
                phase = Phase.NONE;
                open = null;
                dialog.dismiss();
                return;
            } else if ("quit".equals(id) && (phase == Phase.JOINING || phase == Phase.IN)) {
                // Out at once, whatever the leader's battle is doing: our ships pull out of it, and what happened
                // to them so far still comes back when the battle ends.
                s.sendBattleMessage(leader, msg("retreat", joinBattle).toString());
                JointCombat.Mirror v = JointCombat.view;
                if (v != null) v.end();
                resultFrom = leader;
                resultSince = System.nanoTime();
                phase = Phase.NONE;
                log.info("[MultiSector] left " + leaderName + "'s battle");
                Session.get().notice("You left " + leaderName + "'s battle. Any of your ships in it pull out; "
                        + "what happened to them comes back when it ends.");
                open = null;
                dialog.dismiss();
                return;
            } else if ("recover".equals(id)) {
                JointSpoils.pick(dialog, new Runnable() {
                    public void run() {
                        menu();
                    }
                });
                return;
            } else if ("leave".equals(id)) {
                if (phase == Phase.DONE) {
                    phase = Phase.NONE;
                    if (!JointSpoils.anchored()) JointSpoils.leave(); // in the wreckage, they keep
                }
                open = null;
                dialog.dismiss();
                return;
            }
            menu();
        }

        private void pickPilot() {
            CampaignFleetAPI me = Global.getSector().getPlayerFleet();
            if (me == null) return;
            List<FleetMemberAPI> pool = new ArrayList<FleetMemberAPI>();
            for (FleetMemberAPI m : me.getFleetData().getMembersListCopy()) {
                if (!m.isFighterWing() && !m.getRepairTracker().isMothballed()) pool.add(m);
            }
            dialog.showFleetMemberPickerDialog("The ship you'll pilot in the battle", "Pilot this one", "Cancel",
                    3, 7, 58f, true, false, pool, new FleetMemberPickerListener() {
                        public void pickedFleetMembers(List<FleetMemberAPI> members) {
                            if (members != null && !members.isEmpty()) pilotId = members.get(0).getId();
                            menu();
                        }

                        public void cancelledFleetMemberPicking() {
                            menu();
                        }
                    });
        }

        public void optionMousedOver(String optionText, Object optionData) {
        }

        public void advance(float amount) {
            // Asked to join, and no word at all: back to the start, to ask again (or leave).
            if (phase == Phase.JOINING && joinSentAt != 0 && System.nanoTime() - joinSentAt > JOIN_ANSWER_NANOS
                    && System.nanoTime() - lastHeard > JOIN_ANSWER_NANOS) {
                joinSentAt = 0;
                phase = Phase.ASKED;
                // Out of their queue too, or they'd let us in later while we're no longer waiting for it.
                Session.get().sendBattleMessage(leader, msg("retreat", joinBattle).toString());
                log.info("[MultiSector] no answer to our join from " + leaderName + "; back to the join screen");
                dialog.getTextPanel().addPara("No answer from " + leaderName + "'s battle. You can try joining again, or leave.");
                shownState = fightState();
                menu();
            }
            if (phase == Phase.ASKED) {
                int st = fightState();
                if (st != shownState) {
                    dialog.getTextPanel().addPara(describe(st, shownState));
                    shownState = st;
                    menu();
                }
            }
            // Let in, but the battle's start never reached us (or came while we weren't ready for it): no view, and
            // nothing ever happens. Ask again; the leader sends the battle again.
            long now = System.nanoTime();
            if (phase == Phase.IN && MultiSectorConfig.isJointBattleView() && !cstartSeen && !JointCombat.isViewing()
                    && joinText != null && now - joinSentAt > VIEW_ASK_NANOS) {
                joinSentAt = now;
                if (viewAsks < 3) {
                    viewAsks++;
                    Session.get().sendBattleMessage(leader, joinText);
                    log.info("[MultiSector] no view of " + leaderName + "'s battle yet: asking again (" + viewAsks + ")");
                } else if (viewAsks == 3) {
                    viewAsks++;
                    dialog.getTextPanel().addPara("The view of " + leaderName + "'s battle hasn't come. Leave the battle"
                            + " and join again, or wait here for it to end.");
                }
            }
            if (!quietOffered && (phase == Phase.JOINING || phase == Phase.IN)
                    && System.nanoTime() - lastHeard > QUIET_NANOS) {
                quietOffered = true;
                menu();
            }
        }

        /** Back from the battle view. The result comes from the leader, not from this. */
        public void backFromEngagement(EngagementResultAPI battleResult) {
            dialog.getTextPanel().addPara(phase == Phase.DONE
                    ? "You're back from the battle."
                    : "You're back from the battle view; waiting for " + leaderName + "'s battle to wrap up...");
            menu();
        }

        public Object getContext() {
            return null;
        }

        public Map<String, MemoryAPI> getMemoryMap() {
            return new HashMap<String, MemoryAPI>();
        }
    }
}
