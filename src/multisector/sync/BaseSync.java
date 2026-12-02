package multisector.sync;

import com.fs.starfarer.api.EveryFrameScript;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignEventListener.FleetDespawnReason;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.StarSystemAPI;
import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin;
import com.fs.starfarer.api.campaign.econ.Industry;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.impl.campaign.intel.BaseEventManager;
import com.fs.starfarer.api.impl.campaign.intel.BaseIntelPlugin;
import com.fs.starfarer.api.impl.campaign.intel.bases.LuddicPathBaseIntel;
import com.fs.starfarer.api.impl.campaign.intel.bases.LuddicPathBaseManager;
import com.fs.starfarer.api.impl.campaign.intel.bases.PirateBaseIntel;
import com.fs.starfarer.api.impl.campaign.intel.bases.PirateBaseIntel.BaseBountyData;
import com.fs.starfarer.api.impl.campaign.intel.bases.PirateBaseManager;
import com.fs.starfarer.api.impl.campaign.intel.bases.PlayerRelatedPirateBaseManager;
import com.fs.starfarer.api.util.Misc;
import multisector.net.Session;
import multisector.ui.MultiSectorConfig;
import org.apache.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pirate and Luddic Path bases, and the bounties on them, are the host's ({@code shareBases}).
 *
 * <p>Each game used to roll its own: new bases (where, which faction, how strong), a base growing stronger, and
 * the bounty a faction posts on one. So the games' bases and bounties drifted apart.
 *
 * <ul>
 * <li><b>Host:</b> every 5 s, if its bases changed, sends them all ({@code {"e":"world","w":"bases"}}): market id,
 *     kind, faction, system, name, place (orbit), size (tier, station) and the bounty on it. Again every 30 s for
 *     the bounty's days.</li>
 * <li><b>Friend</b>, once the host's list is in: its own game makes no bases (the base managers' timers are held:
 *     vanilla's, and any mod's {@code BaseEventManager} named in {@code hostOnlyEventManagers}), never grows one,
 *     and never posts a bounty on one. A host base it lacks is built here, in the host's place under the host's
 *     name, and remembers the host's market id. A base the host no longer has ends quietly here. Each base's tier
 *     and bounty are set to the host's; a bounty posted on the host is announced here as the game does.</li>
 * </ul>
 *
 * A base's raids are still each game's own. A destroyed base ends everywhere through {@link StationKills}, by
 * the host's market id ({@link #hostId}, {@link #localMarket}).
 */
public final class BaseSync {

    private static final Logger log = Global.getLogger(BaseSync.class);
    /** On a base's market built here from the host's: the host's market id. */
    static final String HOST_ID = "$multisector_hostBase";
    private static final long CHECK_NANOS = 5_000_000_000L;
    private static final long RESEND_NANOS = 30_000_000_000L;
    /** Far below any roll's threshold: a base's months counters, held so it never posts or grows on its own. */
    private static final int HELD = -1000;

    // host
    private static String sentSig = "";
    private static long nextCheck, sentAt;
    // friend
    private static boolean hostShares;
    private static final Set<String> unbuildable = new HashSet<String>();

    private BaseSync() {
    }

    static void forget() {
        sentSig = "";
        nextCheck = sentAt = 0;
        hostShares = false;
        unbuildable.clear();
    }

    static boolean handles(String w) {
        return "bases".equals(w);
    }

    // ================================================================ fields the API doesn't expose

    private static boolean triedHandles;
    private static MethodHandle pBountyGet, pBountySet, pTierGet, pTierSet, pSentSet, pMonthsTarget, pMonthsTier, pEndBounty;
    private static MethodHandle lBountyGet, lBountySet, lSentSet, lMonthsNoBounty, lEndBounty;
    private static MethodHandle prTimeout;

    private static synchronized boolean handles() {
        if (triedHandles) return pBountyGet != null;
        triedHandles = true;
        try {
            MethodHandles.Lookup me = MethodHandles.lookup();
            Class<?> p = PirateBaseIntel.class;
            MethodHandles.Lookup pl = MethodHandles.privateLookupIn(p, me);
            pBountyGet = pl.findGetter(p, "bountyData", BaseBountyData.class);
            pBountySet = pl.findSetter(p, "bountyData", BaseBountyData.class);
            pTierGet = pl.findGetter(p, "tier", PirateBaseIntel.PirateBaseTier.class);
            pTierSet = pl.findSetter(p, "tier", PirateBaseIntel.PirateBaseTier.class);
            pSentSet = pl.findSetter(p, "sentBountyUpdate", boolean.class);
            pMonthsTarget = pl.findSetter(p, "monthsWithSameTarget", int.class);
            pMonthsTier = pl.findSetter(p, "monthsAtCurrentTier", int.class);
            pEndBounty = pl.findVirtual(p, "endBounty", MethodType.methodType(void.class));
            Class<?> l = LuddicPathBaseIntel.class;
            MethodHandles.Lookup ll = MethodHandles.privateLookupIn(l, me);
            lBountyGet = ll.findGetter(l, "bountyData", BaseBountyData.class);
            lBountySet = ll.findSetter(l, "bountyData", BaseBountyData.class);
            lSentSet = ll.findSetter(l, "sentBountyUpdate", boolean.class);
            lMonthsNoBounty = ll.findSetter(l, "monthsNoBounty", int.class);
            lEndBounty = ll.findVirtual(l, "endBounty", MethodType.methodType(void.class));
            Class<?> r = PlayerRelatedPirateBaseManager.class;
            prTimeout = MethodHandles.privateLookupIn(r, me).findSetter(r, "baseCreationTimeout", int.class);
        } catch (Throwable t) {
            pBountyGet = null;
            log.warn("[MultiSector] bases can't follow the host here (" + t + "): each game keeps its own");
        }
        return pBountyGet != null;
    }

    // ================================================================ the bases on this game

    private static List<BaseIntelPlugin> bases() {
        List<BaseIntelPlugin> out = new ArrayList<BaseIntelPlugin>();
        // Every intel, by type: mods put in their own kinds (Nexerelin's NexPirateBaseIntel).
        for (IntelInfoPlugin i : Global.getSector().getIntelManager().getIntel()) {
            if (i instanceof PirateBaseIntel || i instanceof LuddicPathBaseIntel) add(out, i);
        }
        return out;
    }

    private static void add(List<BaseIntelPlugin> out, IntelInfoPlugin i) {
        BaseIntelPlugin b = (BaseIntelPlugin) i;
        if (b.isEnding() || b.isEnded() || market(b) == null) return;
        out.add(b);
    }

    private static MarketAPI market(BaseIntelPlugin b) {
        if (b instanceof PirateBaseIntel) return ((PirateBaseIntel) b).getMarket();
        if (b instanceof LuddicPathBaseIntel) return ((LuddicPathBaseIntel) b).getMarket();
        return null;
    }

    /** A base market's id on the host's game (its own, unless it was built here from the host's). */
    public static String hostId(MarketAPI m) {
        String h = m.getMemoryWithoutUpdate().getString(HOST_ID);
        return h != null && !h.isEmpty() ? h : m.getId();
    }

    /** The market on this game that is the host's market {@code hostId}. */
    public static MarketAPI localMarket(String hostId) {
        for (BaseIntelPlugin b : bases()) {
            MarketAPI m = market(b);
            if (hostId.equals(hostId(m))) return m;
        }
        return Global.getSector().getEconomy().getMarket(hostId);
    }

    private static BaseBountyData bounty(BaseIntelPlugin b) throws Throwable {
        if (b instanceof PirateBaseIntel) return (BaseBountyData) pBountyGet.invoke((PirateBaseIntel) b);
        return (BaseBountyData) lBountyGet.invoke((LuddicPathBaseIntel) b);
    }

    // ================================================================ every frame

    static void frame(Session s, long now) {
        if (!MultiSectorConfig.isShareBases()) return;
        try {
            if (s.getState() == Session.State.HOSTING) {
                if (now - nextCheck > 0 && handles()) {
                    nextCheck = now + CHECK_NANOS;
                    send(s, now);
                }
            } else if (hostShares && handles()) {
                holdOwn();
            }
        } catch (Throwable e) {
            log.warn("[MultiSector] base sync failed this frame", e);
        }
    }

    // ================================================================ host

    private static void send(Session s, long now) throws Throwable {
        JSONArray list = new JSONArray();
        StringBuilder sig = new StringBuilder();
        for (BaseIntelPlugin b : bases()) {
            JSONObject o = describe(b);
            if (o == null) continue;
            list.put(o);
            JSONObject bo = o.optJSONObject("b");
            sig.append(o.optString("id")).append('/').append(o.optString("t")).append('/').append(o.optString("st"))
                    .append('/').append(bo == null ? "-" : bo.optString("f") + bo.optInt("a")).append(';');
        }
        String sigNow = sig.toString();
        if (sigNow.equals(sentSig) && now - sentAt < RESEND_NANOS) return;
        boolean changed = !sigNow.equals(sentSig);
        sentSig = sigNow;
        sentAt = now;
        s.sendWorldEvent(new JSONObject().put("e", "world").put("w", "bases").put("l", list).toString());
        if (changed) log.info("[MultiSector] sent our " + list.length() + " bases (and their bounties) to the players");
    }

    private static JSONObject describe(BaseIntelPlugin b) throws Throwable {
        MarketAPI m = market(b);
        SectorEntityToken e = m.getPrimaryEntity();
        if (e == null || !(e.getContainingLocation() instanceof StarSystemAPI)) return null;
        JSONObject o = new JSONObject().put("id", m.getId()).put("k", b instanceof PirateBaseIntel ? "p" : "l")
                .put("f", m.getFactionId()).put("sys", e.getContainingLocation().getId()).put("n", m.getName())
                .put("c", b.getClass().getName());
        if (b instanceof PirateBaseIntel) o.put("t", ((PirateBaseIntel) b).getTier().name());
        Industry st = Misc.getStationIndustry(m);
        if (st != null) o.put("st", st.getId());
        SectorEntityToken focus = e.getOrbitFocus();
        if (focus != null && e.getOrbit() != null) {
            o.put("of", focus.getId())
                    .put("oa", Misc.getAngleInDegrees(focus.getLocation(), e.getLocation()))
                    .put("or", Misc.getDistance(focus.getLocation(), e.getLocation()))
                    .put("od", e.getOrbit().getOrbitalPeriod());
        }
        o.put("x", e.getLocation().x).put("y", e.getLocation().y);
        BaseBountyData d = bounty(b);
        if (d != null && d.bountyFaction != null) {
            o.put("b", new JSONObject().put("f", d.bountyFaction.getId()).put("a", (int) d.baseBounty)
                    .put("r", d.repChange).put("dur", d.bountyDuration).put("el", d.bountyElapsedDays));
        }
        return o;
    }

    // ================================================================ friend

    /** Our own game makes no bases, grows none, and posts no bounties on them. */
    private static void holdOwn() throws Throwable {
        PirateBaseManager pm = PirateBaseManager.getInstance();
        if (pm != null && pm.getTracker() != null) pm.getTracker().setElapsed(0f);
        LuddicPathBaseManager lm = LuddicPathBaseManager.getInstance();
        if (lm != null && lm.getTracker() != null) lm.getTracker().setElapsed(0f);
        PlayerRelatedPirateBaseManager pr = PlayerRelatedPirateBaseManager.getInstance();
        if (pr != null) prTimeout.invoke(pr, 1);
        for (String key : MultiSectorConfig.getHostOnlyEventManagers()) {
            Object o = Global.getSector().getMemoryWithoutUpdate().get(key);
            if (o instanceof BaseEventManager && ((BaseEventManager) o).getTracker() != null) {
                ((BaseEventManager) o).getTracker().setElapsed(0f);
            }
        }
        for (BaseIntelPlugin b : bases()) {
            if (b instanceof PirateBaseIntel) {
                pMonthsTarget.invoke((PirateBaseIntel) b, HELD);
                pMonthsTier.invoke((PirateBaseIntel) b, HELD);
            } else {
                lMonthsNoBounty.invoke((LuddicPathBaseIntel) b, HELD);
            }
        }
    }

    static void apply(JSONObject j) {
        if (!MultiSectorConfig.isShareBases()) return;
        Session s = Session.get();
        if (s.getState() != Session.State.CONNECTED || !handles()) return; // the host's own are the truth
        try {
            hostShares = true;
            holdOwn();
            reconcile(j.optJSONArray("l"));
        } catch (Throwable e) {
            log.warn("[MultiSector] couldn't apply the host's bases", e);
        }
    }

    private static void reconcile(JSONArray list) throws Throwable {
        if (list == null) return;
        Map<String, BaseIntelPlugin> here = new HashMap<String, BaseIntelPlugin>();
        for (BaseIntelPlugin b : bases()) here.put(hostId(market(b)), b);
        Set<String> host = new HashSet<String>();
        int built = 0, ended = 0;
        for (int i = 0; i < list.length(); i++) {
            JSONObject o = list.optJSONObject(i);
            if (o == null) continue;
            String id = o.optString("id");
            host.add(id);
            BaseIntelPlugin b = here.get(id);
            if (b == null) {
                if (unbuildable.contains(id)) continue;
                b = build(o);
                if (b == null) {
                    unbuildable.add(id);
                    continue;
                }
                built++;
            }
            follow(b, o);
        }
        SectorEntityToken talking = NpcSync.dialogTarget();
        for (Map.Entry<String, BaseIntelPlugin> e : here.entrySet()) {
            if (host.contains(e.getKey())) continue;
            MarketAPI m = market(e.getValue());
            if (m.getPrimaryEntity() != null && m.getPrimaryEntity() == talking) continue; // once the dialog closes
            end(e.getValue(), m);
            ended++;
        }
        if (built > 0 || ended > 0) {
            log.info("[MultiSector] bases follow the host's: " + built + " built here, " + ended + " ended here, "
                    + list.length() + " in all");
        }
    }

    /** A host base we don't have: made here, in the host's place, under the host's name. */
    private static BaseIntelPlugin build(JSONObject o) {
        String name = o.optString("n");
        try {
            StarSystemAPI sys = null;
            for (StarSystemAPI ss : Global.getSector().getStarSystems()) {
                if (ss.getId().equals(o.optString("sys"))) sys = ss;
            }
            if (sys == null) {
                log.info("[MultiSector] the host's base " + name + " is in a system we don't have; not built");
                return null;
            }
            BaseIntelPlugin b;
            BaseEventManager mgr;
            if ("p".equals(o.optString("k"))) {
                PirateBaseIntel.PirateBaseTier tier = PirateBaseIntel.PirateBaseTier.valueOf(o.optString("t", "TIER_1_1MODULE"));
                b = (BaseIntelPlugin) make(o.optString("c"), PirateBaseIntel.class,
                        MethodType.methodType(void.class, StarSystemAPI.class, String.class, PirateBaseIntel.PirateBaseTier.class),
                        sys, o.optString("f", "pirates"), tier);
                if (b == null) b = new PirateBaseIntel(sys, o.optString("f", "pirates"), tier);
                mgr = PirateBaseManager.getInstance();
            } else {
                b = (BaseIntelPlugin) make(o.optString("c"), LuddicPathBaseIntel.class,
                        MethodType.methodType(void.class, StarSystemAPI.class, String.class), sys, o.optString("f", "luddic_path"));
                if (b == null) b = new LuddicPathBaseIntel(sys, o.optString("f", "luddic_path"));
                mgr = LuddicPathBaseManager.getInstance();
            }
            if (b.isDone() || market(b) == null) {
                log.info("[MultiSector] couldn't build the host's base " + name + " in " + sys.getName());
                return null;
            }
            MarketAPI m = market(b);
            m.getMemoryWithoutUpdate().set(HOST_ID, o.optString("id"));
            m.setName(name);
            SectorEntityToken e = m.getPrimaryEntity();
            e.setName(name);
            SectorEntityToken focus = o.has("of") ? Global.getSector().getEntityById(o.optString("of")) : null;
            if (focus != null && focus.getContainingLocation() == sys) {
                e.setCircularOrbitWithSpin(focus, (float) o.optDouble("oa"), (float) o.optDouble("or"),
                        (float) o.optDouble("od", 100), -5f, -5f);
            } else {
                e.setFixedLocation((float) o.optDouble("x"), (float) o.optDouble("y"));
            }
            // The host's station (a Pather base's is picked at random when it's made).
            String st = o.optString("st", "");
            Industry ind = Misc.getStationIndustry(m);
            if (!st.isEmpty() && b instanceof LuddicPathBaseIntel && ind != null && !st.equals(ind.getId())) {
                m.removeIndustry(ind.getId(), null, false);
                m.addIndustry(st);
                Industry now = Misc.getStationIndustry(m);
                if (now != null) now.finishBuildingOrUpgrading();
            }
            if (mgr != null) mgr.getActive().add((EveryFrameScript) b); // advanced as the game's own are
            log.info("[MultiSector] built the host's base " + name + " in " + sys.getName());
            return b;
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't build the host's base " + name, e);
            return null;
        }
    }

    /**
     * The host's own kind of base (a mod's, such as Nexerelin's), if we have it and it's made the same way as the
     * game's; null to make the game's own.
     */
    private static Object make(String cls, Class<?> base, MethodType type, Object... args) {
        if (cls == null || cls.isEmpty() || cls.equals(base.getName())) return null;
        try {
            Class<?> c = Global.getSettings().getScriptClassLoader().loadClass(cls);
            if (!base.isAssignableFrom(c)) return null;
            return MethodHandles.publicLookup().findConstructor(c, type).invokeWithArguments(args);
        } catch (Throwable t) {
            log.info("[MultiSector] couldn't make a " + cls + " here (" + t + "); the game's own kind instead");
            return null;
        }
    }

    /** A base's size and bounty, the host's. */
    private static void follow(BaseIntelPlugin b, JSONObject o) throws Throwable {
        if (b instanceof PirateBaseIntel && o.has("t")) {
            PirateBaseIntel p = (PirateBaseIntel) b;
            PirateBaseIntel.PirateBaseTier t = PirateBaseIntel.PirateBaseTier.valueOf(o.optString("t"));
            if (p.getTier() != t) {
                pTierSet.invoke(p, t); // its station is rebuilt to match on its next update
                log.info("[MultiSector] " + market(b).getName() + " is " + t + " on the host's game");
            }
        }
        BaseBountyData have = bounty(b);
        JSONObject hb = o.optJSONObject("b");
        if (hb == null) {
            if (have != null) {
                endBounty(b); // ran out on the host's game
            }
            return;
        }
        FactionAPI f = Global.getSector().getFaction(hb.optString("f"));
        if (f == null) return;
        float dur = (float) hb.optDouble("dur", 180), el = (float) hb.optDouble("el", 0);
        if (have != null && have.bountyFaction == f && (int) have.baseBounty == hb.optInt("a")) {
            have.bountyElapsedDays = el;
            have.bountyDuration = dur;
            return;
        }
        if (dur - el < 1f) return; // about to run out there too
        BaseBountyData d = new BaseBountyData();
        d.bountyFaction = f;
        d.baseBounty = hb.optInt("a");
        d.repChange = (float) hb.optDouble("r", 0.05);
        d.bountyDuration = dur;
        d.bountyElapsedDays = el;
        if (b instanceof PirateBaseIntel) {
            pBountySet.invoke((PirateBaseIntel) b, d);
            pSentSet.invoke((PirateBaseIntel) b, false); // announced here as the game does, in comm range
        } else {
            lBountySet.invoke((LuddicPathBaseIntel) b, d);
            lSentSet.invoke((LuddicPathBaseIntel) b, false);
        }
        SectorEntityToken e = market(b).getPrimaryEntity();
        if (e != null) Misc.makeImportant(e, "baseBounty");
        log.info("[MultiSector] " + f.getDisplayName() + "'s bounty on " + market(b).getName() + " ("
                + d.baseBounty + "), from the host's game");
    }

    private static void endBounty(BaseIntelPlugin b) throws Throwable {
        if (b instanceof PirateBaseIntel) pEndBounty.invoke((PirateBaseIntel) b);
        else lEndBounty.invoke((LuddicPathBaseIntel) b);
    }

    /** A base the host doesn't have: ends here quietly (no payment), its station removed. */
    private static void end(BaseIntelPlugin b, MarketAPI m) {
        try {
            CampaignFleetAPI station = Misc.getStationFleet(m);
            if (station != null && station.isAlive()) station.despawn(FleetDespawnReason.OTHER, null);
            if (!b.isEnding() && !b.isEnded()) {
                if (m.getPrimaryEntity() != null) Misc.fadeAndExpire(m.getPrimaryEntity());
                b.endAfterDelay();
            }
            log.info("[MultiSector] " + m.getName() + " isn't on the host's game: ended here");
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't end " + m.getName(), e);
        }
    }
}
