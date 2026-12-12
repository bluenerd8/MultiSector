package multisector.sync;

import com.fs.starfarer.api.EveryFrameScript;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignTerrainAPI;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.CustomCampaignEntityAPI;
import com.fs.starfarer.api.campaign.CustomCampaignEntityPlugin;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.fleet.FleetMemberType;
import com.fs.starfarer.api.impl.campaign.CampaignObjective;
import com.fs.starfarer.api.impl.campaign.CargoPodsEntityPlugin;
import com.fs.starfarer.api.impl.campaign.DerelictShipEntityPlugin;
import com.fs.starfarer.api.impl.campaign.DerelictShipEntityPlugin.DerelictShipData;
import com.fs.starfarer.api.impl.campaign.ids.Entities;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.impl.campaign.ids.MemFlags;
import com.fs.starfarer.api.impl.campaign.ids.Tags;
import com.fs.starfarer.api.impl.campaign.procgen.SalvageEntityGenDataSpec.DropData;
import com.fs.starfarer.api.impl.campaign.rulecmd.salvage.special.ShipRecoverySpecial;
import com.fs.starfarer.api.impl.campaign.rulecmd.salvage.special.ShipRecoverySpecial.PerShipData;
import com.fs.starfarer.api.impl.campaign.rulecmd.salvage.special.ShipRecoverySpecial.ShipCondition;
import com.fs.starfarer.api.impl.campaign.rulecmd.salvage.special.ShipRecoverySpecial.ShipRecoverySpecialData;
import com.fs.starfarer.api.impl.campaign.terrain.DebrisFieldTerrainPlugin;
import com.fs.starfarer.api.impl.campaign.terrain.DebrisFieldTerrainPlugin.DebrisFieldParams;
import com.fs.starfarer.api.impl.campaign.terrain.DebrisFieldTerrainPlugin.DebrisFieldSource;
import com.fs.starfarer.api.util.Misc;
import multisector.character.ShipJson;
import multisector.net.Session;
import org.apache.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Battle wreckage and other objects in space, the same on every game.
 *
 * <p>Each game watches the place its player is in, once a second, for the
 * kinds of object below. When one appears there (a debris field or derelict
 * after a battle, jettisoned cargo pods, a newly built comm relay), changes
 * (a debris field salvaged, an objective taken over or hacked) or disappears
 * (salvaged, picked up, deconstructed), it tells the host. The host does the
 * same to its own world and passes it on, so everyone's world gets it too,
 * wherever they are. New objects get the same id everywhere, so later
 * changes reach them.
 *
 * <ul>
 * <li>debris fields: size, density, salvage value and drops, recoverable ships;</li>
 * <li>derelict ships ("wreck"): the ship, its condition, how long it lasts;</li>
 * <li>cargo pods: their cargo;</li>
 * <li>comm relays, nav buoys, sensor arrays (and makeshift ones) and the
 *     stable locations they're built on: owner, hacked or not;</li>
 * <li>anything else salvageable from the save (derelict stations, probes,
 *     caches): only its removal, since this can't rebuild arbitrary ones.</li>
 * </ul>
 *
 * Objects aren't locked while someone salvages them: two players salvaging
 * the same thing at the same moment could both get the loot.
 *
 * Transient: added on each load.
 */
public final class WorldObjects implements EveryFrameScript {

    private static final long SCAN_NANOS = 1_000_000_000L;
    private static final Logger log = Global.getLogger(WorldObjects.class);

    private static final String DEBRIS = "debris";
    private static final String WRECK = "wreck";
    private static final String PODS = "pods";
    private static final String OBJECTIVE = "objective";
    private static final String STABLE = "stable";
    /** A joint battle's leftover enemy ships, for anyone to recover ({@link Wreckage}). */
    private static final String WRECKAGE = "wreckage";
    /** Salvageable things from the save: we only pass on that they're gone. */
    private static final String OTHER = "other";

    /** The place we last looked at, and what was there: id -> state. */
    private static LocationAPI scanned;
    private static final Map<String, String> known = new HashMap<String, String>();
    /** Salvageable objects here we watch ({@link #OTHER}): id -> their claim, should they go ({type, x, y, name}). */
    private static final Map<String, JSONObject> claimable = new HashMap<String, JSONObject>();

    // ---- claims: a salvaged object, gone on every game even where it's another copy (another id)
    private static final String CLAIMS_KEY = "multisector_claims";
    /** A copy of the same kind this close to where the claimed one was is the same object. */
    private static final float CLAIM_RADIUS = 1500f;
    private static final int MAX_CLAIMS = 500;
    private static final long CLAIMS_NANOS = 60_000_000_000L;
    /** Host: kept in its save. Friend: the host's latest list. */
    private static JSONArray claims;
    private static long nextClaims;
    private long nextScan;
    /** Owner: when we last sent followers everything around us, and to whom (to resend when that changes). */
    private long nextSnapshot;
    private String snapshotFor = "";
    private static final long SNAPSHOT_NANOS = 20_000_000_000L;
    /** Changes to the object this player is in a dialog with right now: applied once the dialog closes. */
    private static final List<JSONObject> deferred = new ArrayList<JSONObject>();

    /**
     * Who owns every comm relay, nav buoy and sensor array, from the host now and then. A friend's world is the host's
     * save, where the host's own are "player": on the friend's game that reads as the friend's, so the friend's game
     * took them for its own, and a take-over there came back to the host as the friend's faction's.
     */
    private static final long OWNERS_NANOS = 30_000_000_000L;
    private static long nextOwners;
    private static int ownersFor = -1;
    /** Friend: objectives we changed ourselves lately (by id): the host's list may not have them yet. */
    private static final Map<String, Long> ourChanges = new HashMap<String, Long>();
    private static final long OUR_CHANGE_NANOS = 60_000_000_000L;

    public boolean isDone() {
        return false;
    }

    public boolean runWhilePaused() {
        return true;
    }

    public void advance(float amount) {
        Session s = Session.get();
        boolean on = s.getState() == Session.State.HOSTING
                || (s.getState() == Session.State.CONNECTED && s.getMyId() >= 0);
        if (!on) {
            scanned = null;
            known.clear();
            return;
        }
        if (!deferred.isEmpty()) {
            List<JSONObject> again = new ArrayList<JSONObject>(deferred);
            deferred.clear();
            for (JSONObject j : again) applySafely(j);
        }
        String ev;
        for (int i = 0; i < 30 && (ev = s.pollWorldEvent()) != null; i++) {
            try {
                applySafely(new JSONObject(ev));
            } catch (Exception e) {
                log.warn("[MultiSector] couldn't read a world object change: " + e);
            }
        }
        long now = System.nanoTime();
        if (s.getState() == Session.State.HOSTING && now - nextClaims > 0) {
            nextClaims = now + CLAIMS_NANOS;
            JSONArray list = claims();
            if (list.length() > 0) {
                try {
                    s.sendWorldEvent(new JSONObject().put("e", "claims").put("list", list).toString());
                } catch (Exception e) {
                    log.warn("[MultiSector] couldn't send the salvaged objects' list", e);
                }
            }
        }
        if (s.getState() == Session.State.HOSTING && s.getPlayers().size() != ownersFor) {
            ownersFor = s.getPlayers().size(); // someone joined: they get it now
            nextOwners = now;
        }
        if (s.getState() == Session.State.HOSTING && now - nextOwners >= 0) {
            nextOwners = now + OWNERS_NANOS;
            sendOwners(s);
        }
        if (now - nextScan < 0) return;
        nextScan = now + SCAN_NANOS;
        CampaignFleetAPI me = Global.getSector().getPlayerFleet();
        LocationAPI here = me == null ? null : me.getContainingLocation();
        if (here == null) return;
        try {
            scan(s, here);
            snapshot(s, me, here, now);
        } catch (RuntimeException e) {
            log.warn("[MultiSector] world object scan failed", e);
        }
    }

    /**
     * Owner: everything around us that others follow, now and then. Changes
     * only reach players who were there when they happened, so a player
     * arriving later wouldn't have, say, a derelict that was already here.
     * Their game adds what it's missing (and updates what it has).
     */
    private void snapshot(Session s, CampaignFleetAPI me, LocationAPI here, long now) {
        int myId = s.getMyId();
        if (s.ownerOf(myId) != myId || !s.hasFollowers(myId)) {
            snapshotFor = "";
            return;
        }
        String key = FleetSync.locationId(here) + s.followersOf(myId);
        if (key.equals(snapshotFor) && now - nextSnapshot < 0) return;
        snapshotFor = key;
        nextSnapshot = now + SNAPSHOT_NANOS;
        String locId = FleetSync.locationId(here);
        int sent = 0;
        for (SectorEntityToken e : objects(here).values()) {
            String k = kind(e);
            if (OTHER.equals(k)) continue; // can't be rebuilt elsewhere anyway
            if (here.isHyperspace() && Misc.getDistance(e.getLocation(), me.getLocation()) > NpcSync.PUB_RADIUS) continue;
            JSONObject j = describe(e, locId, "add");
            if (j == null) continue;
            s.sendWorldEvent(j.toString());
            sent++;
        }
        if (sent > 0) log.info("[MultiSector] sent " + sent + " objects around us in " + locId + " to the players here");
    }

    /** What changed here since last time goes to everyone. Arriving somewhere just takes stock. */
    private static void scan(Session s, LocationAPI here) {
        if (here != scanned) {
            // Arriving: whatever was claimed here on another game goes first, before we take stock.
            int gone = applyClaims(here);
            if (gone > 0) log.info("[MultiSector] removed " + gone + " object(s) already salvaged on another game in "
                    + FleetSync.locationId(here));
        }
        Map<String, SectorEntityToken> now = objects(here);
        for (Map.Entry<String, SectorEntityToken> e : now.entrySet()) {
            if (OTHER.equals(kind(e.getValue()))) claimable.put(e.getKey(), claimOf(e.getValue()));
        }
        if (here != scanned) {
            scanned = here;
            known.clear();
            for (Map.Entry<String, SectorEntityToken> e : now.entrySet()) known.put(e.getKey(), state(e.getValue()));
            return;
        }
        String locId = FleetSync.locationId(here);
        for (Map.Entry<String, SectorEntityToken> e : now.entrySet()) {
            String id = e.getKey();
            String st = state(e.getValue());
            String old = known.put(id, st);
            if (old != null && old.equals(st)) continue;
            JSONObject j = describe(e.getValue(), locId, old == null ? "add" : "set");
            if (j == null) continue;
            if (OBJECTIVE.equals(kind(e.getValue()))) ourChanges.put(id, System.nanoTime());
            s.sendWorldEvent(j.toString());
            log.info("[MultiSector] " + (old == null ? "new " : "changed ") + kind(e.getValue()) + " "
                    + e.getValue().getName() + " (" + id + ") in " + locId);
        }
        for (Iterator<Map.Entry<String, String>> it = known.entrySet().iterator(); it.hasNext(); ) {
            String id = it.next().getKey();
            if (now.containsKey(id)) continue;
            it.remove();
            try {
                JSONObject del = new JSONObject().put("e", "del").put("loc", locId).put("id", id);
                JSONObject claim = claimable.remove(id);
                if (claim != null) {
                    del.put("claim", claim); // salvaged: gone everywhere, whatever its id there
                    if (s.getState() == Session.State.HOSTING) record(locId, claim);
                }
                s.sendWorldEvent(del.toString());
                log.info("[MultiSector] " + id + " is gone from " + locId + (claim == null ? "" : " (claimed: "
                        + claim.optString("name") + ")"));
            } catch (Exception ex) {
                // never happens with these values
            }
        }
    }

    /** Every objective in the sector, by id. */
    private static Map<String, SectorEntityToken> allObjectives() {
        Map<String, SectorEntityToken> out = new HashMap<String, SectorEntityToken>();
        for (LocationAPI loc : Global.getSector().getAllLocations()) {
            for (CustomCampaignEntityAPI c : loc.getCustomEntities()) {
                if (c.getId() != null && c.getFaction() != null && OBJECTIVE.equals(kind(c))) out.put(c.getId(), c);
            }
        }
        return out;
    }

    /** Host: every objective's owner, as every game reads it, to everyone. */
    private static void sendOwners(Session s) {
        try {
            JSONObject list = new JSONObject();
            for (Map.Entry<String, SectorEntityToken> e : allObjectives().entrySet()) {
                list.put(e.getKey(), ColonySync.sharedFaction(e.getValue().getFaction().getId()));
            }
            if (list.length() > 0) s.sendWorldEvent(new JSONObject().put("e", "owners").put("list", list).toString());
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't send the objectives' owners", e);
        }
    }

    /** Friend: each objective goes to its owner on the host's game (not one we've just changed ourselves). */
    private static void applyOwners(JSONObject list) {
        if (list == null) return;
        long now = System.nanoTime();
        for (Iterator<Map.Entry<String, Long>> it = ourChanges.entrySet().iterator(); it.hasNext(); ) {
            if (now - it.next().getValue() > OUR_CHANGE_NANOS) it.remove();
        }
        SectorEntityToken talking = NpcSync.dialogTarget();
        List<String> fixed = new ArrayList<String>();
        for (Map.Entry<String, SectorEntityToken> en : allObjectives().entrySet()) {
            String id = en.getKey();
            SectorEntityToken e = en.getValue();
            if (!list.has(id) || e == talking || ourChanges.containsKey(id)) continue;
            String f = ColonySync.localFaction(list.optString(id, ""));
            if (f == null || f.isEmpty() || Global.getSector().getFaction(f) == null) continue;
            String was = e.getFaction().getId();
            if (f.equals(was)) continue;
            e.setFaction(f);
            if (known.containsKey(id)) known.put(id, state(e)); // the host's own news: not ours to send back
            if (fixed.size() < 12) {
                fixed.add(e.getName() + " in " + (e.getContainingLocation() == null ? "?"
                        : e.getContainingLocation().getName()) + " (" + was + " -> " + f + ")");
            }
        }
        if (!fixed.isEmpty()) log.info("[MultiSector] objectives put back to their owners on the host's game: " + fixed);
    }

    /** The objects of the kinds we share, by id. */
    private static Map<String, SectorEntityToken> objects(LocationAPI loc) {
        Map<String, SectorEntityToken> out = new HashMap<String, SectorEntityToken>();
        for (CampaignTerrainAPI t : loc.getTerrainCopy()) {
            if (t.getPlugin() instanceof DebrisFieldTerrainPlugin && t.getId() != null) out.put(t.getId(), t);
        }
        for (CustomCampaignEntityAPI c : loc.getCustomEntities()) {
            if (c.getId() == null || kind(c) == null) continue;
            if (OBJECTIVE.equals(kind(c))) ColonySync.ownedBack(c);
            if (PODS.equals(kind(c)) && c.getCargo() == null) {
                broken(c);
                continue;
            }
            out.put(c.getId(), c);
        }
        return out;
    }

    /**
     * Cargo pods with no cargo at all (not empty: none). The game's own pods
     * dialog fails on them, and there's nothing in them to share: let them
     * fade away, on this game, which tells the others they're gone.
     */
    private static void broken(CustomCampaignEntityAPI pods) {
        if (pods.isExpired() || pods.getMemoryWithoutUpdate().getBoolean("$multisector_brokenPods")) return;
        pods.getMemoryWithoutUpdate().set("$multisector_brokenPods", true);
        try {
            Misc.fadeAndExpire(pods);
            log.info("[MultiSector] cargo pods " + pods.getId() + " have no cargo hold (the game can't open them): removing them");
        } catch (RuntimeException e) {
            log.warn("[MultiSector] couldn't remove broken cargo pods " + pods.getId(), e);
        }
    }

    private static String kind(SectorEntityToken e) {
        if (e instanceof CampaignTerrainAPI) {
            return ((CampaignTerrainAPI) e).getPlugin() instanceof DebrisFieldTerrainPlugin ? DEBRIS : null;
        }
        if (e.hasTag(Tags.FADING_OUT_AND_EXPIRING)) return null; // on its way out; its removal follows
        String type = e.getCustomEntityType();
        if (Wreckage.TYPE.equals(type)) return WRECKAGE;
        if (Entities.WRECK.equals(type) && e.getCustomPlugin() instanceof DerelictShipEntityPlugin) return WRECK;
        if (Entities.CARGO_PODS.equals(type)) return PODS;
        if (e.hasTag(Tags.OBJECTIVE)) return OBJECTIVE;
        if (e.hasTag(Tags.STABLE_LOCATION) || Entities.STABLE_LOCATION.equals(type)) return STABLE;
        if (e.hasTag(Tags.SALVAGEABLE) && !e.getMemoryWithoutUpdate().getBoolean(MemFlags.ENTITY_MISSION_IMPORTANT)) {
            return OTHER;
        }
        return null;
    }

    /** What we watch for changes, per kind. */
    private static String state(SectorEntityToken e) {
        String k = kind(e);
        if (DEBRIS.equals(k)) {
            DebrisFieldTerrainPlugin p = (DebrisFieldTerrainPlugin) ((CampaignTerrainAPI) e).getPlugin();
            // A new field's density eases in over a few seconds on every game by itself: only a big change, or
            // its being scavenged, is news.
            return Math.round(p.getParams().density * 4f) + "|" + p.isScavenged();
        }
        if (OBJECTIVE.equals(k)) return e.getFaction().getId() + "|" + hacked(e);
        if (WRECKAGE.equals(k)) return Wreckage.state(e);
        if (PODS.equals(k)) {
            try {
                return String.valueOf(MarketSync.stacks(e.getCargo()).toString().hashCode());
            } catch (Exception ex) {
                return "";
            }
        }
        return k == null ? "" : k;
    }

    private static boolean hacked(SectorEntityToken e) {
        CustomCampaignEntityPlugin p = e.getCustomPlugin();
        return p instanceof CampaignObjective && Boolean.TRUE.equals(((CampaignObjective) p).isHacked());
    }

    // ================================================================ describing

    private static JSONObject describe(SectorEntityToken e, String locId, String event) {
        try {
            String k = kind(e);
            JSONObject j = new JSONObject();
            j.put("e", event).put("loc", locId).put("id", e.getId()).put("kind", k);
            j.put("type", e.getCustomEntityType() == null ? "" : e.getCustomEntityType());
            j.put("name", e.getName() == null ? "" : e.getName());
            // A player's faction goes by the player's name: each game has its own id for it.
            j.put("faction", e.getFaction() == null ? Factions.NEUTRAL : ColonySync.sharedFaction(e.getFaction().getId()));
            j.put("x", e.getLocation().x).put("y", e.getLocation().y);
            j.put("vx", e.getVelocity().x).put("vy", e.getVelocity().y);
            if (e.getOrbit() != null && e.getOrbitFocus() != null && e.getOrbitFocus().getId() != null) {
                SectorEntityToken f = e.getOrbitFocus();
                JSONObject o = new JSONObject();
                o.put("f", f.getId());
                o.put("r", Misc.getDistance(f.getLocation(), e.getLocation()));
                o.put("a", Misc.getAngleInDegrees(f.getLocation(), e.getLocation()));
                o.put("p", e.getOrbit().getOrbitalPeriod());
                j.put("orbit", o);
            }
            j.put("expires", e.hasTag(Tags.EXPIRES));
            if (DEBRIS.equals(k)) describeDebris((CampaignTerrainAPI) e, j);
            else if (WRECK.equals(k)) describeWreck(e, j);
            else if (PODS.equals(k)) describePods(e, j);
            else if (WRECKAGE.equals(k)) Wreckage.describe(e, j);
            else if (OBJECTIVE.equals(k)) j.put("hacked", hacked(e));
            return j;
        } catch (Exception ex) {
            log.warn("[MultiSector] couldn't describe " + e.getId() + ": " + ex);
            return null;
        }
    }

    private static void describeDebris(CampaignTerrainAPI t, JSONObject j) throws Exception {
        DebrisFieldTerrainPlugin p = (DebrisFieldTerrainPlugin) t.getPlugin();
        DebrisFieldParams d = p.getParams();
        JSONObject o = new JSONObject();
        o.put("bw", d.bandWidthInEngine).put("mid", d.middleRadius);
        o.put("density", d.density).put("baseDensity", d.baseDensity);
        o.put("lasts", d.lastsDays).put("glows", d.glowsDays);
        o.put("source", d.source == null ? "" : d.source.name());
        o.put("xp", d.baseSalvageXP);
        j.put("debris", o);
        j.put("scavenged", p.isScavenged());
        j.put("seed", t.getMemoryWithoutUpdate().getLong(MemFlags.SALVAGE_SEED));
        JSONArray values = new JSONArray();
        for (DropData dd : t.getDropValue()) {
            if (dd.group != null) values.put(new JSONObject().put("g", dd.group).put("v", dd.value));
        }
        j.put("drops", values);
        JSONArray random = new JSONArray();
        for (DropData dd : t.getDropRandom()) {
            if (dd.group != null) random.put(new JSONObject().put("g", dd.group).put("c", dd.chances).put("v", dd.value));
        }
        j.put("random", random);
        ShipRecoverySpecialData rec = ShipRecoverySpecial.getSpecialData(t, null, false, false);
        if (rec != null) j.put("ships", ships(rec.ships));
    }

    private static void describeWreck(SectorEntityToken e, JSONObject j) throws Exception {
        DerelictShipData d = ((DerelictShipEntityPlugin) e.getCustomPlugin()).getData();
        j.put("days", d.durationDays).put("extraCargo", d.canHaveExtraCargo);
        JSONArray one = ships(java.util.Collections.singletonList(d.ship));
        if (one.length() > 0) j.put("ship", one.getJSONObject(0));
    }

    private static JSONArray ships(List<PerShipData> list) throws Exception {
        JSONArray a = new JSONArray();
        for (PerShipData psd : list) {
            if (psd == null) continue;
            JSONObject o = new JSONObject();
            o.put("cond", psd.condition == null ? ShipCondition.WRECKED.name() : psd.condition.name());
            if (psd.shipName != null) o.put("name", psd.shipName);
            if (psd.variantId != null) {
                o.put("v", psd.variantId);
            } else if (psd.variant != null) {
                FleetMemberAPI m = Global.getFactory().createFleetMember(FleetMemberType.SHIP, psd.variant);
                o.put("exact", ShipJson.ship(m));
            } else {
                continue;
            }
            a.put(o);
        }
        return a;
    }

    private static void describePods(SectorEntityToken e, JSONObject j) throws Exception {
        j.put("cargo", MarketSync.stacks(e.getCargo()));
        if (e.getCustomPlugin() instanceof CargoPodsEntityPlugin) {
            CargoPodsEntityPlugin p = (CargoPodsEntityPlugin) e.getCustomPlugin();
            j.put("elapsed", p.getElapsed()).put("extraDays", p.getExtraDays());
            j.put("neverExpire", Boolean.TRUE.equals(p.isNeverExpire()));
        }
    }

    // ================================================================ applying

    private static void applySafely(JSONObject j) {
        if (ColonySync.handles(j)) {
            ColonySync.apply(j); // another player's colony, as they run it
            return;
        }
        if (WorldState.handles(j)) {
            WorldState.apply(j); // world-wide facts: raids, discoveries, relations, bounties
            return;
        }
        if (NexSync.handles(j)) {
            NexSync.apply(j); // the host's Nexerelin: who owns which market, and its news
            return;
        }
        if ("owners".equals(j.optString("e"))) {
            if (Session.get().getState() == Session.State.CONNECTED) applyOwners(j.optJSONObject("list"));
            return;
        }
        if ("claims".equals(j.optString("e"))) {
            if (Session.get().getState() != Session.State.CONNECTED) return;
            claims = j.optJSONArray("list");
            CampaignFleetAPI me = Global.getSector().getPlayerFleet();
            LocationAPI here = me == null ? null : me.getContainingLocation();
            if (here != null && applyClaims(here) > 0) {
                log.info("[MultiSector] removed objects here already salvaged on another game");
            }
            return;
        }
        try {
            SectorEntityToken talking = NpcSync.dialogTarget();
            if (talking != null && j.optString("id").equals(talking.getId())) {
                deferred.add(j); // never pull an object out from under an open dialog
                return;
            }
            apply(j);
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't apply a world object change: " + e);
        }
    }

    private static void apply(JSONObject j) throws Exception {
        String ev = j.optString("e");
        LocationAPI loc = FleetSync.findLocation(j.optString("loc"));
        if (loc == null) return; // a place this copy of the world doesn't have
        String id = j.optString("id");
        SectorEntityToken e = find(loc, id);
        if ("del".equals(ev)) {
            JSONObject claim = j.optJSONObject("claim");
            if (claim != null && Session.get().getState() == Session.State.HOSTING) record(j.optString("loc"), claim);
            if (e == null && claim != null) e = claimed(loc, claim); // its copy here has another id
            if (e == null) return;
            if (e == NpcSync.dialogTarget()) {
                deferred.add(j); // we're salvaging our copy right now: once the dialog closes
                return;
            }
            id = e.getId();
            claimable.remove(id);
            loc.removeEntity(e);
            if (loc == scanned) known.remove(id);
            log.info("[MultiSector] removed " + id + " from " + j.optString("loc") + ", as on another player's game");
            return;
        }
        if (e == null && "add".equals(ev)) {
            e = create(loc, id, j);
            if (e == null) return;
            log.info("[MultiSector] added " + j.optString("kind") + " " + e.getName() + " (" + id + ") to "
                    + j.optString("loc") + ", as on another player's game");
        }
        if (e == null) return;
        update(e, j);
        if (loc == scanned) known.put(id, state(e));
    }

    /** Finds by id. The lookup by id may not know about ids given after creation, so it also searches. */
    private static SectorEntityToken find(LocationAPI loc, String id) {
        if (id == null || id.isEmpty()) return null;
        SectorEntityToken e = loc.getEntityById(id);
        if (e != null && id.equals(e.getId())) return e;
        for (CampaignTerrainAPI t : loc.getTerrainCopy()) if (id.equals(t.getId())) return t;
        for (CustomCampaignEntityAPI c : loc.getCustomEntities()) if (id.equals(c.getId())) return c;
        return null;
    }

    private static SectorEntityToken create(LocationAPI loc, String id, JSONObject j) throws Exception {
        String kind = j.optString("kind");
        SectorEntityToken e;
        if (DEBRIS.equals(kind)) {
            e = createDebris(loc, id, j);
        } else if (WRECK.equals(kind)) {
            e = createWreck(loc, id, j);
        } else if (WRECKAGE.equals(kind)) {
            e = Wreckage.create(loc, id, j);
        } else if (PODS.equals(kind)) {
            CustomCampaignEntityAPI pods = loc.addCustomEntity(id, null, Entities.CARGO_PODS, Factions.NEUTRAL);
            if (pods.getCargo() == null) {
                loc.removeEntity(pods); // pods nobody could open: better none
                return null;
            }
            pods.setDiscoverable(null);
            pods.setDiscoveryXP(null);
            pods.setSensorProfile(1f);
            e = pods;
        } else if (OBJECTIVE.equals(kind) || STABLE.equals(kind)) {
            String type = j.optString("type");
            if (type.isEmpty() || Global.getSettings().getCustomEntitySpec(type) == null) return null;
            String name = j.optString("name", "");
            String faction = ColonySync.localFaction(j.optString("faction", Factions.NEUTRAL));
            if (faction == null || Global.getSector().getFaction(faction) == null) faction = Factions.NEUTRAL;
            e = loc.addCustomEntity(id, name.isEmpty() ? null : name, type, faction);
        } else {
            return null; // can't rebuild that kind
        }
        if (e == null) return null;
        if (j.optBoolean("expires")) e.addTag(Tags.EXPIRES);
        place(loc, e, j);
        return e;
    }

    private static void place(LocationAPI loc, SectorEntityToken e, JSONObject j) {
        JSONObject o = j.optJSONObject("orbit");
        SectorEntityToken focus = o == null ? null : find(loc, o.optString("f"));
        if (focus == null && o != null) focus = loc.getEntityById(o.optString("f"));
        if (focus != null) {
            float a = (float) o.optDouble("a"), r = (float) o.optDouble("r"), p = (float) o.optDouble("p");
            if (OBJECTIVE.equals(j.optString("kind"))) e.setCircularOrbitPointingDown(focus, a, r, p);
            else e.setCircularOrbit(focus, a, r, p);
            return;
        }
        e.getLocation().set((float) j.optDouble("x"), (float) j.optDouble("y"));
        e.getVelocity().set((float) j.optDouble("vx"), (float) j.optDouble("vy"));
    }

    private static SectorEntityToken createDebris(LocationAPI loc, String id, JSONObject j) throws Exception {
        JSONObject o = j.getJSONObject("debris");
        DebrisFieldParams params = new DebrisFieldParams((float) o.optDouble("bw", 200), (float) o.optDouble("density", 1),
                (float) o.optDouble("lasts", 1), (float) o.optDouble("glows", 1));
        params.middleRadius = (float) o.optDouble("mid", params.middleRadius);
        params.baseDensity = (float) o.optDouble("baseDensity", 1);
        params.baseSalvageXP = o.optLong("xp", 0);
        try {
            params.source = DebrisFieldSource.valueOf(o.optString("source", "MIXED"));
        } catch (IllegalArgumentException ex) {
            params.source = DebrisFieldSource.MIXED;
        }
        SectorEntityToken d = Misc.addDebrisField(loc, params, null);
        d.setId(id);
        d.setDiscoverable(null);
        d.setDiscoveryXP(null);
        if (j.has("seed")) d.getMemoryWithoutUpdate().set(MemFlags.SALVAGE_SEED, j.optLong("seed"));
        d.getDropValue().clear();
        d.getDropRandom().clear();
        JSONArray values = j.optJSONArray("drops");
        for (int i = 0; values != null && i < values.length(); i++) {
            JSONObject v = values.getJSONObject(i);
            d.addDropValue(v.getString("g"), v.optInt("v"));
        }
        JSONArray random = j.optJSONArray("random");
        for (int i = 0; random != null && i < random.length(); i++) {
            JSONObject v = random.getJSONObject(i);
            if (v.optInt("v", -1) > 0) d.addDropRandom(v.getString("g"), v.optInt("c"), v.optInt("v"));
            else d.addDropRandom(v.getString("g"), v.optInt("c"));
        }
        JSONArray ships = j.optJSONArray("ships");
        if (ships != null && ships.length() > 0) {
            ShipRecoverySpecialData rec = ShipRecoverySpecial.getSpecialData(d, null, true, false);
            if (rec != null) {
                for (PerShipData psd : perShip(ships)) rec.addShip(psd);
            }
        }
        return d;
    }

    private static SectorEntityToken createWreck(LocationAPI loc, String id, JSONObject j) throws Exception {
        JSONObject ship = j.optJSONObject("ship");
        if (ship == null) return null;
        List<PerShipData> list = perShip(new JSONArray().put(ship));
        if (list.isEmpty()) return null;
        DerelictShipData data = new DerelictShipData(list.get(0), j.optBoolean("extraCargo"));
        data.durationDays = (float) j.optDouble("days", data.durationDays);
        CustomCampaignEntityAPI e = loc.addCustomEntity(id, null, Entities.WRECK, Factions.NEUTRAL, data);
        e.setSensorProfile(1f);
        e.setDiscoverable(true);
        return e;
    }

    private static List<PerShipData> perShip(JSONArray a) throws Exception {
        List<PerShipData> out = new ArrayList<PerShipData>();
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.getJSONObject(i);
            ShipCondition cond;
            try {
                cond = ShipCondition.valueOf(o.optString("cond", "WRECKED"));
            } catch (IllegalArgumentException ex) {
                cond = ShipCondition.WRECKED;
            }
            PerShipData psd;
            String v = o.optString("v", "");
            if (!v.isEmpty()) {
                if (!ShipJson.exists("variant", v)) continue; // a ship from a mod this game doesn't have
                psd = new PerShipData(v, cond, 0f);
            } else if (o.has("exact")) {
                FleetMemberAPI m = ShipJson.buildShip(o.getJSONObject("exact"), new ArrayList<String>());
                if (m == null) continue;
                psd = new PerShipData(m.getVariant(), cond, o.optString("name", null), Factions.NEUTRAL, 0f);
            } else {
                continue;
            }
            if (o.has("name")) psd.shipName = o.optString("name");
            out.add(psd);
        }
        return out;
    }

    /** The parts that can change later: debris salvaged, objective owner and hack, pod contents. */
    private static void update(SectorEntityToken e, JSONObject j) throws Exception {
        String kind = j.optString("kind");
        if (DEBRIS.equals(kind) && e instanceof CampaignTerrainAPI
                && ((CampaignTerrainAPI) e).getPlugin() instanceof DebrisFieldTerrainPlugin) {
            DebrisFieldTerrainPlugin p = (DebrisFieldTerrainPlugin) ((CampaignTerrainAPI) e).getPlugin();
            JSONObject o = j.optJSONObject("debris");
            if (o != null) p.getParams().density = (float) o.optDouble("density", p.getParams().density);
            if (j.optBoolean("scavenged")) p.setScavenged(true);
        } else if (OBJECTIVE.equals(kind) || STABLE.equals(kind)) {
            String f = ColonySync.localFaction(j.optString("faction", ""));
            if (f != null && !f.isEmpty() && Global.getSector().getFaction(f) != null && !f.equals(e.getFaction().getId())) {
                e.setFaction(f);
            }
            CustomCampaignEntityPlugin p = e.getCustomPlugin();
            if (p instanceof CampaignObjective && j.has("hacked")) ((CampaignObjective) p).setHacked(j.optBoolean("hacked"));
        } else if (WRECKAGE.equals(kind) && Wreckage.is(e)) {
            Wreckage.update(e, j);
        } else if (PODS.equals(kind)) {
            CargoAPI c = e.getCargo();
            if (c == null) {
                if (e instanceof CustomCampaignEntityAPI) broken((CustomCampaignEntityAPI) e);
                return;
            }
            c.clear();
            JSONArray stacks = j.optJSONArray("cargo");
            for (int i = 0; stacks != null && i < stacks.length(); i++) MarketSync.add(c, stacks.getJSONObject(i));
            if (e.getCustomPlugin() instanceof CargoPodsEntityPlugin) {
                CargoPodsEntityPlugin p = (CargoPodsEntityPlugin) e.getCustomPlugin();
                if (j.has("elapsed")) p.setElapsed((float) j.optDouble("elapsed"));
                if (j.has("extraDays")) p.setExtraDays((float) j.optDouble("extraDays"));
                if (j.optBoolean("neverExpire")) p.setNeverExpire(true);
            }
        }
    }

    // ================================================================ claims

    private static JSONObject claimOf(SectorEntityToken e) {
        try {
            return new JSONObject().put("type", String.valueOf(e.getCustomEntityType())).put("name", e.getName())
                    .put("x", Math.round(e.getLocation().x)).put("y", Math.round(e.getLocation().y));
        } catch (Exception ex) {
            return null;
        }
    }

    /** The claims: the host's from its save (made once), a friend's from the host. */
    private static JSONArray claims() {
        if (claims != null) return claims;
        claims = new JSONArray();
        if (Session.get().getState() == Session.State.HOSTING) {
            try {
                Object o = Global.getSector().getPersistentData().get(CLAIMS_KEY);
                if (o instanceof String) claims = new JSONArray((String) o);
            } catch (Exception e) {
                log.warn("[MultiSector] couldn't read the salvaged objects' list", e);
            }
        }
        return claims;
    }

    /** Host: one more salvaged object, kept in the save (not twice, and only the latest {@link #MAX_CLAIMS}). */
    private static void record(String locId, JSONObject claim) {
        try {
            JSONArray list = claims();
            for (int i = 0; i < list.length(); i++) {
                JSONObject c = list.getJSONObject(i);
                if (locId.equals(c.optString("loc")) && c.optString("type").equals(claim.optString("type"))
                        && dist(c, claim) < CLAIM_RADIUS / 4f) return;
            }
            JSONArray out = new JSONArray();
            for (int i = Math.max(0, list.length() - MAX_CLAIMS + 1); i < list.length(); i++) out.put(list.get(i));
            out.put(new JSONObject(claim.toString()).put("loc", locId));
            claims = out;
            Global.getSector().getPersistentData().put(CLAIMS_KEY, out.toString());
            nextClaims = 0; // tell everyone now
            log.info("[MultiSector] " + claim.optString("name") + " in " + locId + " is salvaged: gone on every game");
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't note a salvaged object", e);
        }
    }

    private static float dist(JSONObject a, JSONObject b) {
        float dx = (float) (a.optDouble("x") - b.optDouble("x")), dy = (float) (a.optDouble("y") - b.optDouble("y"));
        return (float) Math.sqrt(dx * dx + dy * dy);
    }

    /** Our copy of a claimed object here: the same kind, nearest to where it was, within reach. Null if none. */
    private static SectorEntityToken claimed(LocationAPI loc, JSONObject claim) {
        SectorEntityToken best = null;
        float bestD = CLAIM_RADIUS;
        for (CustomCampaignEntityAPI c : loc.getCustomEntities()) {
            if (!OTHER.equals(kind(c)) || !claim.optString("type").equals(String.valueOf(c.getCustomEntityType()))) continue;
            float dx = c.getLocation().x - (float) claim.optDouble("x"), dy = c.getLocation().y - (float) claim.optDouble("y");
            float d = (float) Math.sqrt(dx * dx + dy * dy);
            if (d < bestD) {
                bestD = d;
                best = c;
            }
        }
        return best;
    }

    /** Removes our copies of every object claimed in this place. Returns how many. */
    private static int applyClaims(LocationAPI loc) {
        JSONArray list = claims();
        if (list.length() == 0) return 0;
        String locId = FleetSync.locationId(loc);
        int n = 0;
        for (int i = 0; i < list.length(); i++) {
            JSONObject c = list.optJSONObject(i);
            if (c == null || !locId.equals(c.optString("loc"))) continue;
            SectorEntityToken e = claimed(loc, c);
            if (e == null || e == NpcSync.dialogTarget()) continue;
            log.info("[MultiSector] " + e.getName() + " (" + e.getId() + ") in " + locId
                    + " was salvaged on another game: removed here too");
            loc.removeEntity(e);
            if (loc == scanned) known.remove(e.getId());
            claimable.remove(e.getId());
            n++;
        }
        return n;
    }

    /** A save is loading: the old world's objects are gone. */
    public static void forget() {
        scanned = null;
        known.clear();
        claimable.clear();
        deferred.clear();
        claims = null;
        nextClaims = 0;
        nextOwners = 0;
        ownersFor = -1;
        ourChanges.clear();
    }
}
