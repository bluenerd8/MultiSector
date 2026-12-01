package multisector.sync;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.PlanetAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.StarSystemAPI;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.campaign.econ.MarketConditionAPI;
import com.fs.starfarer.api.campaign.listeners.ListenerUtil;
import com.fs.starfarer.api.impl.campaign.ids.Conditions;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.impl.campaign.ids.Industries;
import com.fs.starfarer.api.impl.campaign.ids.Submarkets;
import com.fs.starfarer.api.impl.campaign.ids.Tags;
import com.fs.starfarer.api.impl.campaign.submarkets.StoragePlugin;
import multisector.net.Session;
import multisector.ui.MultiSectorConfig;
import org.apache.log4j.Logger;
import org.json.JSONObject;
import org.lwjgl.util.vector.Vector2f;

/**
 * A joining player's own-faction start (Nexerelin's "Own faction"): their
 * homeworld colony, as a real new game gives one.
 *
 * <ul>
 * <li><b>The host picks the planet</b> and keeps it reserved in its save, so
 *     no two players get the same one: an uncolonised planet in a system with
 *     no markets, not hidden, Remnant or otherwise unsafe, hazard 175% or less,
 *     the best mix of low hazard, resources and nearness to the core.</li>
 * <li><b>The friend's game founds it</b> as its own colony, the way the game
 *     does when a player establishes one (size 3, Population and
 *     Infrastructure, a spaceport, farming or mining where the planet has the
 *     resources). {@link ColonySync} then carries it to the host's save and to
 *     everyone else, like any colony they found.</li>
 * </ul>
 * Messages on the world-object channel: {@code {"e":"homeworldask","owner"}}
 * from the friend (every 10 s until answered), and
 * {@code {"e":"homeworld","owner","loc","planet"}} (or {@code "none":true})
 * from the host.
 */
public final class Homeworld {

    private static final Logger log = Global.getLogger(Homeworld.class);

    /** A friend's copy: their own-faction start is still to get its homeworld. */
    private static final String WANT_KEY = "$multisector_wantHomeworld";
    /** Host's save: owner -> {loc, planet}, the homeworlds handed out. */
    private static final String RESERVED_KEY = "multisector_homeworlds";

    private static final long ASK_NANOS = 10_000_000_000L;
    private static final float MAX_HAZARD = 1.75f;
    /** A friend's homeworld scores at least this (Nexerelin wants 2). */
    private static final float MIN_SCORE = 3f;
    /** A friend's homeworld's hazard is brought down to this first. */
    private static final float GOOD_HAZARD = 1.25f;
    /** Nexerelin gives a system with a gate +1; not for friends' homeworlds. */
    private static final float GATE_BONUS = 0f;
    /** Farther than this from the core (hyperspace units) isn't "the usual areas". */
    private static final float MAX_DISTANCE = 25000f;

    private static long nextAsk;

    private Homeworld() {
    }

    /** The new character took the own-faction start: a homeworld once we're connected. */
    public static void want() {
        Global.getSector().getPersistentData().put(WANT_KEY, Boolean.TRUE);
        nextAsk = 0;
    }

    private static boolean wanted() {
        return Boolean.TRUE.equals(Global.getSector().getPersistentData().get(WANT_KEY));
    }

    static boolean handles(JSONObject j) {
        String e = j.optString("e");
        return "homeworldask".equals(e) || "homeworld".equals(e);
    }

    /** A friend's game, connected: ask the host until it answers. */
    static void frame(Session s, long now) {
        if (s.getState() != Session.State.CONNECTED || s.getMyId() < 0 || !wanted()) return;
        if (now - nextAsk < 0) return;
        nextAsk = now + ASK_NANOS;
        try {
            s.sendWorldEvent(new JSONObject().put("e", "homeworldask").put("owner", me(s)).toString());
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't ask the host for our homeworld", e);
        }
    }

    static void apply(JSONObject j) {
        Session s = Session.get();
        String owner = j.optString("owner", "");
        if (owner.isEmpty()) return;
        try {
            if ("homeworldask".equals(j.optString("e"))) {
                if (s.getState() == Session.State.HOSTING) answer(s, owner);
                return;
            }
            if (s.getState() != Session.State.CONNECTED || !owner.equals(me(s)) || !wanted()) return;
            if (j.optBoolean("none")) {
                Global.getSector().getPersistentData().remove(WANT_KEY);
                Global.getSector().getPersistentData().remove(StartLocation.TO_HOMEWORLD_KEY); // stays where it started
                log.info("[MultiSector] the host found no planet for our homeworld");
                s.notice("No free planet near the core for your homeworld. Found a colony yourself when you find one.");
                return;
            }
            LocationAPI loc = FleetSync.findLocation(j.optString("loc"));
            SectorEntityToken p = loc == null ? null : loc.getEntityById(j.optString("planet"));
            if (!(p instanceof PlanetAPI) || p.getMarket() == null) {
                log.warn("[MultiSector] our homeworld " + j.optString("planet") + " isn't in this copy of the world");
                return; // asked again in a moment; the host keeps the same answer
            }
            Global.getSector().getPersistentData().remove(WANT_KEY);
            if (!p.getMarket().isPlanetConditionMarketOnly()) {
                Global.getSector().getPersistentData().remove(StartLocation.TO_HOMEWORLD_KEY);
                log.warn("[MultiSector] our homeworld " + p.getName() + " is already a colony here");
                s.notice("Your homeworld " + p.getName() + " is already someone's colony. Found one yourself instead.");
                return;
            }
            found((PlanetAPI) p, (float) j.optDouble("min", MIN_SCORE));
        } catch (Exception e) {
            log.warn("[MultiSector] homeworld message failed", e);
        }
    }

    // ================================================================ host

    private static void answer(Session s, String owner) throws Exception {
        JSONObject all = reserved();
        JSONObject mine = all.optJSONObject(owner);
        if (mine == null) {
            PlanetAPI p = pick(all);
            if (p == null) {
                log.info("[MultiSector] no planet free for " + owner + "'s homeworld");
                s.sendWorldEvent(new JSONObject().put("e", "homeworld").put("owner", owner).put("none", true).toString());
                return;
            }
            mine = new JSONObject().put("loc", FleetSync.locationId(p.getContainingLocation())).put("planet", p.getId())
                    .put("name", p.getName());
            all.put(owner, mine);
            Global.getSector().getPersistentData().put(RESERVED_KEY, all.toString());
            log.info("[MultiSector] " + owner + "'s homeworld: " + p.getName() + " in " + p.getContainingLocation().getName());
            s.notice(owner + " started their own faction: their homeworld is " + p.getName() + ".");
        }
        s.sendWorldEvent(new JSONObject().put("e", "homeworld").put("owner", owner).put("loc", mine.optString("loc"))
                .put("planet", mine.optString("planet")).put("min", target()).toString());
    }

    private static JSONObject reserved() {
        Object o = Global.getSector().getPersistentData().get(RESERVED_KEY);
        try {
            return o instanceof String ? new JSONObject((String) o) : new JSONObject();
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    /**
     * The best free planet near the core, or null. Tried strictest first, as
     * Nexerelin picks a homeworld; each later try lets more in:
     * <ol>
     * <li>a system with no markets, within 25,000 of the core, hazard at most 175%;</li>
     * <li>neighbours allowed;</li>
     * <li>within 45,000, hazard at most 250%.</li>
     * </ol>
     * Hidden, Remnant and cut-off systems are never used; "unsafe" ones only in the last try.
     */
    private static PlanetAPI pick(JSONObject taken) {
        java.util.Set<String> reservedIds = new java.util.HashSet<String>();
        java.util.Iterator<?> it = taken.keys();
        while (it.hasNext()) {
            JSONObject r = taken.optJSONObject((String) it.next());
            if (r != null) reservedIds.add(r.optString("planet"));
        }
        Vector2f core = coreCenter();
        MultiSectorConfig.refreshHostSettings(); // the launcher's Host settings tab, as they are now
        boolean avoidClaimed = MultiSectorConfig.isFriendHomeworldAvoidClaimed();
        log.info("[MultiSector] friends' homeworld settings: avoid claimed " + avoidClaimed + ", systems "
                + MultiSectorConfig.getFriendHomeworldNeighbours() + ", never " + MultiSectorConfig.getFriendHomeworldExclude());
        String nb = MultiSectorConfig.getFriendHomeworldNeighbours();
        // Unclaimed systems first, through every pass; claimed ones only if nothing else will do.
        PlanetAPI p = passes(reservedIds, core, nb, !avoidClaimed);
        if (p == null && avoidClaimed) {
            log.warn("[MultiSector] no unclaimed system has a homeworld for a friend; trying claimed ones (the claiming"
                    + " faction may take offence)");
            p = passes(reservedIds, core, nb, true);
        }
        return p;
    }

    /**
     * The search passes, strictest first, by the host's friendHomeworldNeighbours: emptyOnly (empty systems,
     * near then far), emptyFirst (empty, then with colonies, then far), allow (any system, near then far).
     */
    private static PlanetAPI passes(java.util.Set<String> reservedIds, Vector2f core, String nb, boolean allowClaimed) {
        PlanetAPI p = null;
        if (!"allow".equals(nb)) p = pick(reservedIds, core, true, MAX_DISTANCE, MAX_HAZARD, false, allowClaimed);
        if (p == null && !"emptyOnly".equals(nb)) p = pick(reservedIds, core, false, MAX_DISTANCE, MAX_HAZARD, false, allowClaimed);
        if (p == null) p = pick(reservedIds, core, "emptyOnly".equals(nb), 45000f, 2.5f, true, allowClaimed);
        return p;
    }

    private static PlanetAPI pick(java.util.Set<String> reservedIds, Vector2f core, boolean noNeighbours, float maxDist,
                                  float maxHazard, boolean allowUnsafe, boolean allowClaimed) {
        int systems = 0, tagged = 0, neighbours = 0, far = 0, planets = 0, colonised = 0, hazard = 0, claimed = 0;
        java.util.Set<String> exclude = MultiSectorConfig.getFriendHomeworldExclude();
        PlanetAPI best = null;
        float bestScore = -Float.MAX_VALUE;
        for (StarSystemAPI sys : Global.getSector().getStarSystems()) {
            systems++;
            if (sys.hasTag(Tags.THEME_HIDDEN) || sys.hasTag(Tags.THEME_REMNANT) || sys.hasTag(Tags.SYSTEM_CUT_OFF_FROM_HYPER)
                    || (!allowUnsafe && sys.hasTag(Tags.THEME_UNSAFE)) || nexSkips(sys)) {
                tagged++;
                continue;
            }
            if (noNeighbours && !Global.getSector().getEconomy().getMarkets(sys).isEmpty()) {
                neighbours++;
                continue;
            }
            float dist = Vector2f.sub(sys.getLocation(), core, null).length();
            if (dist > maxDist) {
                far++;
                continue;
            }
            if (!allowClaimed && claimedBy(sys) != null) {
                claimed++;
                continue;
            }
            for (PlanetAPI p : sys.getPlanets()) {
                if (p.isStar()) continue;
                planets++;
                MarketAPI m = p.getMarket();
                if (m == null || !m.isPlanetConditionMarketOnly() || reservedIds.contains(p.getId())
                        || m.getMemoryWithoutUpdate().contains(ColonySync.OWNER)) {
                    colonised++;
                    continue;
                }
                if (m.getHazardValue() > maxHazard) {
                    hazard++;
                    continue;
                }
                if (exclude.contains(p.getId().toLowerCase(java.util.Locale.ROOT))
                        || (p.getName() != null && exclude.contains(p.getName().toLowerCase(java.util.Locale.ROOT)))) {
                    colonised++;
                    continue;
                }
                if (m.getMemoryWithoutUpdate().getBoolean("$nex_noColonize") || "ancyra".equals(p.getId())
                        || p.isGasGiant() || p.hasTag(Tags.NOT_RANDOM_MISSION_TARGET) || inCorona(p, sys)) {
                    colonised++;
                    continue;
                }
                // Nexerelin's desirability first; nearer the core breaks ties.
                float score = desirability(m, sys) * 100f - dist / 400f;
                if (score > bestScore) {
                    bestScore = score;
                    best = p;
                }
            }
        }
        log.info("[MultiSector] homeworld search (" + (noNeighbours ? "no neighbours, " : "") + (allowClaimed ? "claimed allowed, " : "")
                + "within " + (int) maxDist + ", hazard <= " + Math.round(maxHazard * 100) + "%): " + systems + " systems, " + tagged
                + " hidden/Remnant/unsafe, " + neighbours + " with markets, " + far + " too far, " + claimed + " claimed; "
                + planets + " planets, " + colonised
                + " taken or without a market, " + hazard + " too hazardous -> " + (best == null ? "none" : best.getName()));
        return best;
    }

    /**
     * The faction that claims a system, as the game decides it (Misc.getClaimingFaction): one named on the
     * system ($claimingFaction: Penelope's Star, Duzahk, Tia-Taxet), or the strongest territorial faction with a
     * colony there. Players' own colonies don't claim. Null if nobody does.
     */
    private static String claimedBy(StarSystemAPI sys) {
        try {
            if (sys.getCenter() != null) {
                com.fs.starfarer.api.campaign.FactionAPI f = com.fs.starfarer.api.util.Misc.getClaimingFaction(sys.getCenter());
                return f == null ? null : f.getId();
            }
            String id = sys.getMemoryWithoutUpdate().getString(com.fs.starfarer.api.impl.campaign.ids.MemFlags.CLAIMING_FACTION);
            return id == null || id.isEmpty() ? null : id;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Systems Nexerelin never puts a homeworld in. */
    private static boolean nexSkips(StarSystemAPI sys) {
        if (sys.hasTag(Tags.THEME_DERELICT_SURVEY_SHIP) || sys.hasTag(Tags.THEME_DERELICT_MOTHERSHIP)
                || sys.hasTag(Tags.THEME_DERELICT_CRYOSLEEPER) || sys.hasTag("theme_plaguebearers") || sys.hasPulsar()) return true;
        if (sys.getStar() != null && sys.getStar().getSpec().isBlackHole()) return true;
        String n = sys.getBaseName();
        return "Styx".equals(n) || "Ascalon".equals(n);
    }

    private static boolean inCorona(PlanetAPI p, StarSystemAPI sys) {
        for (com.fs.starfarer.api.campaign.CampaignTerrainAPI t : sys.getTerrainCopy()) {
            if (t.getPlugin() instanceof com.fs.starfarer.api.impl.campaign.terrain.StarCoronaTerrainPlugin
                    && t.getPlugin().containsEntity(p)) return true;
        }
        return false;
    }

    /** Nexerelin's homeworld score (ExerelinProcGen.getDesirability), its gate bonus set by GATE_BONUS; we want MIN_SCORE. */
    static float desirability(MarketAPI m, StarSystemAPI sys) {
        float d = 0.5f;
        for (MarketConditionAPI c : m.getConditions()) d += desirability(c.getId());
        if (sys != null && !sys.getEntitiesWithTag(Tags.GATE).isEmpty()) d += GATE_BONUS;
        return d;
    }

    private static float desirability(String id) {
        switch (id) {
            case Conditions.HABITABLE: return 2;
            case Conditions.MILD_CLIMATE: return 0.5f;
            case Conditions.ORE_MODERATE: case Conditions.RARE_ORE_MODERATE: case Conditions.ORGANICS_COMMON: return 0.15f;
            case Conditions.ORE_ABUNDANT: case Conditions.RARE_ORE_ABUNDANT: case Conditions.ORGANICS_ABUNDANT:
            case Conditions.VOLATILES_TRACE: return 0.3f;
            case Conditions.ORE_RICH: case Conditions.RARE_ORE_RICH: case Conditions.ORGANICS_PLENTIFUL:
            case Conditions.VOLATILES_DIFFUSE: return 0.6f;
            case Conditions.ORE_ULTRARICH: case Conditions.RARE_ORE_ULTRARICH: case Conditions.VOLATILES_ABUNDANT: return 1f;
            case Conditions.VOLATILES_PLENTIFUL: return 1.5f;
            case Conditions.FARMLAND_ADEQUATE: case Conditions.WATER_SURFACE: return 0.2f;
            case Conditions.FARMLAND_RICH: return 0.35f;
            case Conditions.FARMLAND_BOUNTIFUL: return 0.6f;
            case Conditions.NO_ATMOSPHERE: return 0;
            case Conditions.HIGH_GRAVITY: return -0.5f;
        }
        float h = hazardOf(id);
        return h >= 0.5f ? -0.3f : h >= 0.25f ? -0.15f : 0;
    }

    private static float hazardOf(String id) {
        com.fs.starfarer.api.impl.campaign.procgen.ConditionGenDataSpec g = (com.fs.starfarer.api.impl.campaign.procgen.ConditionGenDataSpec)
                Global.getSettings().getSpec(com.fs.starfarer.api.impl.campaign.procgen.ConditionGenDataSpec.class, id, true);
        return g == null ? 0 : g.getHazard();
    }

    private static float hazard(MarketAPI m) {
        float h = 1f;
        for (MarketConditionAPI c : m.getConditions()) h += hazardOf(c.getId());
        return h;
    }

    /**
     * The score a friend's homeworld is brought up to: the host's own
     * homeworld's (Nexerelin's, else the host's biggest colony), worked out
     * now, so it follows the host's world; never under MIN_SCORE (3).
     */
    private static float target() {
        MarketAPI home = null;
        try {
            Object e = Class.forName("exerelin.campaign.SectorManager").getMethod("getHomeworld").invoke(null);
            if (e instanceof SectorEntityToken) home = ((SectorEntityToken) e).getMarket();
        } catch (Throwable ignored) {
            // no Nexerelin
        }
        if (home == null || !home.isPlayerOwned()) {
            home = null;
            for (MarketAPI m : Global.getSector().getEconomy().getMarketsCopy()) {
                if (!m.isPlayerOwned() || m.getMemoryWithoutUpdate().contains(ColonySync.OWNER)) continue;
                if (home == null || m.getSize() > home.getSize()) home = m;
            }
        }
        if (home == null) return MIN_SCORE;
        float score = desirability(home, home.getStarSystem());
        log.info("[MultiSector] the host's homeworld " + home.getName() + " scores " + score
                + "; friends' homeworlds are brought up to " + Math.max(score, MIN_SCORE));
        return Math.max(score, MIN_SCORE);
    }

    /**
     * Brings a friend's homeworld up to standard, hazard first:
     * <ol>
     * <li>its worst hazards are eased, one at a time, toward 125% (GOOD_HAZARD),
     * stopping as soon as it scores the target;</li>
     * <li>then, if it still scores under the target (the host's homeworld, at
     * least 3): habitable, then a mild climate, then more hazards go.</li>
     * </ol>
     * A condition with a milder step is eased to it (extreme cold to cold)
     * rather than taken off. Deposits and water are never touched. The
     * host's save gets the same conditions with the colony (ColonySync).
     */
    private static void upgrade(PlanetAPI planet, float min) {
        MarketAPI m = planet.getMarket();
        StarSystemAPI sys = planet.getStarSystem();
        java.util.List<String> changes = new java.util.ArrayList<String>();
        float before = desirability(m, sys), hazardBefore = hazard(m);
        // Step 1: ease its hazards toward 125%, stopping as soon as it scores the target (never over 175%).
        while ((hazard(m) > MAX_HAZARD || (hazard(m) > GOOD_HAZARD && desirability(m, sys) < min - 0.001f))
                && removeWorstHazard(m, changes)) {
            // eased one
        }
        if (desirability(m, sys) < min - 0.001f && !m.hasCondition(Conditions.HABITABLE)) {
            m.addCondition(Conditions.HABITABLE);
            changes.add("+habitable");
        }
        if (desirability(m, sys) < min - 0.001f && !m.hasCondition(Conditions.MILD_CLIMATE)) {
            m.addCondition(Conditions.MILD_CLIMATE);
            changes.add("+mild climate");
        }
        while (desirability(m, sys) < min - 0.001f && removeWorstHazard(m, changes)) {
            // step 2: score up to the target
        }
        if (changes.isEmpty()) return;
        m.reapplyConditions();
        log.info("[MultiSector] homeworld " + planet.getName() + " brought up (target score " + min + ", hazard "
                + Math.round(GOOD_HAZARD * 100) + "%): " + changes + "; score " + before + " -> " + desirability(m, sys)
                + ", hazard " + Math.round(hazardBefore * 100) + "% -> " + Math.round(hazard(m) * 100) + "%");
    }

    /** Eases or takes off its most hazardous bad condition (high gravity counts as the worst); false if none is left. */
    private static boolean removeWorstHazard(MarketAPI m, java.util.List<String> changes) {
        MarketConditionAPI worst = null;
        float worstHazard = 0;
        for (MarketConditionAPI c : m.getConditions()) {
            if (desirability(c.getId()) > 0) continue; // water surface: a bonus, kept
            float h = Conditions.HIGH_GRAVITY.equals(c.getId()) ? 0.6f : hazardOf(c.getId());
            if (h > worstHazard) {
                worstHazard = h;
                worst = c;
            }
        }
        if (worst == null) return false;
        String milder = MILDER.get(worst.getId());
        m.removeSpecificCondition(worst.getIdForPluginModifications());
        if (milder != null && !m.hasCondition(milder)) {
            m.addCondition(milder);
            changes.add(worst.getName() + " -> " + m.getCondition(milder).getName());
        } else {
            changes.add("-" + worst.getName());
        }
        return true;
    }

    /** A bad condition's milder step: it's eased to that rather than taken off. */
    private static final java.util.Map<String, String> MILDER = new java.util.HashMap<String, String>();

    static {
        MILDER.put(Conditions.VERY_COLD, Conditions.COLD);
        MILDER.put(Conditions.VERY_HOT, Conditions.HOT);
        MILDER.put(Conditions.EXTREME_TECTONIC_ACTIVITY, Conditions.TECTONIC_ACTIVITY);
        MILDER.put(Conditions.DARK, Conditions.POOR_LIGHT);
        MILDER.put(Conditions.NO_ATMOSPHERE, Conditions.THIN_ATMOSPHERE);
    }

    /** Where the core worlds are: the middle of the markets' systems. */
    private static Vector2f coreCenter() {
        float x = 0, y = 0;
        int n = 0;
        for (MarketAPI m : Global.getSector().getEconomy().getMarketsCopy()) {
            LocationAPI l = m.getContainingLocation();
            if (!(l instanceof StarSystemAPI)) continue;
            x += ((StarSystemAPI) l).getLocation().x;
            y += ((StarSystemAPI) l).getLocation().y;
            n++;
        }
        return n == 0 ? new Vector2f() : new Vector2f(x / n, y / n);
    }

    private static float resources(MarketAPI m) {
        float s = 0;
        for (MarketConditionAPI c : m.getConditions()) {
            String id = c.getId();
            if (id.startsWith("farmland")) s += 25;
            else if (id.startsWith("rare_ore")) s += 20;
            else if (id.startsWith("ore")) s += 15;
            else if (id.startsWith("organics") || id.startsWith("volatiles")) s += 10;
            else if (Conditions.HABITABLE.equals(id)) s += 20;
            else if (id.startsWith("ruins")) s += 5;
        }
        return s;
    }

    // ================================================================ friend

    /** Our homeworld: founded the way the game founds a player's colony. */
    private static void found(PlanetAPI planet, float min) {
        upgrade(planet, min); // before the industries, which go by what it has
        MarketAPI m = planet.getMarket();
        // Nexerelin's own-faction homeworld: size 5 (NexMarketBuilder, a player HQ).
        m.setSize(5);
        m.addCondition("population_5");
        m.setFactionId(Factions.PLAYER);
        m.setPlanetConditionMarketOnly(false);
        if (m.hasCondition(Conditions.DECIVILIZED)) {
            m.removeCondition(Conditions.DECIVILIZED);
            m.addCondition(Conditions.DECIVILIZED_SUBPOP);
        }
        m.addIndustry(Industries.POPULATION);
        m.addIndustry(Industries.SPACEPORT);
        // Nexerelin's player HQ: station list index 1 (orbital station, battlestation, star fortress), and a patrol HQ.
        m.addIndustry(Industries.BATTLESTATION);
        m.addIndustry(Industries.PATROLHQ);
        // Nexerelin's homeworld also gets a waystation, and size 5 brings ground defenses (addMilitaryStructures).
        m.addIndustry(Industries.WAYSTATION);
        m.addIndustry(Industries.GROUNDDEFENSES);
        for (String id : industries(m)) m.addIndustry(id); // the planet's best two, as Nexerelin allows a homeworld
        if (!m.hasSubmarket(Submarkets.LOCAL_RESOURCES)) m.addSubmarket(Submarkets.LOCAL_RESOURCES);
        if (!m.hasSubmarket(Submarkets.SUBMARKET_STORAGE)) m.addSubmarket(Submarkets.SUBMARKET_STORAGE);
        if (!m.hasSubmarket(Submarkets.SUBMARKET_OPEN)) m.addSubmarket(Submarkets.SUBMARKET_OPEN);
        if (m.getSubmarket(Submarkets.SUBMARKET_STORAGE).getPlugin() instanceof StoragePlugin) {
            ((StoragePlugin) m.getSubmarket(Submarkets.SUBMARKET_STORAGE).getPlugin()).setPlayerPaidToUnlock(true);
        }
        m.setSurveyLevel(MarketAPI.SurveyLevel.FULL);
        for (MarketConditionAPI c : m.getConditions()) c.setSurveyed(true);
        m.setAdmin(Global.getSector().getPlayerPerson());
        m.setPlayerOwned(true);
        Global.getSector().getEconomy().addMarket(m, true);
        planet.setFaction(Factions.PLAYER);
        if (planet.getStarSystem() != null) planet.getStarSystem().setEnteredByPlayer(true);
        // As if the player had established it: ColonySync tags it as ours and sends it to the host; other mods hear too.
        ListenerUtil.reportPlayerColonizedPlanet(planet);
        StartLocation.homeworldFounded(planet); // a new character starts there
        log.info("[MultiSector] founded our homeworld " + m.getName() + " in " + planet.getContainingLocation().getName());
        Session.get().notice("Your faction's homeworld is " + m.getName() + " in " + planet.getContainingLocation().getName()
                + ". It's on your intel map under Colonies.");
    }

    /**
     * Up to two productive industries for what the planet has, richest first:
     * farming (aquaculture on water), mining, and the industry its deposit
     * feeds (refining for ore, fuel production for volatiles, light industry
     * for organics). High ore and no farmland: mining and refining.
     */
    private static java.util.List<String> industries(MarketAPI m) {
        int farm = 0, ore = 0, rare = 0, organics = 0, volatiles = 0;
        boolean water = false;
        for (MarketConditionAPI c : m.getConditions()) {
            String id = c.getId();
            if (id.startsWith("farmland")) farm = level(id);
            else if (id.startsWith("rare_ore")) rare = level(id);
            else if (id.startsWith("ore")) ore = level(id);
            else if (id.startsWith("organics")) organics = level(id);
            else if (id.startsWith("volatiles")) volatiles = level(id);
            else if (Conditions.WATER_SURFACE.equals(id)) water = true;
        }
        java.util.Map<String, Integer> want = new java.util.HashMap<String, Integer>();
        if (farm > 0) want.put(water ? Industries.AQUACULTURE : Industries.FARMING, farm * 10);
        int deposit = Math.max(Math.max(ore, rare), Math.max(organics, volatiles));
        if (deposit > 0) want.put(Industries.MINING, deposit * 10 + 5);
        if (Math.max(ore, rare) > 0) want.put(Industries.REFINING, Math.max(ore, rare) * 9);
        if (volatiles > 0) want.put(Industries.FUELPROD, volatiles * 8);
        if (organics > 0) want.put(Industries.LIGHTINDUSTRY, organics * 7);
        // As Nexerelin fills a market: farms and mines first (its primary pass), then the rest, two in all.
        java.util.Set<String> primary = new java.util.HashSet<String>(java.util.Arrays.asList(
                Industries.FARMING, Industries.AQUACULTURE, Industries.MINING));
        java.util.List<String> out = new java.util.ArrayList<String>(want.keySet());
        java.util.Collections.sort(out, (x, y) -> {
            boolean px = primary.contains(x), py = primary.contains(y);
            if (px != py) return px ? -1 : 1;
            return want.get(y) - want.get(x);
        });
        return out.size() > 2 ? out.subList(0, 2) : out;
    }

    /** How rich a resource condition is: 1 (sparse, poor, trace) to 4 (ultrarich, bountiful, plentiful). */
    private static int level(String id) {
        if (id.endsWith("ultrarich") || id.endsWith("bountiful") || id.endsWith("plentiful")) return 4;
        if (id.endsWith("rich")) return 3;
        if (id.endsWith("moderate") || id.endsWith("adequate") || id.endsWith("abundant") || id.endsWith("diverse")) return 2;
        return 1;
    }

    private static String me(Session s) {
        return s.playerName(s.getMyId());
    }
}
