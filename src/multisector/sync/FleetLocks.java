package multisector.sync;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignEventListener.FleetDespawnReason;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.FleetDataAPI;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import multisector.character.ShipJson;
import multisector.net.FleetState;
import multisector.net.Session;
import org.apache.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Locks on NPC fleets that a player is interacting with, so the fleet stays
 * put on every game and only one player deals with it at a time.
 *
 * <p>The fleet belongs to the owner's world (see {@link NpcSync}): the host,
 * or whichever friend's world the others follow there. Messages travel on
 * the lock channel of PLAYER_MSG, through the host.
 *
 * <p><b>Owner:</b> a follower asks for a fleet ({@code claim}). If nobody else
 * has it, the owner freezes it (AI off, held in place) and answers with its
 * exact copy: every ship's loadout, officer, readiness and hull damage. When
 * the follower is done they send which ships were lost ({@code result}), and
 * the owner removes those from its real fleet, or the whole fleet if none
 * are left. A fleet the owner itself is talking to, or one already in a
 * battle, is refused.
 *
 * <p><b>Follower:</b> on a granted lock, the stand-in fleet is rebuilt as the
 * exact copy and the game's normal fleet dialog opens, so talking and
 * fighting work as usual. When that dialog closes, the losses go to the
 * owner. Until the owner's update arrives, the fleet isn't re-created as a
 * stand-in (which would bring a destroyed fleet back for a moment).
 *
 * <p>Nothing here is saved: the frozen state is lifted before every save and
 * put back on the next frame.
 */
public final class FleetLocks {

    /** Owner: memory key on a held fleet, set to the name of the player holding it. */
    public static final String CLAIMED_BY = "$multisector_claimedBy";
    /** A hold is dropped after this long, in case a follower's game never reports back. */
    private static final long MAX_HOLD_NANOS = 20L * 60L * 1_000_000_000L;
    /** A holder back on the map this long is done with the fleet, whether or not their release reached us. */
    private static final long BACK_ON_MAP_NANOS = 15_000_000_000L;
    /** Follower: wait this long for the owner's update before showing a stand-in again. */
    private static final long AWAIT_NANOS = 5_000_000_000L;

    private static final Logger log = Global.getLogger(FleetLocks.class);

    private FleetLocks() {
    }

    // ================================================================ messages

    /** Every frame: requests to us as an owner, and answers to our own requests. */
    static void handleMessages(Session s, Map<Integer, CampaignFleetAPI> byHandle, String myName) {
        Session.PlayerMessage m;
        for (int n = 0; n < 50 && (m = s.pollLockMessage()) != null; n++) {
            try {
                JSONObject j = new JSONObject(m.json);
                String k = j.optString("k");
                if ("claim".equals(k) || "release".equals(k) || "result".equals(k)) {
                    ownerEvent(s, m, k, j, byHandle, myName);
                } else if ("reply".equals(k)) {
                    int h = j.optInt("h");
                    Integer asked = pending.get(h);
                    if (asked != null && asked == m.from) {
                        pending.remove(h);
                        Reply r = new Reply(m.from, j.optBoolean("ok"), j.optString("holder", ""),
                                j.optInt("holderId", -1), j.optString("fleet", ""));
                        JSONArray battle = j.optJSONArray("battle");
                        if (battle != null) r.battleJson = battle.toString();
                        r.missionOf = j.optString("mission", "");
                        replies.put(h, r);
                    }
                } else if ("caught".equals(k)) {
                    PlayerAggro.caught(m.from, j); // their fleet caught up with us
                } else if ("left".equals(k)) {
                    playerLeft(m.from);
                }
            } catch (Exception e) {
                log.warn("[MultiSector] bad fleet lock message from " + m.fromName + ": " + e);
            }
        }
    }

    private static void playerLeft(int id) {
        // As owner: what they held is free again.
        for (Iterator<Map.Entry<Integer, Hold>> it = holds.entrySet().iterator(); it.hasNext(); ) {
            Hold h = it.next().getValue();
            if (h.playerId != id) continue;
            unfreeze(h);
            it.remove();
        }
        // As follower: an owner who left won't answer.
        for (Iterator<Map.Entry<Integer, Integer>> it = pending.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Integer, Integer> e = it.next();
            if (e.getValue() != id) continue;
            replies.put(e.getKey(), new Reply(id, false, "", -1, ""));
            it.remove();
        }
        if (active != null && active.owner == id) {
            active = null;
            group.clear();
        }
    }

    private static JSONObject msg(String kind, int handle) {
        try {
            return new JSONObject().put("k", kind).put("h", handle);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ================================================================ owner

    private static final class Hold {
        final int playerId;
        final String name;
        final CampaignFleetAPI fleet;
        final long since;
        /** Since when its holder has been back on the map (nanoTime), or 0 while they're in a dialog or battle. */
        long onMapSince;
        Boolean oldAi;
        String oldText;
        boolean applied;
        float x, y;

        Hold(int playerId, String name, CampaignFleetAPI fleet) {
            this.playerId = playerId;
            this.name = name;
            this.fleet = fleet;
            this.since = System.nanoTime();
            this.x = fleet.getLocation().x;
            this.y = fleet.getLocation().y;
        }
    }

    private static final Map<Integer, Hold> holds = new HashMap<Integer, Hold>();

    /** Every frame while we're an owner: keep held fleets frozen, let go of forgotten ones. */
    static void ownerFrame() {
        long now = System.nanoTime();
        for (Iterator<Map.Entry<Integer, Hold>> it = holds.entrySet().iterator(); it.hasNext(); ) {
            Hold h = it.next().getValue();
            String why = h.fleet.getContainingLocation() == null ? null : letGo(h, now);
            if (h.fleet.getContainingLocation() == null) {
                it.remove(); // gone some other way
            } else if (why != null) {
                // Its release never came (they left, or their dialog ended some other way): the fleet was held for
                // up to 20 minutes, and everyone else trying it heard "<name> is already dealing with this fleet".
                log.info("[MultiSector] letting go of " + h.fleet.getName() + ": " + h.name + " " + why);
                unfreeze(h);
                it.remove();
            } else if (now - h.since > MAX_HOLD_NANOS) {
                log.info("[MultiSector] " + h.name + " held " + h.fleet.getName() + " too long; letting go");
                unfreeze(h);
                it.remove();
            } else {
                freeze(h);
            }
        }
    }

    /** Why a hold is over though no release came, or null if it isn't. */
    private static String letGo(Hold h, long now) {
        Session s = Session.get();
        if (!s.isPlayerHere(h.playerId)) {
            return "has left";
        }
        FleetState.Received r = s.getRemoteFleets().get(h.playerId);
        boolean onMap = r != null && r.state != null && r.state.activity == FleetState.ON_MAP;
        if (!onMap) {
            h.onMapSince = 0;
            return null;
        }
        if (h.onMapSince == 0) h.onMapSince = now;
        return now - h.onMapSince > BACK_ON_MAP_NANOS ? "is back on the map (done with it)" : null;
    }

    private static void ownerEvent(Session s, Session.PlayerMessage m, String k, JSONObject j,
                                   Map<Integer, CampaignFleetAPI> byHandle, String myName) throws Exception {
        int handle = j.optInt("h");
        Hold cur = holds.get(handle);
        if ("claim".equals(k)) {
            CampaignFleetAPI f = byHandle.get(handle);
            if (f == null || f.getContainingLocation() == null) {
                reply(s, m.from, handle, false, "", -1, null); // gone, or we're not the owner any more
            } else if (MissionTargets.isOwnTarget(f)) {
                // One of our missions: only our game can complete it. They may join our battle with it.
                CampaignFleetAPI me = Global.getSector().getPlayerFleet();
                boolean fighting = me != null && f.getBattle() != null && f.getBattle() == me.getBattle();
                JSONObject j2 = msg("reply", handle).put("ok", false).put("holder", myName)
                        .put("holderId", fighting ? s.getMyId() : -1).put("mission", myName);
                s.sendLockMessage(m.from, j2.toString());
            } else if (cur != null && cur.playerId != m.from) {
                log.info("[MultiSector] " + m.fromName + " asked for " + f.getName() + ": " + cur.name + " holds it");
                reply(s, m.from, handle, false, cur.name, cur.playerId, null);
            } else if (BattleView.leaderOf(f.getBattle()) >= 0) {
                // In another player's battle, shown on our map: it's theirs until it's over. Join them if you like.
                int leader = BattleView.leaderOf(f.getBattle());
                String name = s.playerName(leader);
                log.info("[MultiSector] " + m.fromName + " asked for " + f.getName() + ": it's in " + name + "'s battle");
                reply(s, m.from, handle, false, name, leader == m.from ? -1 : leader, null);
            } else if (f == NpcSync.dialogTarget()) {
                log.info("[MultiSector] " + m.fromName + " asked for " + f.getName() + ": we're talking to it");
                reply(s, m.from, handle, false, myName, s.getMyId(), null);
            } else if (f.getBattle() != null && !f.getBattle().isDone()) {
                CampaignFleetAPI me = Global.getSector().getPlayerFleet();
                boolean mine = me != null && f.getBattle() == me.getBattle();
                log.info("[MultiSector] " + m.fromName + " asked for " + f.getName() + ": it's in "
                        + (mine ? "our battle" : "a battle between NPC fleets"));
                JSONArray whole = mine ? null : claimBattle(m, f.getBattle(), byHandle);
                if (whole != null) {
                    JSONObject j2 = msg("reply", handle).put("ok", true).put("holder", "").put("holderId", -1)
                            .put("fleet", exactCopy(f).toString()).put("battle", whole);
                    s.sendLockMessage(m.from, j2.toString());
                } else {
                    reply(s, m.from, handle, false, mine ? myName : "a battle", mine ? s.getMyId() : -1, null);
                }
            } else {
                if (cur == null) {
                    cur = new Hold(m.from, m.fromName, f);
                    holds.put(handle, cur);
                    freeze(cur);
                    log.info("[MultiSector] " + m.fromName + " is dealing with " + f.getName());
                }
                reply(s, m.from, handle, true, "", -1, exactCopy(f).toString());
            }
        } else if ("release".equals(k)) {
            if (cur != null && cur.playerId == m.from) {
                unfreeze(cur);
                holds.remove(handle);
            }
        } else if ("result".equals(k)) {
            if (cur != null && cur.playerId == m.from) {
                unfreeze(cur);
                holds.remove(handle);
                List<String> lost = new ArrayList<String>();
                JSONArray a = j.optJSONArray("lost");
                for (int i = 0; a != null && i < a.length(); i++) lost.add(a.getString(i));
                applyLosses(cur.fleet, lost, m.fromName);
            }
        }
    }

    /**
     * A follower wants to join a battle between NPC fleets on our world: hold
     * every fleet in it for them and describe each one (handle, side, exact
     * ships). Null if it can't be shared: a player or stand-in is in it, a
     * fleet in it isn't one we publish, or another player holds one.
     */
    private static JSONArray claimBattle(Session.PlayerMessage m, com.fs.starfarer.api.campaign.BattleAPI b,
                                         Map<Integer, CampaignFleetAPI> byHandle) throws Exception {
        if (b == null || b.isDone() || !multisector.ui.MultiSectorConfig.isJoinNpcBattles()) return null;
        Map<CampaignFleetAPI, Integer> handleOf = new java.util.IdentityHashMap<CampaignFleetAPI, Integer>();
        for (Map.Entry<Integer, CampaignFleetAPI> e : byHandle.entrySet()) handleOf.put(e.getValue(), e.getKey());
        JSONArray out = new JSONArray();
        List<Object[]> want = new ArrayList<Object[]>();
        for (int side = 1; side <= 2; side++) {
            for (CampaignFleetAPI g : side == 1 ? b.getSideOne() : b.getSideTwo()) {
                if (g.isPlayerFleet() || g.getMemoryWithoutUpdate().getBoolean(PuppetManager.PUPPET_FLAG)) return null;
                Integer h = handleOf.get(g);
                if (h == null) return null;
                Hold cur = holds.get(h);
                if (cur != null && cur.playerId != m.from) return null;
                want.add(new Object[]{h, g, side});
            }
        }
        if (want.size() < 2 || b.getSideOne().isEmpty() || b.getSideTwo().isEmpty()) return null;
        for (Object[] w : want) {
            int h = (Integer) w[0];
            CampaignFleetAPI g = (CampaignFleetAPI) w[1];
            if (!holds.containsKey(h)) {
                Hold hold = new Hold(m.from, m.fromName, g);
                holds.put(h, hold);
                freeze(hold);
            }
            out.put(new JSONObject().put("h", h).put("side", w[2]).put("fleet", exactCopy(g).toString()));
        }
        log.info("[MultiSector] " + m.fromName + " is joining the battle around " + b.getSideOne().get(0).getName()
                + " (" + want.size() + " fleets held)");
        return out;
    }

    private static void reply(Session s, int to, int handle, boolean ok, String holder, int holderId, String fleet)
            throws Exception {
        JSONObject j = msg("reply", handle).put("ok", ok).put("holder", holder).put("holderId", holderId);
        if (fleet != null) j.put("fleet", fleet);
        s.sendLockMessage(to, j.toString());
    }

    private static void freeze(Hold h) {
        CampaignFleetAPI f = h.fleet;
        if (!h.applied) {
            h.oldAi = f.isDoNotAdvanceAI();
            f.setDoNotAdvanceAI(true);
            f.getMemoryWithoutUpdate().set(CLAIMED_BY, h.name);
            h.oldText = f.getAI() == null ? null : f.getAI().getActionTextOverride();
            h.applied = true;
        }
        // What its tooltip says, instead of the order it isn't following right now. Every frame,
        // since some fleets' own scripts set this text too.
        String text = statusFor(h.name);
        if (f.getAI() != null && !text.equals(f.getAI().getActionTextOverride())) f.getAI().setActionTextOverride(text);
        if (BattleView.isShown(f)) {
            // In the holder's battle as shown here: the battle draws it in, as the game does. It's held where it ends up.
            h.x = f.getLocation().x;
            h.y = f.getLocation().y;
        } else if (f.getOrbit() == null) {
            f.setLocation(h.x, h.y);
            f.getVelocity().set(0f, 0f);
        }
    }

    private static void unfreeze(Hold h) {
        if (!h.applied) return;
        h.fleet.setDoNotAdvanceAI(h.oldAi);
        h.fleet.getMemoryWithoutUpdate().unset(CLAIMED_BY);
        if (h.fleet.getAI() != null) h.fleet.getAI().setActionTextOverride(h.oldText);
        h.applied = false;
    }

    /** Before a save: lift every freeze (the holds stay, and come back next frame). */
    static void beforeSave() {
        for (Hold h : holds.values()) unfreeze(h);
    }

    /** No longer the owner there (or the session ended): let go of everything we hold. */
    static void releaseHolds() {
        if (holds.isEmpty()) return;
        for (Iterator<Map.Entry<Integer, Hold>> it = holds.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Integer, Hold> e = it.next();
            // The host's Nexerelin war fleets aren't tied to where we are (WarFleets): a friend keeps those.
            if (WarFleets.isWarHandle(e.getKey()) && Session.get().getState() == Session.State.HOSTING) continue;
            Hold h = e.getValue();
            if (h.fleet.getContainingLocation() != null) unfreeze(h);
            it.remove();
        }
    }

    /** A held fleet's tooltip text. */
    static String statusFor(String playerName) {
        return "interacting with " + playerName;
    }

    /** Who holds this fleet (owner side), or null. */
    static String holderOf(CampaignFleetAPI f) {
        for (Hold h : holds.values()) if (h.fleet == f) return h.name;
        return null;
    }

    /** The id of the player who holds this fleet (owner side), or -1. */
    static int holderIdOf(CampaignFleetAPI f) {
        for (Hold h : holds.values()) if (h.fleet == f) return h.playerId;
        return -1;
    }

    /** True while some player holds this fleet (owner side). */
    static boolean isHeld(CampaignFleetAPI f) {
        for (Hold h : holds.values()) if (h.fleet == f) return true;
        return false;
    }

    /** Our real fleet, exactly: ships with loadouts, officers, readiness, damage. */
    static JSONObject exactCopy(CampaignFleetAPI f) {
        JSONObject root = new JSONObject();
        JSONArray ships = new JSONArray();
        try {
            root.put("name", f.getName());
            FleetMemberAPI flag = f.getFlagship();
            for (FleetMemberAPI m : f.getFleetData().getMembersListCopy()) {
                if (m.isFighterWing()) continue;
                JSONObject s = ShipJson.ship(m);
                s.put("id", m.getId());
                s.put("flagship", m == flag);
                PersonAPI c = m.getCaptain();
                if (c != null && !c.isDefault()) {
                    s.put("captain", ShipJson.person(c, c.getStats()));
                    s.put("captainId", c.getId()); // a copy that has this person keeps them (bounty targets)
                }
                ships.put(s);
            }
            root.put("ships", ships);
            JSONObject story = StoryQuests.storyPart(f); // a story quest's fleet: whoever faces it carries the story
            if (story != null) root.put("story", story);
        } catch (Exception ex) {
            log.warn("[MultiSector] couldn't describe " + f.getName() + " exactly", ex);
        }
        return root;
    }

    private static void applyLosses(CampaignFleetAPI f, List<String> lost, String by) {
        if (f.getContainingLocation() == null) return;
        Set<String> ids = new HashSet<String>(lost);
        FleetDataAPI data = f.getFleetData();
        int removed = 0;
        for (FleetMemberAPI m : data.getMembersListCopy()) {
            if (!ids.contains(m.getId())) continue;
            data.removeFleetMember(m);
            removed++;
        }
        log.info("[MultiSector] " + by + "'s battle with " + f.getName() + ": " + removed + " ships lost");
        String attack = removed > 0 ? Crises.attackOf(f) : null; // one of our colony crisis's fleets
        if (attack != null) log.info("[MultiSector] our colony crisis: " + attack + " (counted after "
                + (data.getNumMembers() == 0 ? "the fleet is gone" : "its next update") + ")");
        // A Nexerelin war fleet: its operation counts what's gone, as it would after a battle on our game.
        if (removed > 0 && multisector.nex.Nex.isWarFleet(f)) {
            data.setSyncNeeded();
            f.forceSync();
            multisector.nex.Nex.warLosses(f);
        }
        if (data.getNumMembers() == 0) {
            // OTHER, not DESTROYED_BY_BATTLE: listeners such as bounties expect real battle data with that one.
            f.despawn(FleetDespawnReason.OTHER, null);
            if (f.getContainingLocation() != null) f.getContainingLocation().removeEntity(f);
            Session.get().notice(by + " destroyed " + f.getName() + ".");
            return;
        }
        if (removed > 0) {
            data.ensureHasFlagship();
            data.setSyncNeeded();
            f.forceSync();
        }
    }

    // ================================================================ follower

    /** The owner's answer to one of our requests. */
    static final class Reply {
        final int owner;
        final boolean granted;
        /** Who holds it, when refused ("" if it's gone). */
        final String holder;
        /** Their player id, if it's a player whose battle could be joined; else -1. */
        final int holderId;
        /** The fleet's exact copy, when granted. */
        final String fleetJson;
        /** Granted as a whole battle between NPC fleets: every fleet in it ([{h, side, fleet}]), or "". */
        String battleJson = "";
        /** Refused because it's this player's mission target ("" otherwise). */
        String missionOf = "";

        Reply(int owner, boolean granted, String holder, int holderId, String fleetJson) {
            this.owner = owner;
            this.granted = granted;
            this.holder = holder;
            this.holderId = holderId;
            this.fleetJson = fleetJson;
        }
    }

    /** Handle -> the owner we asked. */
    private static final Map<Integer, Integer> pending = new HashMap<Integer, Integer>();
    private static final Map<Integer, Reply> replies = new HashMap<Integer, Reply>();

    /** Asks the owner to hold this fleet for us. The answer comes back through {@link #takeReply}. */
    static void request(int owner, int handle) {
        replies.remove(handle);
        pending.put(handle, owner);
        Session.get().sendLockMessage(owner, msg("claim", handle).toString());
    }

    /** The owner's answer, once (null until it arrives). */
    static Reply takeReply(int handle) {
        return replies.remove(handle);
    }

    /** Done with that fleet and nothing changed (or we gave up waiting). */
    static void release(int owner, int handle) {
        pending.remove(handle);
        Session.get().sendLockMessage(owner, msg("release", handle).toString());
    }

    private static final class Active {
        final int owner;
        final int handle;
        final CampaignFleetAPI fleet;
        /** Our copy's member id -> the owner's member id. */
        final Map<String, String> toOwner = new HashMap<String, String>();

        Active(int owner, int handle, CampaignFleetAPI fleet) {
            this.owner = owner;
            this.handle = handle;
            this.fleet = fleet;
        }
    }

    private static Active active;
    /** The other fleets of a battle we joined (the one we clicked is {@link #active}). */
    private static final List<Active> group = new ArrayList<Active>();
    /** Handle -> deadline: don't show a stand-in for it until the owner has caught up. */
    private static final Map<Integer, Long> awaiting = new HashMap<Integer, Long>();
    private static final Map<Integer, Integer> awaitingHash = new HashMap<Integer, Integer>();

    /**
     * The owner granted the lock. Rebuilds our fleet as their exact copy and
     * starts watching for the dialog to end. Returns false if the copy
     * couldn't be made (the dialog then just leaves).
     */
    static boolean takeOver(int owner, int handle, CampaignFleetAPI fleet, String json) {
        group.clear();
        Active a = rebuild(owner, handle, fleet, json);
        if (a == null) return false;
        active = a;
        return true;
    }

    /**
     * The owner gave us a whole NPC battle: every other fleet in it becomes
     * the owner's exact copy too, and they fight it out here as a battle the
     * normal fleet dialog lets us join. Returns how many fleets are in it, or
     * 0 if it couldn't be set up (then it's just the one fleet).
     */
    static int takeOverBattle(int owner, int handle, CampaignFleetAPI clicked, String battleJson) {
        if (active == null || active.fleet != clicked) return 0;
        List<CampaignFleetAPI> one = new ArrayList<CampaignFleetAPI>(), two = new ArrayList<CampaignFleetAPI>();
        try {
            JSONArray arr = new JSONArray(battleJson);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                int h = o.optInt("h");
                CampaignFleetAPI f = h == handle ? clicked : NpcSync.fleetOfHandle(h);
                if (f == null || f.getContainingLocation() != clicked.getContainingLocation() || f.getBattle() != null) {
                    release(owner, h); // not here on our game: it stays out of it
                    continue;
                }
                if (f != clicked) {
                    Active a = rebuild(owner, h, f, o.optString("fleet"));
                    if (a == null) {
                        release(owner, h);
                        continue;
                    }
                    group.add(a);
                }
                (o.optInt("side") == 1 ? one : two).add(f);
            }
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't set up the owner's battle here", e);
        }
        if (one.isEmpty() || two.isEmpty()) return 0;
        com.fs.starfarer.api.campaign.BattleAPI b = Global.getFactory().createBattle(one.get(0), two.get(0));
        for (CampaignFleetAPI f : one) if (f.getBattle() == null) b.join(f);
        for (CampaignFleetAPI f : two) if (f.getBattle() == null) b.join(f);
        log.info("[MultiSector] joined " + Session.get().playerName(owner) + "'s NPC battle: " + one.size() + " vs "
                + two.size() + " fleets");
        return one.size() + two.size();
    }

    /** Follower: is this fleet locked for us right now (alone, or as part of a battle we joined)? */
    static boolean isActive(CampaignFleetAPI f) {
        if (f == null) return false;
        Active a = active;
        if (a != null && a.fleet == f) return true;
        for (Active g : group) if (g.fleet == f) return true;
        return false;
    }

    /** Rebuilds our copy of one of the owner's fleets as their exact copy. Null if it couldn't be made. */
    private static Active rebuild(int owner, int handle, CampaignFleetAPI fleet, String json) {
        Active a = new Active(owner, handle, fleet);
        try {
            JSONObject copy = new JSONObject(json);
            if (fillExact(fleet, copy.getJSONArray("ships"), a.toOwner) == null) return null;
            StoryQuests.applyStoryPart(fleet, copy.optJSONObject("story"));
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't rebuild the owner's fleet", e);
            return null;
        }
        return a;
    }

    /**
     * Replaces the fleet's ships with an exact copy ({@link #exactCopy}'s
     * "ships"). A captain this fleet already has (same person id) stays the
     * same person: a bounty or mission follows its target by that object, and
     * a fresh copy of them would end it. Returns the flagship, or null if no
     * ship could be made (the fleet is then left as it was).
     *
     * @param toOwner filled with our member id -> the copy's member id; may be null
     */
    static FleetMemberAPI fillExact(CampaignFleetAPI fleet, JSONArray ships, Map<String, String> toOwner)
            throws Exception {
        FleetDataAPI data = fleet.getFleetData();
        Map<String, PersonAPI> have = new HashMap<String, PersonAPI>();
        PersonAPI commander = fleet.getCommander();
        if (commander != null && !commander.isDefault()) have.put(commander.getId(), commander);
        for (FleetMemberAPI m : data.getMembersListCopy()) {
            PersonAPI c = m.getCaptain();
            if (c != null && !c.isDefault()) have.put(c.getId(), c);
        }
        List<String> skipped = new ArrayList<String>();
        List<FleetMemberAPI> built = new ArrayList<FleetMemberAPI>();
        FleetMemberAPI flagship = null;
        for (int i = 0; i < ships.length(); i++) {
            JSONObject s = ships.getJSONObject(i);
            FleetMemberAPI m = ShipJson.buildShip(s, skipped);
            if (m == null) continue;
            m.getRepairTracker().setCR((float) s.optDouble("cr", m.getRepairTracker().getMaxCR()));
            m.getStatus().setHullFraction((float) s.optDouble("hullFraction", 1));
            JSONObject captain = s.optJSONObject("captain");
            PersonAPI known = have.get(s.optString("captainId", ""));
            if (known != null) {
                m.setCaptain(known);
            } else if (captain != null) {
                PersonAPI p = Global.getFactory().createPerson();
                p.setFaction(fleet.getFaction().getId());
                ShipJson.applyPerson(p, p.getStats(), captain, null);
                m.setCaptain(p);
            }
            if (toOwner != null) toOwner.put(m.getId(), s.optString("id"));
            built.add(m);
            if (s.optBoolean("flagship")) flagship = m;
        }
        if (built.isEmpty()) return null;
        for (FleetMemberAPI old : data.getMembersListCopy()) data.removeFleetMember(old);
        for (FleetMemberAPI m : built) data.addFleetMember(m);
        if (flagship == null) flagship = built.get(0);
        data.setFlagship(flagship);
        if (flagship.getCaptain() != null && !flagship.getCaptain().isDefault()) fleet.setCommander(flagship.getCaptain());
        data.setSyncNeeded();
        fleet.forceSync();
        if (!skipped.isEmpty()) log.info("[MultiSector] fleet copy is missing " + skipped + " (mods?)");
        return flagship;
    }

    /** Every frame on a follower: when the dialog with the locked fleet ends, report what happened. */
    static void followerFrame(Session s) {
        Active a = active;
        if (a == null) return;
        if (NpcSync.dialogTarget() == a.fleet) return; // still talking or fighting
        active = null;
        letBackIn();
        List<Active> all = new ArrayList<Active>();
        all.add(a);
        all.addAll(group);
        group.clear();
        for (Active x : all) report(s, x);
        // The battle we set up here was only for our part in it: it's over (the owner's goes on with what's left).
        for (Active x : all) {
            com.fs.starfarer.api.campaign.BattleAPI b = x.fleet.getBattle();
            if (b != null && !b.isPlayerInvolved()) b.leave(x.fleet, false);
        }
    }

    /** One fleet we had locked: what it lost goes to its owner (or a release, if nothing). */
    private static void report(Session s, Active a) {
        Set<String> survivors = new HashSet<String>();
        if (a.fleet.getContainingLocation() != null) {
            for (FleetMemberAPI m : a.fleet.getFleetData().getMembersListCopy()) survivors.add(m.getId());
        }
        List<String> lost = new ArrayList<String>();
        for (Map.Entry<String, String> e : a.toOwner.entrySet()) {
            if (!survivors.contains(e.getKey()) && !e.getValue().isEmpty()) lost.add(e.getValue());
        }
        if (lost.isEmpty()) {
            release(a.owner, a.handle);
            return;
        }
        try {
            JSONArray arr = new JSONArray();
            for (String id : lost) arr.put(id);
            s.sendLockMessage(a.owner, msg("result", a.handle).put("lost", arr).toString());
        } catch (Exception e) {
            release(a.owner, a.handle);
            return;
        }
        awaiting.put(a.handle, System.nanoTime() + AWAIT_NANOS);
        log.info("[MultiSector] reported " + lost.size() + " ships lost by " + a.fleet.getName() + " to "
                + s.playerName(a.owner));
    }

    /**
     * Don't re-create a stand-in for this fleet yet: its battle result is on
     * its way to the owner. Ends when the owner's details for it change (the
     * result arrived), or after a few seconds.
     */
    static boolean isAwaiting(int handle, int infoHash) {
        Long until = awaiting.get(handle);
        if (until == null) return false;
        Integer seen = awaitingHash.get(handle);
        if (seen == null) {
            awaitingHash.put(handle, infoHash); // the details as they were when we reported
        } else if (seen != infoHash) {
            clearAwaiting(handle); // the owner applied it
            return false;
        }
        if (System.nanoTime() - until > 0) {
            clearAwaiting(handle);
            return false;
        }
        return true;
    }

    private static void clearAwaiting(int handle) {
        awaiting.remove(handle);
        awaitingHash.remove(handle);
    }

    // ---------------------------------------------------------------- fleets near the one we asked for

    /** One of the owner's fleets near the one we asked for, asked for too. */
    private static final class Neighbour {
        final int owner;
        final int handle;
        final CampaignFleetAPI fleet;

        Neighbour(int owner, int handle, CampaignFleetAPI fleet) {
            this.owner = owner;
            this.handle = handle;
            this.fleet = fleet;
        }
    }

    /** Handle -> a nearby fleet we asked for alongside the one we clicked. */
    private static final Map<Integer, Neighbour> neighbours = new java.util.LinkedHashMap<Integer, Neighbour>();
    /**
     * Fleets whose "ignores other fleets" flag we changed for this encounter -> their own value (null if they
     * had none): set on fleets kept out of our battle, lifted on owner fleets held for us (stand-ins carry it, so
     * the game wouldn't pull them in otherwise).
     */
    private static final Map<CampaignFleetAPI, Object> keptOut = new java.util.IdentityHashMap<CampaignFleetAPI, Object>();

    /**
     * Before asking for a fleet: ask its owner for every other fleet of theirs the game could pull into the
     * battle with it (within the game's join range). The game decides who actually joins, as in single player;
     * this only makes sure each of them is held for us, and its losses go back to its owner. Asked first, so
     * their answers arrive before the clicked fleet's.
     */
    static void requestNeighbours(CampaignFleetAPI clicked) {
        dropNeighbours();
        if (clicked == null || clicked.getContainingLocation() == null) return;
        Session s = Session.get();
        float bonus = 0f;
        try {
            bonus = Global.getSettings().getFloat("battleJoinRangePlayerFactionBonus");
        } catch (RuntimeException ignored) {
            // older settings: no bonus
        }
        for (CampaignFleetAPI f : clicked.getContainingLocation().getFleets()) {
            if (f == clicked || f.isPlayerFleet() || f.getBattle() != null || f.isStationMode()) continue;
            if (f.getFleetData() == null || f.getFleetData().getNumMembers() <= 0) continue;
            com.fs.starfarer.api.campaign.rules.MemoryAPI mem = f.getMemoryWithoutUpdate();
            if (mem.getBoolean(PuppetManager.PUPPET_FLAG)) continue; // another player: never pulled in this way
            if (mem.getBoolean(NpcSync.HIDDEN_FLAG)) {
                keepOut(f, "not in the owner's world"); // our own fleet, hidden because their world lacks it
                continue;
            }
            float dist = com.fs.starfarer.api.util.Misc.getDistance(clicked.getLocation(), f.getLocation())
                    - clicked.getRadius() - f.getRadius();
            float range = com.fs.starfarer.api.util.Misc.getBattleJoinRange()
                    + (f.getFaction().isPlayerFaction() ? bonus : 0f) + 100f;
            if (dist >= range) continue;
            if (MissionTargets.missionOf(f) != null) {
                keepOut(f, "another player's mission target"); // only their game can complete it
                continue;
            }
            int owner, h;
            int war = WarFleets.handleOf(f);
            if (war >= 0) {
                owner = Session.hostId();
                h = war;
            } else if (mem.getBoolean(NpcSync.MIRROR_FLAG) || mem.getBoolean(NpcSync.DRIVEN_FLAG)) {
                owner = NpcSync.followedOwner();
                h = NpcSync.handleOf(f);
            } else {
                continue; // our own world's fleet: the game's to pull in, as ever
            }
            if (owner < 0 || h < 0 || owner == s.getMyId()) {
                keepOut(f, "not in the shared world right now");
                continue;
            }
            neighbours.put(h, new Neighbour(owner, h, f));
            request(owner, h);
        }
        if (!neighbours.isEmpty()) log.info("[MultiSector] also asking for " + neighbours.size()
                + " fleets near " + clicked.getName() + " (the game may pull them into the battle)");
    }

    /**
     * The clicked fleet was granted: each nearby fleet granted too becomes its owner's exact copy and is reported
     * with the rest when we're done. One we didn't get (another player has it, or no answer yet) stays out of our
     * battle, as a fleet already busy elsewhere would. Returns how many were added.
     */
    static int takeNeighbours() {
        int added = 0;
        for (Neighbour nb : neighbours.values()) {
            Reply r = takeReply(nb.handle);
            if (isActive(nb.fleet)) continue; // already part of the battle we were given
            if (r != null && r.granted && r.battleJson.isEmpty() && nb.fleet.getBattle() == null
                    && nb.fleet.getContainingLocation() != null) {
                Active a = rebuild(nb.owner, nb.handle, nb.fleet, r.fleetJson);
                if (a != null) {
                    group.add(a);
                    letIn(nb.fleet);
                    added++;
                    continue;
                }
            }
            if (r == null || r.granted) release(nb.owner, nb.handle); // no answer yet, or one we can't use
            if (r != null && !r.battleJson.isEmpty()) releaseBattle(nb.owner, r.battleJson);
            keepOut(nb.fleet, r == null ? "no answer from its owner yet"
                    : !r.holder.isEmpty() ? r.holder + " is dealing with it" : "not available");
        }
        neighbours.clear();
        if (added > 0) log.info("[MultiSector] " + added + " nearby fleets held for us too");
        return added;
    }

    /** Everything a whole-battle answer held for us, except fleets we're using. */
    private static void releaseBattle(int owner, String battleJson) {
        try {
            JSONArray arr = new JSONArray(battleJson);
            for (int i = 0; i < arr.length(); i++) {
                int h = arr.getJSONObject(i).optInt("h", -1);
                if (h < 0 || (active != null && active.handle == h)) continue;
                boolean used = false;
                for (Active g : group) if (g.handle == h) used = true;
                if (!used) release(owner, h);
            }
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't release a battle we didn't use", e);
        }
    }

    /** We didn't get the clicked fleet (or left first): let go of the nearby ones too. */
    static void dropNeighbours() {
        for (Neighbour nb : neighbours.values()) {
            replies.remove(nb.handle);
            release(nb.owner, nb.handle);
        }
        neighbours.clear();
        letBackIn();
    }

    /** The game's own flag that keeps a fleet from joining other fleets' battles, for this encounter only. */
    private static void keepOut(CampaignFleetAPI f, String why) {
        if (keptOut.containsKey(f)) return;
        com.fs.starfarer.api.campaign.rules.MemoryAPI mem = f.getMemoryWithoutUpdate();
        String key = com.fs.starfarer.api.impl.campaign.ids.MemFlags.FLEET_IGNORES_OTHER_FLEETS;
        keptOut.put(f, mem.contains(key) ? mem.get(key) : null);
        mem.set(key, true);
        log.info("[MultiSector] " + f.getName() + " stays out of our battle: " + why);
    }

    /** Held for us: the game may pull it into our battle like any fleet of its own. */
    private static void letIn(CampaignFleetAPI f) {
        if (keptOut.containsKey(f)) return;
        com.fs.starfarer.api.campaign.rules.MemoryAPI mem = f.getMemoryWithoutUpdate();
        String key = com.fs.starfarer.api.impl.campaign.ids.MemFlags.FLEET_IGNORES_OTHER_FLEETS;
        if (!mem.contains(key)) return;
        keptOut.put(f, mem.get(key));
        mem.unset(key);
    }

    /** The encounter is over: fleets kept out of it, or let in, behave as before. */
    static void letBackIn() {
        if (keptOut.isEmpty()) return;
        String key = com.fs.starfarer.api.impl.campaign.ids.MemFlags.FLEET_IGNORES_OTHER_FLEETS;
        for (Map.Entry<CampaignFleetAPI, Object> e : keptOut.entrySet()) {
            com.fs.starfarer.api.campaign.rules.MemoryAPI mem = e.getKey().getMemoryWithoutUpdate();
            if (e.getValue() == null) mem.unset(key);
            else mem.set(key, e.getValue());
        }
        keptOut.clear();
    }

    /** Follower: the fleet currently locked for us, if any. */
    static CampaignFleetAPI activeFleet() {
        Active a = active;
        return a == null ? null : a.fleet;
    }

    /** A save is loading or the session ended: forget everything. */
    static void forget() {
        holds.clear();
        active = null;
        group.clear();
        pending.clear();
        replies.clear();
        awaiting.clear();
        awaitingHash.clear();
        neighbours.clear();
        keptOut.clear();
    }
}
