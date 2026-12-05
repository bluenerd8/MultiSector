package multisector.sync;

import com.fs.starfarer.api.EveryFrameScript;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignEventListener.FleetDespawnReason;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.FleetAssignment;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.impl.campaign.ids.MemFlags;
import com.fs.starfarer.api.impl.campaign.intel.PersonBountyIntel;
import com.fs.starfarer.api.impl.campaign.intel.PersonBountyManager;
import com.fs.starfarer.api.util.Misc;
import multisector.character.ShipJson;
import multisector.net.Session;
import multisector.ui.MultiSectorConfig;
import org.apache.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Person bounties are the host's ({@code sharePersonBounties}).
 *
 * <ul>
 * <li><b>Host:</b> every 10 s, if its open bounties changed, sends them all
 *     ({@code {"e":"world","w":"pbounties","full":true}}) with each target's
 *     person and exact fleet. Once a minute it sends them again without the
 *     fleets, for the times; a friend missing a fleet asks ({@code "pbask"})
 *     and the next send is full.</li>
 * <li><b>Friend:</b> while connected, its own game posts no bounties (the
 *     manager's timer is held). Any it posted anyway that the host's world
 *     doesn't have are ended and their fleets removed. A host bounty it
 *     already has (one that came with the save: same person, same fleet) gets
 *     the host's days. One it doesn't have is built: the host's captain on the
 *     host's fleet, same ids, at the hideout, and shown as a
 *     {@link HostBountyIntel}. One the host no longer has ends.</li>
 * </ul>
 *
 * Who wins it is {@link BountyClaims}'s: the first to win is paid, and it
 * ends for everyone else.
 *
 * <p>A bounty doesn't run out while someone is fighting its target. The game
 * only keeps one going past its days while the target is where the player is;
 * the host's timer is the one that counts, and the host is usually somewhere
 * else. So every game says which targets it's engaged with ({@code "pbengaged"},
 * every few seconds), and the host keeps those bounties at least a day from
 * running out until the reports stop.
 */
final class HostBounties {

    private static final Logger log = Global.getLogger(HostBounties.class);
    private static final long CHECK_NANOS = 10_000_000_000L;
    private static final long RESEND_NANOS = 60_000_000_000L;
    private static final long ASK_NANOS = 15_000_000_000L;
    private static final long ENGAGED_NANOS = 5_000_000_000L;
    /** How long a friend's "engaged" report keeps its bounty from running out. */
    private static final long ENGAGED_KEEP_NANOS = 30_000_000_000L;
    /** Days a bounty being fought is kept from running out, at least. */
    private static final float ENGAGED_DAYS_LEFT = 1f;

    // host
    private static String sentSig = "";
    private static long nextCheck, sentAt;
    private static boolean fullNext;
    /** Times changed here (a bounty kept going): send them on the next check, even if nothing else did. */
    private static boolean timesNext;
    /** Bounty fleets a friend is fighting, by fleet id: when they last said so. */
    private static final Map<String, Long> engagedByFriends = new HashMap<String, Long>();
    private static final Map<String, String> engagedBy = new HashMap<String, String>();
    /** Bounties we're keeping going (said once each). */
    private static final Set<String> kept = new HashSet<String>();
    // any game
    private static long nextEngaged;
    // friend
    private static long lastAsk;
    /** The host's list has arrived this session: only then does this game stop posting its own. */
    private static boolean hostShares;
    /** Bounties we couldn't build here (by fleet id): said once. */
    private static final Set<String> unbuildable = new HashSet<String>();

    private HostBounties() {
    }

    static void forget() {
        sentSig = "";
        nextCheck = sentAt = lastAsk = 0;
        fullNext = false;
        timesNext = false;
        hostShares = false;
        unbuildable.clear();
        engagedByFriends.clear();
        engagedBy.clear();
        kept.clear();
        nextEngaged = 0;
    }

    static boolean handles(String w) {
        return "pbounties".equals(w) || "pbask".equals(w) || "pbengaged".equals(w);
    }

    /** Every frame while in a session. */
    static void frame(Session s, long now) {
        if (!MultiSectorConfig.isSharePersonBounties()) return;
        try {
            if (s.getState() == Session.State.HOSTING) {
                keepEngaged(now);
                if (now - nextCheck > 0) {
                    nextCheck = now + CHECK_NANOS;
                    send(s, now);
                }
            } else {
                if (hostShares) holdOwnPostings();
                if (now - nextEngaged > 0) {
                    nextEngaged = now + ENGAGED_NANOS;
                    reportEngaged(s);
                }
            }
        } catch (Exception e) {
            log.warn("[MultiSector] person bounty sync failed this frame", e);
        }
    }

    /** Friend: this game posts no bounties of its own; the manager's timer never runs out. */
    private static void holdOwnPostings() {
        PersonBountyManager m = PersonBountyManager.getInstance();
        if (m != null && m.getTracker() != null) m.getTracker().setElapsed(0f);
    }

    static void apply(JSONObject j) {
        if (!MultiSectorConfig.isSharePersonBounties()) return;
        Session s = Session.get();
        String w = j.optString("w");
        try {
            if ("pbengaged".equals(w)) {
                if (s.getState() != Session.State.HOSTING) return; // relayed past us: the host's business
                JSONArray a = j.optJSONArray("f");
                if (a == null) return;
                long now = System.nanoTime();
                for (int i = 0; i < a.length(); i++) {
                    String fid = a.optString(i, "");
                    if (fid.isEmpty()) continue;
                    engagedByFriends.put(fid, now);
                    engagedBy.put(fid, j.optString("by", "another player"));
                }
                keepEngaged(now);
            } else if ("pbask".equals(w)) {
                if (s.getState() != Session.State.HOSTING) return;
                fullNext = true;
                nextCheck = System.nanoTime(); // answer on the next frame
            } else if ("pbounties".equals(w)) {
                if (s.getState() != Session.State.CONNECTED) return; // the host's own are the truth
                hostShares = true;
                reconcile(s, j);
            }
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't apply the host's person bounties", e);
        }
    }

    // ================================================================ fights with a target

    /** A bounty target being fought or talked to on this game, or held or shown in another player's battle here. */
    static boolean engagedHere(CampaignFleetAPI f) {
        if (f == null || f.isExpired() || f.getContainingLocation() == null) return false;
        return busy(f) || FleetLocks.isHeld(f) || FleetLocks.isActive(f) || BattleView.isShown(f);
    }

    /** Friend: the host's targets we're fighting, so its timer holds. */
    private static void reportEngaged(Session s) throws Exception {
        JSONArray fids = new JSONArray();
        for (HostBountyIntel h : mirrors()) {
            if (h.isOpen() && engagedHere(h.getFleet())) fids.put(h.getFleetId());
        }
        for (PersonBountyIntel b : ownBounties()) {
            if (b.getResult() != null || b.isEnding() || b.isEnded()) continue;
            if (engagedHere(b.getFleet())) fids.put(b.getFleet().getId());
        }
        if (fids.length() == 0) return;
        s.sendWorldEvent(new JSONObject().put("e", "world").put("w", "pbengaged").put("f", fids)
                .put("by", s.playerName(s.getMyId())).toString());
    }

    /** Host: a bounty someone is fighting is kept at least a day from running out. */
    private static void keepEngaged(long now) {
        PersonBountyManager mgr = PersonBountyManager.getInstance();
        if (mgr == null) return;
        for (java.util.Iterator<Map.Entry<String, Long>> it = engagedByFriends.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, Long> e = it.next();
            if (now - e.getValue() > ENGAGED_KEEP_NANOS) {
                engagedBy.remove(e.getKey());
                it.remove();
            }
        }
        for (EveryFrameScript es : mgr.getActive()) {
            if (!(es instanceof PersonBountyIntel)) continue;
            PersonBountyIntel b = (PersonBountyIntel) es;
            CampaignFleetAPI f = b.getFleet();
            if (f == null || b.getResult() != null || b.isEnding() || b.isEnded()) continue;
            String who = engagedBy.get(f.getId());
            if (who == null && engagedHere(f)) who = "the host";
            if (who == null) {
                kept.remove(f.getId());
                continue;
            }
            float left = b.getDuration() - b.getElapsedDays();
            if (left >= ENGAGED_DAYS_LEFT) continue;
            b.setDuration(b.getElapsedDays() + ENGAGED_DAYS_LEFT);
            Misc.makeImportant(f, "pbe", ENGAGED_DAYS_LEFT + 20f); // the game's own hold on the fleet, kept as long
            if (kept.add(f.getId())) {
                String name = b.getPerson() == null ? "?" : b.getPerson().getNameString();
                log.info("[MultiSector] the bounty on " + name + " would run out, but " + who
                        + " is fighting its target: kept going until they're done");
                timesNext = true;
                nextCheck = now; // everyone gets the new days now
            }
        }
    }

    // ================================================================ host

    private static List<PersonBountyIntel> openOnHost() {
        List<PersonBountyIntel> open = new ArrayList<PersonBountyIntel>();
        PersonBountyManager mgr = PersonBountyManager.getInstance();
        if (mgr == null) return open;
        for (EveryFrameScript es : mgr.getActive()) {
            if (!(es instanceof PersonBountyIntel)) continue;
            PersonBountyIntel b = (PersonBountyIntel) es;
            if (b.getResult() != null || b.isEnding() || b.isEnded()) continue;
            if (b.getFleet() == null || b.getPerson() == null || b.getFaction() == null) continue;
            open.add(b);
        }
        return open;
    }

    private static void send(Session s, long now) throws Exception {
        List<PersonBountyIntel> open = openOnHost();
        List<String> ids = new ArrayList<String>();
        for (PersonBountyIntel b : open) ids.add(b.getFleet().getId());
        Collections.sort(ids);
        String sig = ids.toString();
        boolean changed = !sig.equals(sentSig);
        if (!changed && !fullNext && !timesNext && now - sentAt < RESEND_NANOS) return;
        timesNext = false;
        boolean full = changed || fullNext;
        fullNext = false;
        sentSig = sig;
        sentAt = now;
        JSONArray list = new JSONArray();
        for (PersonBountyIntel b : open) list.put(describe(b, full));
        s.sendWorldEvent(new JSONObject().put("e", "world").put("w", "pbounties").put("full", full)
                .put("list", list).toString());
        if (changed) log.info("[MultiSector] sent the host's " + open.size() + " person bounties to everyone");
    }

    private static JSONObject describe(PersonBountyIntel b, boolean full) throws Exception {
        CampaignFleetAPI f = b.getFleet();
        PersonAPI p = b.getPerson();
        JSONObject o = new JSONObject();
        o.put("fid", f.getId()).put("pid", p.getId()).put("fac", b.getFaction().getId());
        o.put("des", b.getBountyType() == PersonBountyIntel.BountyType.DESERTER);
        o.put("lvl", b.getLevel()).put("cr", b.getBountyCredits());
        o.put("dur", b.getDuration()).put("el", b.getElapsedDays());
        o.put("hide", b.getHideoutLocation() == null ? "" : b.getHideoutLocation().getId());
        if (!full) return o;
        o.put("person", ShipJson.person(p, p.getStats()));
        o.put("fleet", FleetLocks.exactCopy(f));
        if (f.getContainingLocation() != null) {
            o.put("loc", FleetSync.locationId(f.getContainingLocation()));
            o.put("x", f.getLocation().x).put("y", f.getLocation().y);
        }
        return o;
    }

    // ================================================================ friend

    /** Our copies of the host's bounties: running ones (sector scripts) and finished ones still in the intel list. */
    static List<HostBountyIntel> mirrors() {
        Set<HostBountyIntel> seen = Collections.newSetFromMap(new IdentityHashMap<HostBountyIntel, Boolean>());
        List<HostBountyIntel> out = new ArrayList<HostBountyIntel>();
        for (EveryFrameScript es : Global.getSector().getScripts()) {
            if (es instanceof HostBountyIntel && seen.add((HostBountyIntel) es)) out.add((HostBountyIntel) es);
        }
        for (IntelInfoPlugin i : Global.getSector().getIntelManager().getIntel(HostBountyIntel.class)) {
            if (seen.add((HostBountyIntel) i)) out.add((HostBountyIntel) i);
        }
        return out;
    }

    /** Every game bounty this game knows (posted, queued or recently ended). */
    private static List<PersonBountyIntel> ownBounties() {
        Set<PersonBountyIntel> seen = Collections.newSetFromMap(new IdentityHashMap<PersonBountyIntel, Boolean>());
        List<PersonBountyIntel> out = new ArrayList<PersonBountyIntel>();
        PersonBountyManager mgr = PersonBountyManager.getInstance();
        if (mgr != null) {
            for (EveryFrameScript es : mgr.getActive()) {
                if (es instanceof PersonBountyIntel && seen.add((PersonBountyIntel) es)) out.add((PersonBountyIntel) es);
            }
        }
        for (IntelInfoPlugin i : Global.getSector().getIntelManager().getIntel(PersonBountyIntel.class)) {
            if (i instanceof PersonBountyIntel && seen.add((PersonBountyIntel) i)) out.add((PersonBountyIntel) i);
        }
        return out;
    }

    private static boolean busy(CampaignFleetAPI f) {
        return f != null && (f.getBattle() != null || NpcSync.dialogTarget() == f);
    }

    private static void reconcile(Session s, JSONObject j) throws Exception {
        JSONArray list = j.optJSONArray("list");
        if (list == null) return;
        boolean full = j.optBoolean("full");
        Map<String, JSONObject> byFleet = new HashMap<String, JSONObject>();
        Map<String, JSONObject> byPerson = new HashMap<String, JSONObject>();
        for (int i = 0; i < list.length(); i++) {
            JSONObject o = list.getJSONObject(i);
            byFleet.put(o.optString("fid"), o);
            byPerson.put(o.optString("pid"), o);
        }
        Set<String> haveFleet = new HashSet<String>(), havePerson = new HashSet<String>();
        PersonBountyManager mgr = PersonBountyManager.getInstance();
        Set<EveryFrameScript> posted = Collections.newSetFromMap(new IdentityHashMap<EveryFrameScript, Boolean>());
        if (mgr != null) posted.addAll(mgr.getActive());

        // The game's own bounties here: the host's (from the save) get its days; the rest weren't posted there.
        for (PersonBountyIntel b : ownBounties()) {
            String fid = b.getFleet() == null ? "" : b.getFleet().getId();
            String pid = b.getPerson() == null ? "" : b.getPerson().getId();
            haveFleet.add(fid);
            havePerson.add(pid);
            if (b.getResult() != null || b.isEnding() || b.isEnded()) continue;
            JSONObject o = byFleet.containsKey(fid) ? byFleet.get(fid) : byPerson.get(pid);
            if (o != null) {
                b.setDuration((float) o.optDouble("dur", b.getDuration()));
                b.setElapsedDays((float) o.optDouble("el", b.getElapsedDays()));
                continue;
            }
            // Only the game's own posting board's: another mod's bounties built on this class are its own business.
            if (!posted.contains(b) || b.getClass() != PersonBountyIntel.class) continue;
            if (engagedHere(b.getFleet())) continue; // next time
            endOwn(b);
        }

        // Our copies of the host's bounties.
        for (HostBountyIntel h : mirrors()) {
            haveFleet.add(h.getFleetId());
            havePerson.add(h.getPersonId());
            if (!h.isOpen()) continue;
            JSONObject o = byFleet.get(h.getFleetId());
            if (o != null) {
                h.matchTime((float) o.optDouble("dur"), (float) o.optDouble("el"), (float) o.optDouble("cr", 0));
            } else if (!engagedHere(h.getFleet())) {
                h.endFromHost("");
                log.info("[MultiSector] the host's bounty on " + h.getPerson().getNameString() + " is over there; ended here");
            }
        }

        // New ones.
        boolean missing = false;
        for (int i = 0; i < list.length(); i++) {
            JSONObject o = list.getJSONObject(i);
            String fid = o.optString("fid"), pid = o.optString("pid");
            if (haveFleet.contains(fid) || havePerson.contains(pid) || unbuildable.contains(fid)) continue;
            if (!o.has("fleet")) {
                missing = true;
                continue;
            }
            if (Global.getSector().getEntityById(fid) != null) continue; // a fleet with that id is already here
            if (!build(o)) {
                unbuildable.add(fid);
                log.warn("[MultiSector] couldn't show the host's bounty " + fid + " here");
            }
        }
        if (missing && !full) {
            long now = System.nanoTime();
            if (now - lastAsk > ASK_NANOS || lastAsk == 0) {
                lastAsk = now;
                s.sendWorldEvent(new JSONObject().put("e", "world").put("w", "pbask").toString());
            }
        }
    }

    /** A bounty this game posted that the host's world doesn't have: gone, usually before it's shown. */
    private static void endOwn(PersonBountyIntel b) {
        CampaignFleetAPI f = b.getFleet(); // the bounty lets go of it as it ends
        String name = b.getPerson() == null ? "?" : b.getPerson().getNameString();
        Global.getSector().getIntelManager().unqueueIntel(b);
        b.endImmediately();
        if (f != null && !f.isExpired() && f.getContainingLocation() != null) {
            f.despawn(FleetDespawnReason.OTHER, null);
            if (f.getContainingLocation() != null) f.getContainingLocation().removeEntity(f);
        }
        log.info("[MultiSector] ended this game's own bounty on " + name + " (not in the host's world)");
    }

    /** The host's bounty, here: its captain on its fleet, same ids, at its hideout. */
    private static boolean build(JSONObject o) throws Exception {
        String fid = o.optString("fid"), pid = o.optString("pid"), fac = o.optString("fac");
        if (fid.isEmpty() || pid.isEmpty()) return false;
        if (Global.getSector().getFaction(fac) == null) return false;
        SectorEntityToken hide = Global.getSector().getEntityById(o.optString("hide"));
        if (hide == null || hide.getContainingLocation() == null) return false;
        boolean deserter = o.optBoolean("des");
        String fleetFaction = deserter ? fac : Factions.PIRATES;

        PersonAPI p = Global.getFactory().createPerson();
        p.setId(pid);
        p.setFaction(fleetFaction);
        ShipJson.applyPerson(p, p.getStats(), o.getJSONObject("person"), null);

        JSONObject fj = o.getJSONObject("fleet");
        String name = fj.optString("name", p.getName().getLast() + "'s Fleet");
        CampaignFleetAPI f = Global.getFactory().createEmptyFleet(fleetFaction, name, true);
        f.setId(fid);
        f.setCommander(p);
        FleetMemberAPI flag = FleetLocks.fillExact(f, fj.getJSONArray("ships"), null);
        if (flag == null) return false;
        if (flag.getCaptain() != p) flag.setCaptain(p); // the target always commands the flagship
        f.setCommander(p);

        float dur = (float) o.optDouble("dur", PersonBountyIntel.MAX_DURATION);
        float el = (float) o.optDouble("el", 0);
        Misc.makeImportant(f, "pbe", Math.max(1f, dur - el) + 20f);
        f.getMemoryWithoutUpdate().set(MemFlags.MEMORY_KEY_PIRATE, true);
        f.getMemoryWithoutUpdate().set(MemFlags.FLEET_NO_MILITARY_RESPONSE, true);
        f.setNoFactionInName(true);
        f.setFaction(Factions.NEUTRAL, true);
        f.setName(name);

        LocationAPI loc = hide.getContainingLocation();
        loc.addEntity(f);
        if (o.has("x") && FleetSync.locationId(loc).equals(o.optString("loc"))) {
            f.setLocation((float) o.optDouble("x"), (float) o.optDouble("y"));
        } else {
            f.setLocation(hide.getLocation().x - 500, hide.getLocation().y + 500);
        }
        f.getAI().addAssignment(FleetAssignment.ORBIT_AGGRESSIVE, hide, 1000000f, null);

        HostBountyIntel b = new HostBountyIntel(pid, fid, fac, deserter, o.optInt("lvl"),
                (float) o.optDouble("cr", 0), dur, el, p, f, hide);
        f.addEventListener(b);
        Global.getSector().addScript(b);
        Global.getSector().getIntelManager().queueIntel(b);
        log.info("[MultiSector] the host's bounty on " + p.getNameString() + " (" + f.getFleetData().getNumMembers()
                + " ships, near " + hide.getName() + ") is posted here too");
        return true;
    }
}
