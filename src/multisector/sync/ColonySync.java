package multisector.sync;

import com.fs.starfarer.api.EveryFrameScript;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.CharacterDataAPI;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.PlanetAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.SpecialItemData;
import com.fs.starfarer.api.campaign.econ.Industry;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.campaign.econ.MarketConditionAPI;
import com.fs.starfarer.api.campaign.econ.SubmarketAPI;
import com.fs.starfarer.api.campaign.listeners.PlayerColonizationListener;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.characters.AdminData;
import com.fs.starfarer.api.characters.MarketConditionSpecAPI;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.combat.MutableStat;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.impl.campaign.econ.RecentUnrest;
import com.fs.starfarer.api.impl.campaign.econ.impl.BaseIndustry;
import com.fs.starfarer.api.impl.campaign.econ.impl.ConstructionQueue;
import com.fs.starfarer.api.impl.campaign.ids.Conditions;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.impl.campaign.ids.Industries;
import com.fs.starfarer.api.impl.campaign.ids.Ranks;
import com.fs.starfarer.api.impl.campaign.ids.Submarkets;
import com.fs.starfarer.api.impl.campaign.intel.deciv.DecivTracker;
import com.fs.starfarer.api.impl.campaign.population.CoreImmigrationPluginImpl;
import com.fs.starfarer.api.impl.campaign.submarkets.StoragePlugin;
import multisector.character.ShipJson;
import multisector.net.Session;
import multisector.nex.Nex;
import multisector.ui.MultiSectorConfig;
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
 * Colonies belong to the player who founded them, and each player's
 * colonies show on everyone else's game as that player's own faction.
 *
 * <p><b>Your game runs your colonies.</b> They're normal player colonies,
 * yours to manage, your income. Your game sends everything about them when it
 * changes (and once a minute anyway): name, size, stability, free port,
 * what's built and how far along construction is, disruption, unrest, hazard
 * pay, growth, the build queue, the planet's conditions, your administrator,
 * and your storage. It also sends your faction's look (the name and flag you
 * gave it), your standing with every NPC faction, and the administrators
 * you've hired but not placed.
 *
 * <p><b>The host keeps it all in its save.</b> A friend's world is the host's
 * save, downloaded fresh each session, so the host's copy of your colony is
 * what you get back next time: everything above comes back exactly as you
 * left it, along with your faction's name and flag and your hired admins.
 *
 * <p><b>Everyone else's game:</b> your colonies belong to "your" faction
 * there: one of ten factions kept for players ({@code multisector_captain_0}
 * to {@code _9}, one per mark colour), named and flagged as you named and
 * flagged yours, with your administrator. It's always friendly with every
 * player, and stands with NPC factions as you do; Nexerelin's diplomacy
 * leaves it alone. Visitors can dock and trade, not manage it, and its income
 * isn't theirs. It doesn't run itself there: size, stability, construction,
 * disruption and unrest are held at what your game says.
 *
 * <p><b>The host's game is where NPC factions' moves count.</b> On the host's
 * game, your colony can be raided, bombarded and invaded like any other. A
 * raid or bombardment there reaches your colony (the same unrest, the same
 * industries disrupted, the same size lost); an invasion there takes it on
 * every game, yours too; if it's ruined there, it's ruined for you. On every
 * other game (yours included) Nexerelin can't invade player colonies while
 * you're connected, so there's only one invasion to fear, the host's.
 * Raids your own game's NPC factions make on your colony still count too, and
 * reach the host like everything else your colony does. While you're away,
 * what happens to your colony on the host's game stays on it, so it's there
 * when you come back.
 *
 * <p>Colonies already in the world when a friend first looks belong to the
 * host (they came with the host's save); a colony founded during a session
 * is its founder's. Abandoning one removes it everywhere.
 */
public final class ColonySync implements EveryFrameScript, PlayerColonizationListener {

    private static final Logger log = Global.getLogger(ColonySync.class);
    /** Who founded it: in the market's memory. */
    public static final String OWNER = "$multisector_owner";
    /** The factions kept for players: this plus 0 to 9. */
    public static final String SLOT_PREFIX = "multisector_captain_";
    public static final int SLOTS = 10;
    /** Which player has which faction (host's word), and how each looks: in the sector's persistent data. */
    private static final String SLOTS_KEY = "multisector_captainSlots";
    private static final String LOOKS_KEY = "multisector_captainLooks";
    /** The owner's storage, on other games: kept here, out of reach, for when the colony is theirs again. */
    private static final String STORAGE = "$multisector_ownerStorage";
    /** The owner's stability, held on other games. */
    private static final String STABILITY = "$multisector_ownerStability";
    private static final String STABILITY_MOD = "multisector_owner";
    /** Everything else the owner last said about it (admin, growth, construction...): for holding it, and for them. */
    private static final String STATE = "$multisector_ownerState";
    /** We gave it an open market (a player colony has none), to take off again when it's ours. */
    private static final String ADDED_OPEN = "$multisector_addedOpenMarket";
    /** Marks the administrator we put on other players' colonies (theirs, as they have it), and which one it is. */
    private static final String STAND_IN = "$multisector_standInAdmin";
    private static final String ADMIN_KEY = "$multisector_adminKey";
    /** Nexerelin won't invade a market with this; we set it only where an invasion wouldn't count. */
    private static final String UNINVADABLE = "$nex_uninvadable";
    private static final String PROTECTED = "$multisector_protected";
    /** The game's population conditions: population_1 to population_10. */
    private static final String POPULATION = "population_";

    private static final long SCAN_NANOS = 2_000_000_000L;
    private static final long SEND_NANOS = 5_000_000_000L;
    private static final long RESEND_NANOS = 60_000_000_000L;
    private static final long LOOK_NANOS = 15_000_000_000L;
    private static final long CAPTAINS_NANOS = 10_000_000_000L;
    /** More disruption than the owner said, by this many days, is a hit here (less is just time passing). */
    private static final float HIT_DAYS = 1f;

    private long nextScan, nextSend, nextLook, nextCaptains;
    /** The first look this session: colonies with no owner yet came with the host's world. */
    private static boolean tookStock;
    /** Friend: our faction's look and our admins put back from the host's save (once per load). */
    private static boolean restoredLook;
    /** We may have marked markets uninvadable: unmark them when we're offline. */
    private static boolean protecting = true;
    /** What we last sent of each of our colonies, its storage, and when; our look, and the host's list. */
    private static final Map<String, String> sent = new HashMap<String, String>();
    private static final Map<String, String> sentStorage = new HashMap<String, String>();
    private static final Map<String, Long> sentAt = new HashMap<String, Long>();
    private static String lookSent;
    private static long lookSentAt;
    private static String captainsSent;
    /** Changes to a colony someone's docked at, or of a player whose faction we don't know yet: tried again later. */
    private static final List<JSONObject> deferred = new ArrayList<JSONObject>();
    /** Host: other players' colonies here, to notice one being ruined. */
    private static final Map<String, JSONObject> copies = new HashMap<String, JSONObject>();
    /** Host: hits on other players' colonies here, sent, until their game says it has them. */
    private static final Map<String, List<Hit>> pending = new HashMap<String, List<Hit>>();
    private static long lastSeq;
    /** Owner: the hits from the host we've taken, per colony (said back in our reports). */
    private static final Map<String, List<Long>> applied = new HashMap<String, List<Long>>();
    /** Construction on other players' colonies, held where their game has it (checked every frame). */
    private static final List<Object[]> builds = new ArrayList<Object[]>();

    /** Something an NPC faction did to another player's colony on the host's game. */
    /** Host: each friend's colony's disruption days and unrest here as we last left them ("market:industry"). */
    private static final Map<String, Float> seenHere = new HashMap<String, Float>();

    private static final class Hit {
        long seq;
        int size;
        int unrest;
        final Map<String, Float> disrupt = new HashMap<String, Float>();

        boolean isEmpty() {
            return size == 0 && unrest == 0 && disrupt.isEmpty();
        }
    }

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
            tookStock = false; // offline: every colony is as the save has it
            builds.clear();
            if (protecting) unprotectAll();
            return;
        }
        long now = System.nanoTime();
        try {
            holdBuilds();
            if (now - nextScan >= 0) {
                nextScan = now + SCAN_NANOS;
                if (!deferred.isEmpty()) {
                    List<JSONObject> again = new ArrayList<JSONObject>(deferred);
                    deferred.clear();
                    for (JSONObject j : again) apply(j);
                }
                scan(s);
            }
            if (now - nextSend >= 0) {
                nextSend = now + SEND_NANOS;
                sendOurs(s, now);
            }
            if (now - nextLook >= 0) {
                nextLook = now + 2_000_000_000L;
                sendLook(s, now);
            }
            Homeworld.frame(s, now);
            if (isHost(s) && now - nextCaptains >= 0) {
                nextCaptains = now + CAPTAINS_NANOS;
                sendCaptains(s, false);
            }
        } catch (RuntimeException e) {
            log.warn("[MultiSector] colony sync failed this time", e);
        }
    }

    private static boolean isHost(Session s) {
        return s.getState() == Session.State.HOSTING;
    }

    private static String me(Session s) {
        return s.playerName(s.getMyId());
    }

    private static boolean online(Session s, String name) {
        for (Session.Player p : s.getPlayers()) if (name.equals(p.name)) return true;
        return false;
    }

    /** Host, protecting offline players: this owner isn't here, so NPC factions leave their colonies and faction alone. */
    private static boolean away(Session s, String owner) {
        return isHost(s) && MultiSectorConfig.isProtectOfflineColonies() && !owner.equals(me(s)) && !online(s, owner);
    }

    private static String ownerOf(MarketAPI m) {
        String o = m.getMemoryWithoutUpdate().getString(OWNER);
        return o == null || o.isEmpty() ? null : o;
    }

    static boolean isPlayersFaction(String factionId) {
        return factionId != null && factionId.startsWith(SLOT_PREFIX);
    }

    /** A colony a player runs (or ran, before it came to us): not an NPC faction's, not just a planet's conditions. */
    private static boolean isColony(MarketAPI m) {
        if (m == null || m.isPlanetConditionMarketOnly() || !m.isInEconomy()) return false;
        return m.isPlayerOwned() || Factions.PLAYER.equals(m.getFactionId()) || ownerOf(m) != null;
    }

    private static JSONObject state(MarketAPI m) {
        String text = m.getMemoryWithoutUpdate().getString(STATE);
        if (text == null) return null;
        try {
            return new JSONObject(text);
        } catch (Exception e) {
            return null;
        }
    }

    private static PersonAPI person(JSONObject o, String faction) {
        PersonAPI p = Global.getFactory().createPerson();
        ShipJson.applyPerson(p, p.getStats(), o, null);
        p.setFaction(faction);
        p.setPostId(Ranks.POST_ADMINISTRATOR);
        return p;
    }

    // ================================================================ which faction is whose (the host's word)

    private static JSONObject slots() {
        return json(SLOTS_KEY);
    }

    private static JSONObject looks() {
        return json(LOOKS_KEY);
    }

    private static JSONObject json(String key) {
        try {
            Object o = Global.getSector().getPersistentData().get(key);
            return o instanceof String ? new JSONObject((String) o) : new JSONObject();
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static void keep(String key, JSONObject o) {
        Global.getSector().getPersistentData().put(key, o.toString());
    }

    /** That player's faction here, or null if the host hasn't said yet. */
    /** Another player's faction on this game (their colonies'), or null if the host hasn't given them one. */
    public static FactionAPI factionOfPlayer(String owner) {
        String id = owner == null ? null : factionOf(owner);
        return id == null ? null : Global.getSector().getFaction(id);
    }

    private static String factionOf(String owner) {
        int slot = slots().optInt(owner, -1);
        return slot < 0 || slot >= SLOTS ? null : SLOT_PREFIX + slot;
    }

    /**
     * A faction id as every game reads it (comm relays, nav buoys, sensor arrays): ours ("player") or a player's
     * ({@code multisector_captain_N}) as "@name", anything else as is. Sent raw before 0.2.3, a friend's relay was
     * "player" on the host's game, the host's own; the friend's colony there (their colour's faction) didn't own it,
     * so that faction's patrols took it over, and the take-over came back to the friend as someone else's.
     */
    static String sharedFaction(String id) {
        if (id == null) return null;
        if (Factions.PLAYER.equals(id)) {
            String me = me(Session.get());
            return me == null || me.isEmpty() ? id : "@" + me;
        }
        if (!isPlayersFaction(id)) return id;
        String owner = null;
        JSONObject slots = slots();
        Iterator<?> it = slots.keys();
        while (it.hasNext()) {
            String n = (String) it.next();
            if (!id.equals(SLOT_PREFIX + slots.optInt(n, -1))) continue;
            if (owner != null) return id; // two players on one faction (more than ten): can't say whose
            owner = n;
        }
        return owner == null ? id : "@" + owner;
    }

    /** Back from {@link #sharedFaction}: that player's faction here ("player" for us), or null if not known yet. */
    static String localFaction(String shared) {
        if (shared == null || !shared.startsWith("@")) return shared;
        Session s = Session.get();
        String owner = shared.substring(1);
        if (owner.equals(me(s))) return Factions.PLAYER;
        return isHost(s) ? assign(s, owner) : factionOf(owner);
    }

    /** Our own colour's faction on our own game is us: an objective in it (taken over before 0.2.3) is ours again. */
    static boolean ownedBack(SectorEntityToken objective) {
        String mine = factionOf(me(Session.get()));
        if (mine == null || objective.getFaction() == null || !mine.equals(objective.getFaction().getId())) return false;
        objective.setFaction(Factions.PLAYER);
        log.info("[MultiSector] " + objective.getName() + " was our colour's faction's (taken over by mistake): ours again");
        return true;
    }

    /**
     * Host: a player's faction on the other games, the one in their mark's colour. A player who changes their mark's
     * colour (while here) moves to that colour's faction, if nobody else has it: their colonies, relays, station and
     * patrols follow on every game ({@link #moved}).
     */
    private static String assign(Session s, String owner) {
        JSONObject slots = slots();
        int slot = slots.optInt(owner, -1);
        Set<Integer> used = new HashSet<Integer>();
        Iterator<?> it = slots.keys();
        while (it.hasNext()) {
            String n = (String) it.next();
            if (!n.equals(owner)) used.add(slots.optInt(n, -1));
        }
        int want = -1;
        for (Session.Player p : s.getPlayers()) if (owner.equals(p.name)) want = Marks.colorIndex(p.id) % SLOTS;
        if (slot >= 0) {
            // Only a colour they chose: one from their player id changes with the order players join in.
            int chose = -1;
            for (Session.Player p : s.getPlayers()) if (owner.equals(p.name)) chose = Marks.chosenColor(p.id);
            want = chose < 0 ? -1 : chose % SLOTS;
            if (want < 0 || want == slot || used.contains(want)) return SLOT_PREFIX + slot;
            try {
                slots.put(owner, want);
            } catch (Exception ignored) {
                // never with these values
            }
            keep(SLOTS_KEY, slots);
            log.info("[MultiSector] " + owner + " took another colour: their colonies are faction " + SLOT_PREFIX + want
                    + " on other games now (were " + SLOT_PREFIX + slot + ")");
            moved(SLOT_PREFIX + slot, SLOT_PREFIX + want);
            captainsSent = null; // tell everyone now
            return SLOT_PREFIX + want;
        }
        if (want < 0 || used.contains(want)) {
            want = -1;
            for (int i = 0; i < SLOTS && want < 0; i++) if (!used.contains(i)) want = i;
        }
        if (want < 0) want = Math.abs(owner.hashCode()) % SLOTS; // more than ten players: share
        try {
            slots.put(owner, want);
        } catch (Exception ignored) {
            // never with these values
        }
        keep(SLOTS_KEY, slots);
        log.info("[MultiSector] " + owner + "'s faction on other games is " + SLOT_PREFIX + want);
        captainsSent = null; // tell everyone now
        return SLOT_PREFIX + want;
    }

    /**
     * Host: every player has their faction on the other games, colonies or not, so it's in everyone else's Factions
     * list (kept while they're away). One without colonies only takes a free one: never shared with a colony owner.
     */
    private static void assignPlayers(Session s) {
        JSONObject slots = slots();
        Set<Integer> used = new HashSet<Integer>();
        for (Iterator<?> it = slots.keys(); it.hasNext(); ) used.add(slots.optInt((String) it.next(), -1));
        for (Session.Player p : s.getPlayers()) {
            if (p.name == null || p.name.isEmpty()) continue;
            if (!slots.has(p.name) && used.size() >= SLOTS) continue;
            String f = assign(s, p.name);
            used.add(Integer.parseInt(f.substring(SLOT_PREFIX.length())));
            slots = slots();
        }
    }

    /**
     * A player's things here move from one colour's faction to another: relays, buoys and arrays they own, their
     * colonies' stations and patrols. Their colonies themselves follow on the next scan ({@link #theirs}).
     */
    private static void moved(String from, String to) {
        int objects = 0, fleets = 0;
        try {
            for (LocationAPI loc : Global.getSector().getAllLocations()) {
                for (SectorEntityToken e : loc.getAllEntities()) {
                    if (e instanceof CampaignFleetAPI || e.getFaction() == null || !from.equals(e.getFaction().getId())) continue;
                    if (e.getMarket() != null && !e.getMarket().isPlanetConditionMarketOnly()) continue; // a colony: the scan
                    e.setFaction(to);
                    objects++;
                }
                for (CampaignFleetAPI f : loc.getFleets()) {
                    if (f.getFaction() == null || !from.equals(f.getFaction().getId())) continue;
                    f.setFaction(to, true);
                    fleets++;
                }
            }
        } catch (RuntimeException ex) {
            log.warn("[MultiSector] couldn't move everything from " + from + " to " + to, ex);
        }
        log.info("[MultiSector] " + from + " -> " + to + ": " + objects + " objects and " + fleets + " fleets moved");
    }

    /** Host: who has which faction, and how each looks, to everyone (when it changes, and now and then). */
    private static void sendCaptains(Session s, boolean force) {
        try {
            JSONObject j = new JSONObject().put("e", "captains").put("slots", slots()).put("looks", looks());
            // The host's own look and standing go in too (its colonies are its own faction on every other game).
            JSONObject mine = myLook(s);
            j.getJSONObject("looks").put(me(s), mine);
            String text = j.toString();
            if (!force && text.equals(captainsSent)) return;
            captainsSent = text;
            s.sendWorldEvent(text);
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't send the players' factions", e);
        }
    }

    /** Our faction as we've made it (name, flag, standing with every NPC faction), and the admins we've hired but not placed. */
    private static JSONObject myLook(Session s) throws Exception {
        FactionAPI pf = Global.getSector().getPlayerFaction();
        String name = pf.getDisplayNameOverride();
        boolean named = name != null && !name.isEmpty();
        if (!named) name = me(s);
        JSONObject o = new JSONObject().put("name", name).put("named", named);
        if (pf.getFactionLogoOverride() != null) o.put("logo", pf.getFactionLogoOverride());
        if (pf.getFactionCrestOverride() != null) o.put("crest", pf.getFactionCrestOverride());
        JSONObject rel = new JSONObject();
        for (FactionAPI f : Global.getSector().getAllFactions()) {
            if (f == pf || isPlayersFaction(f.getId())) continue;
            rel.put(f.getId(), Math.round(pf.getRelationship(f.getId()) * 100f) / 100f);
        }
        o.put("rel", rel);
        JSONArray admins = new JSONArray();
        for (AdminData ad : Global.getSector().getCharacterData().getAdmins()) {
            PersonAPI p = ad.getPerson();
            if (ad.getMarket() != null || p == null || p.isAICore()) continue; // placed ones go with their colony
            admins.put(ShipJson.person(p, p.getStats()));
        }
        o.put("admins", admins);
        return o;
    }

    /** Friend: our look to the host, which keeps it and passes it on. */
    private static void sendLook(Session s, long now) {
        if (isHost(s)) return;
        try {
            String text = new JSONObject().put("e", "captainlook").put("owner", me(s)).put("look", myLook(s)).toString();
            if (text.equals(lookSent) && now - lookSentAt < LOOK_NANOS * 4) return;
            lookSent = text;
            lookSentAt = now;
            s.sendWorldEvent(text);
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't send our faction's look", e);
        }
    }

    /**
     * Friend, once per load: our world is the host's save, so its player faction wears the host's name and flag and
     * has the host's admins. Ours, as the host kept them, go back on instead.
     */
    private static void restoreLook(String me) {
        JSONObject look = looks().optJSONObject(me);
        FactionAPI pf = Global.getSector().getPlayerFaction();
        boolean named = look != null && look.optBoolean("named");
        String name = named ? look.optString("name", "") : "";
        pf.setDisplayNameOverride(name.isEmpty() ? null : name);
        pf.setDisplayNameWithArticleOverride(name.isEmpty() ? null : name);
        String logo = look == null ? "" : look.optString("logo", "");
        String crest = look == null ? "" : look.optString("crest", "");
        pf.setFactionLogoOverride(logo.isEmpty() ? null : logo);
        pf.setFactionCrestOverride(crest.isEmpty() ? null : crest);
        CharacterDataAPI cd = Global.getSector().getCharacterData();
        for (AdminData ad : new ArrayList<AdminData>(cd.getAdmins())) cd.removeAdmin(ad.getPerson());
        JSONArray admins = look == null ? null : look.optJSONArray("admins");
        int n = 0;
        for (int i = 0; admins != null && i < admins.length(); i++) {
            JSONObject a = admins.optJSONObject(i);
            if (a == null) continue;
            cd.addAdmin(person(a, Factions.PLAYER));
            n++;
        }
        log.info("[MultiSector] our faction is " + (name.isEmpty() ? "unnamed" : name) + " again, with " + n
                + " hired admins waiting");
    }

    /** Each player's faction as they've made theirs: name, flag, friends with every player, their standing with NPCs. */
    private static void dress() {
        JSONObject slots = slots();
        JSONObject looks = looks();
        String me = me(Session.get());
        Iterator<?> it = slots.keys();
        Set<FactionAPI> players = new HashSet<FactionAPI>();
        for (int i = 0; i < SLOTS; i++) {
            FactionAPI f = Global.getSector().getFaction(SLOT_PREFIX + i);
            if (f != null) players.add(f);
        }
        // In the intel screen's Factions list: each other player's faction, not the empty slots (nor ours).
        Set<String> shown = new HashSet<String>();
        for (Iterator<?> si = slots.keys(); si.hasNext(); ) {
            String owner = (String) si.next();
            if (!owner.equals(me)) shown.add(SLOT_PREFIX + slots.optInt(owner, -1));
        }
        for (FactionAPI f : players) {
            boolean show = shown.contains(f.getId());
            if (f.isShowInIntelTab() != show) f.setShowInIntelTab(show);
        }
        while (it.hasNext()) {
            String owner = (String) it.next();
            FactionAPI f = Global.getSector().getFaction(SLOT_PREFIX + slots.optInt(owner, -1));
            if (f == null) continue;
            JSONObject look = looks.optJSONObject(owner);
            String name = look == null ? owner : look.optString("name", owner);
            if (!name.equals(f.getDisplayNameOverride())) {
                f.setDisplayNameOverride(name);
                f.setDisplayNameWithArticleOverride(name);
            }
            // Away (host protecting offline players): at war with nobody, so no NPC faction targets them meanwhile.
            boolean away = away(Session.get(), owner);
            if (look != null) {
                String logo = look.optString("logo", "");
                String crest = look.optString("crest", "");
                if (!logo.isEmpty() && !logo.equals(f.getFactionLogoOverride())) f.setFactionLogoOverride(logo);
                if (!crest.isEmpty() && !crest.equals(f.getFactionCrestOverride())) f.setFactionCrestOverride(crest);
                JSONObject rel = look.optJSONObject("rel");
                Iterator<?> ri = rel == null ? null : rel.keys();
                while (ri != null && ri.hasNext()) {
                    String other = (String) ri.next();
                    if (Global.getSector().getFaction(other) == null || owner.equals(me)) continue;
                    float r = (float) rel.optDouble(other, 0);
                    if (away) r = Math.max(r, 0f);
                    if (Math.abs(f.getRelationship(other) - r) > 0.005f) f.setRelationship(other, r);
                }
            } else if (away) {
                for (FactionAPI g : Global.getSector().getAllFactions()) {
                    if (g != f && f.getRelationship(g.getId()) < 0f) f.setRelationship(g.getId(), 0f);
                }
            }
            // Players are always friends: with us, and with each other's factions.
            f.setRelationship(Factions.PLAYER, 1f);
            for (FactionAPI g : players) if (g != f) f.setRelationship(g.getId(), 1f);
        }
    }

    // ================================================================ every colony as its owner says

    private static void scan(Session s) {
        String me = me(s);
        String host = s.playerName(Session.hostId());
        boolean hosting = isHost(s);
        if (!hosting && !restoredLook) {
            restoredLook = true;
            try {
                restoreLook(me);
            } catch (RuntimeException e) {
                log.warn("[MultiSector] couldn't put back our faction's look", e);
            }
        }
        builds.clear();
        Set<String> seen = new HashSet<String>();
        for (MarketAPI m : Global.getSector().getEconomy().getMarketsCopy()) {
            if (!isColony(m)) continue;
            String owner = ownerOf(m);
            if (owner == null) {
                // Colonies in the world when we first look came with the host's save; a new one is tagged by whoever
                // founded it as it happens (below), so an untagged one later is ours.
                owner = tookStock ? me : host;
                m.getMemoryWithoutUpdate().set(OWNER, owner);
                log.info("[MultiSector] colony " + m.getName() + " is " + owner + "'s");
            }
            if (hosting) assign(s, owner); // every owner (the host too) has a faction for the other games
            // Only the host's Nexerelin may invade a player's colony: everywhere else it wouldn't count. On the host's
            // game too while its owner is away, if the host protects offline players' colonies.
            protect(m, !hosting || away(s, owner));
            String fid = m.getFactionId();
            boolean taken = !Factions.PLAYER.equals(fid) && !isPlayersFaction(fid) && !m.isPlayerOwned();
            if (taken && hosting) {
                // An NPC faction took it on the host's game (an invasion): that counts, everywhere.
                taken(s, m, owner, fid);
                continue;
            }
            if (owner.equals(me)) {
                ours(m);
            } else {
                String faction = factionOf(owner);
                if (faction == null) continue;
                theirs(m, owner, faction);
                hold(s, m, owner, hosting);
                if (hosting) {
                    seen.add(m.getId());
                    remember(m, owner);
                }
            }
        }
        tookStock = true;
        if (hosting) {
            ruined(s, seen);
            assignPlayers(s);
        }
        dress();
        dropOurColourFleets(me);
    }

    private static long nextColourSweep;

    /**
     * Our own colour's faction on our own game: what the copy brought of us as the host's game sees us. Its routes
     * (our colonies' patrols, convoys, scavengers, mercenaries hired by our colonies there) keep making pink fleets
     * named after our colonies; our colonies are ours here and make their own. Routes and fleets both go.
     */
    private static void dropOurColourFleets(String me) {
        long now = System.nanoTime();
        if (now - nextColourSweep < 0) return;
        nextColourSweep = now + 20_000_000_000L;
        String mine = factionOf(me);
        if (mine == null) return;
        int routes = 0, fleets = 0;
        try {
            com.fs.starfarer.api.impl.campaign.fleets.RouteManager rm =
                    com.fs.starfarer.api.impl.campaign.fleets.RouteManager.getInstance();
            if (rm != null) {
                for (com.fs.starfarer.api.impl.campaign.fleets.RouteManager.RouteData r
                        : new ArrayList<com.fs.starfarer.api.impl.campaign.fleets.RouteManager.RouteData>(rm.getRoutes())) {
                    if (!mine.equals(r.getFactionId())) continue;
                    CampaignFleetAPI f = r.getActiveFleet();
                    rm.removeRoute(r);
                    routes++;
                    if (f != null && f.isAlive() && mine.equals(f.getFaction().getId())) {
                        f.despawn();
                        fleets++;
                    }
                }
            }
            List<com.fs.starfarer.api.campaign.LocationAPI> locs = new ArrayList<com.fs.starfarer.api.campaign.LocationAPI>();
            locs.add(Global.getSector().getHyperspace());
            locs.addAll(Global.getSector().getStarSystems());
            for (com.fs.starfarer.api.campaign.LocationAPI loc : locs) {
                for (CampaignFleetAPI f : new ArrayList<CampaignFleetAPI>(loc.getFleets())) {
                    if (f.isPlayerFleet() || f.getFaction() == null || !mine.equals(f.getFaction().getId())) continue;
                    f.despawn();
                    fleets++;
                }
            }
        } catch (RuntimeException e) {
            log.warn("[MultiSector] couldn't clear our colour's fleets", e);
        }
        if (routes + fleets > 0) {
            log.info("[MultiSector] our colour's faction (" + mine + ") isn't anyone here: " + routes + " routes and "
                    + fleets + " fleets of it gone (our colonies make their own)");
        }
    }

    private static void protect(MarketAPI m, boolean on) {
        MemoryAPI mem = m.getMemoryWithoutUpdate();
        if (on) {
            protecting = true;
            if (!mem.getBoolean(UNINVADABLE)) {
                mem.set(UNINVADABLE, true);
                mem.set(PROTECTED, true);
            }
        } else if (mem.getBoolean(PROTECTED)) {
            mem.unset(UNINVADABLE);
            mem.unset(PROTECTED);
        }
    }

    private static void unprotectAll() {
        protecting = false;
        try {
            for (MarketAPI m : Global.getSector().getEconomy().getMarketsCopy()) protect(m, false);
        } catch (RuntimeException e) {
            log.warn("[MultiSector] couldn't unmark colonies", e);
        }
    }

    private static void remember(MarketAPI m, String owner) {
        if (copies.containsKey(m.getId())) return;
        SectorEntityToken p = m.getPrimaryEntity();
        if (p == null || p.getContainingLocation() == null) return;
        try {
            copies.put(m.getId(), new JSONObject().put("loc", FleetSync.locationId(p.getContainingLocation()))
                    .put("planet", p.getId()).put("owner", owner).put("name", m.getName()));
        } catch (Exception ignored) {
            // never with these values
        }
    }

    /** Host: another player's colony gone from the world here without them abandoning it (ruined): ruined for them too. */
    private static void ruined(Session s, Set<String> seen) {
        for (Iterator<Map.Entry<String, JSONObject>> it = copies.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, JSONObject> e = it.next();
            if (seen.contains(e.getKey())) continue;
            JSONObject c = e.getValue();
            LocationAPI loc = FleetSync.findLocation(c.optString("loc"));
            SectorEntityToken planet = loc == null ? null : loc.getEntityById(c.optString("planet"));
            MarketAPI m = planet == null ? null : planet.getMarket();
            if (m != null && m.isInEconomy() && !m.isPlanetConditionMarketOnly()) {
                if (isColony(m)) continue; // still theirs, just not looked at this time
                it.remove(); // someone else's now: that was said already
                continue;
            }
            it.remove();
            pending.remove(e.getKey());
            try {
                s.sendWorldEvent(new JSONObject().put("e", "colonydeciv").put("loc", c.optString("loc"))
                        .put("planet", c.optString("planet")).put("owner", c.optString("owner")).toString());
                log.info("[MultiSector] " + c.optString("owner") + "'s colony " + c.optString("name") + " was ruined here");
            } catch (Exception ex) {
                log.warn("[MultiSector] couldn't tell the others a colony was ruined", ex);
            }
        }
    }

    /** Host: an NPC faction took a player's colony here. It's theirs now on every game. */
    private static void taken(Session s, MarketAPI m, String owner, String byFaction) {
        try {
            SectorEntityToken p = m.getPrimaryEntity();
            s.sendWorldEvent(new JSONObject().put("e", "colonytaken").put("loc", FleetSync.locationId(p.getContainingLocation()))
                    .put("planet", p.getId()).put("owner", owner).put("faction", byFaction).toString());
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't tell the others " + m.getName() + " was taken", e);
        }
        lose(m, owner, byFaction);
    }

    private static void forgetColony(MarketAPI m) {
        MemoryAPI mem = m.getMemoryWithoutUpdate();
        mem.unset(OWNER);
        m.getTariff().unmodifyMult(NO_TARIFF); // not a player's colony any more: its own tariffs again
        mem.unset(STORAGE);
        mem.unset(STABILITY);
        mem.unset(STATE);
        if (mem.getBoolean(PROTECTED)) {
            mem.unset(UNINVADABLE);
            mem.unset(PROTECTED);
        }
        m.getStability().unmodifyFlat(STABILITY_MOD);
        copies.remove(m.getId());
        pending.remove(m.getId());
    }

    /** It's an NPC faction's colony now: no player's any more. */
    private static void lose(MarketAPI m, String owner, String byFaction) {
        FactionAPI by = Global.getSector().getFaction(byFaction);
        if (by == null) return;
        forgetColony(m);
        if (!byFaction.equals(m.getFactionId())) m.setFactionId(byFaction);
        for (SectorEntityToken e : m.getConnectedEntities()) e.setFaction(byFaction);
        m.setPlayerOwned(false);
        if (!m.hasSubmarket(Submarkets.SUBMARKET_OPEN)) m.addSubmarket(Submarkets.SUBMARKET_OPEN);
        m.getMemoryWithoutUpdate().unset(ADDED_OPEN);
        log.info("[MultiSector] " + owner + "'s colony " + m.getName() + " was taken by " + by.getDisplayName());
        Session s = Session.get();
        s.notice((owner.equals(me(s)) ? "Your" : owner + "'s") + " colony " + m.getName() + " was taken by "
                + by.getDisplayNameWithArticle() + ".");
    }

    /** Ours: a normal player colony (back from being another player's copy, if it was: as we left it). */
    private static void ours(MarketAPI m) {
        MemoryAPI mem = m.getMemoryWithoutUpdate();
        if (mem.contains(STABILITY)) {
            mem.unset(STABILITY);
            m.getStability().unmodifyFlat(STABILITY_MOD);
        }
        if (Factions.PLAYER.equals(m.getFactionId()) && m.isPlayerOwned()) return;
        m.setFactionId(Factions.PLAYER);
        for (SectorEntityToken e : m.getConnectedEntities()) e.setFaction(Factions.PLAYER);
        m.setPlayerOwned(true);
        if (mem.getBoolean(ADDED_OPEN)) {
            m.removeSubmarket(Submarkets.SUBMARKET_OPEN);
            mem.unset(ADDED_OPEN);
        }
        if (!m.hasSubmarket(Submarkets.LOCAL_RESOURCES)) m.addSubmarket(Submarkets.LOCAL_RESOURCES);
        if (!m.hasSubmarket(Submarkets.SUBMARKET_STORAGE)) m.addSubmarket(Submarkets.SUBMARKET_STORAGE);
        SubmarketAPI storage = m.getSubmarket(Submarkets.SUBMARKET_STORAGE);
        if (storage != null && storage.getPlugin() instanceof StoragePlugin) {
            ((StoragePlugin) storage.getPlugin()).setPlayerPaidToUnlock(true);
        }
        String kept = mem.getString(STORAGE);
        if (kept != null && storage != null) {
            try {
                JSONObject o = new JSONObject(kept);
                fillStorage(storage.getCargo(), o);
                JSONObject stock = o.optJSONObject("stockpile");
                SubmarketAPI local = m.getSubmarket(Submarkets.LOCAL_RESOURCES);
                if (stock != null && local != null) {
                    fillStorage(local.getCargo(), stock);
                    log.info("[MultiSector] put back " + m.getName() + "'s stockpile: "
                            + stock.optJSONArray("cargo").length() + " kinds");
                }
            } catch (Exception e) {
                log.warn("[MultiSector] couldn't put back the storage of " + m.getName(), e);
            }
            mem.unset(STORAGE);
        }
        try {
            restore(m);
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't put back everything about " + m.getName(), e);
        }
        PersonAPI admin = m.getAdmin();
        if (admin == null || admin.getMemoryWithoutUpdate().getBoolean(STAND_IN)) {
            m.setAdmin(Global.getSector().getPlayerPerson());
        }
        log.info("[MultiSector] colony " + m.getName() + " is ours to run");
        Session.get().notice("Your colony " + m.getName() + " is yours to run.");
    }

    /** Ours again, from the host's copy: the rest of it as we last sent it (size, buildings and conditions are already on it). */
    private static void restore(MarketAPI m) throws Exception {
        JSONObject st = state(m);
        m.getMemoryWithoutUpdate().unset(STATE);
        if (st == null) return;
        JSONObject a = st.optJSONObject("admin");
        if (!st.optBoolean("adminSelf") && a != null) {
            PersonAPI p = person(a, Factions.PLAYER);
            m.setAdmin(p);
            if (!p.isAICore()) {
                CharacterDataAPI cd = Global.getSector().getCharacterData();
                cd.addAdmin(p);
                for (AdminData ad : cd.getAdmins()) if (ad.getPerson() == p) ad.setMarket(m);
            }
        }
        putPeople(m, st.optJSONArray("people"), true);
        JSONObject flags = st.optJSONObject("flags");
        if (flags != null) {
            int n = putFlags(m.getMemoryWithoutUpdate(), flags.optJSONObject("m"));
            if (m.getPrimaryEntity() != null) n += putFlags(m.getPrimaryEntity().getMemoryWithoutUpdate(), flags.optJSONObject("e"));
            if (n > 0) log.info("[MultiSector] " + m.getName() + ": " + n + " flags as we left them (reports read, events done)");
        }
        if (st.has("incentives")) m.setImmigrationIncentivesOn(st.optBoolean("incentives"));
        if (st.has("incentiveCredits")) m.setIncentiveCredits((float) st.optDouble("incentiveCredits", 0));
        if (st.has("stockpiles")) m.setUseStockpilesForShortages(st.optBoolean("stockpiles"));
        JSONObject pop = st.optJSONObject("pop");
        Iterator<?> pi = pop == null ? null : pop.keys();
        while (pi != null && pi.hasNext()) {
            String id = (String) pi.next();
            m.getPopulation().set(id, (float) pop.optDouble(id, 0));
        }
        if (st.has("growth")) m.getPopulation().setWeight((float) st.optDouble("growth"));
        JSONArray q = st.optJSONArray("queue");
        if (q != null) {
            List<ConstructionQueue.ConstructionQueueItem> items = new ArrayList<ConstructionQueue.ConstructionQueueItem>();
            for (int i = 0; i < q.length(); i++) {
                JSONObject o = q.getJSONObject(i);
                if (Global.getSettings().getIndustrySpec(o.optString("id")) == null) continue;
                items.add(new ConstructionQueue.ConstructionQueueItem(o.optString("id"), o.optInt("cost")));
            }
            m.getConstructionQueue().setItems(items);
        }
        JSONArray inds = st.optJSONArray("industries");
        for (int i = 0; inds != null && i < inds.length(); i++) {
            JSONObject o = inds.getJSONObject(i);
            Industry ind = m.getIndustry(o.optString("id"));
            if (ind instanceof BaseIndustry && ind.isBuilding() && o.has("progress")) {
                ((BaseIndustry) ind).setBuildProgress((float) o.optDouble("progress"));
            }
        }
        log.info("[MultiSector] put back " + m.getName() + " as we left it");
    }

    /** Another player's: their faction's, theirs to run; ours to visit and trade at. */
    private static void theirs(MarketAPI m, String owner, String faction) {
        MemoryAPI mem = m.getMemoryWithoutUpdate();
        holdStability(m);
        if (!faction.equals(m.getFactionId()) || m.isPlayerOwned()) {
            // Their storage: out of reach, kept for when they're running it here again.
            SubmarketAPI storage = m.getSubmarket(Submarkets.SUBMARKET_STORAGE);
            if (storage != null) {
                try {
                    if (!mem.contains(STORAGE)) mem.set(STORAGE, withStockpile(storageOf(storage.getCargo()), m).toString());
                } catch (Exception e) {
                    log.warn("[MultiSector] couldn't keep the storage of " + m.getName(), e);
                }
                m.removeSubmarket(Submarkets.SUBMARKET_STORAGE);
            }
            if (m.hasSubmarket(Submarkets.LOCAL_RESOURCES)) m.removeSubmarket(Submarkets.LOCAL_RESOURCES);
            if (!m.hasSubmarket(Submarkets.SUBMARKET_OPEN)) {
                m.addSubmarket(Submarkets.SUBMARKET_OPEN);
                mem.set(ADDED_OPEN, true);
            }
            m.setPlayerOwned(false);
            m.setFactionId(faction);
            for (SectorEntityToken e : m.getConnectedEntities()) e.setFaction(faction);
            log.info("[MultiSector] colony " + m.getName() + " is " + owner + "'s (" + faction + "): visit and trade only");
        }
        HostLeftovers.dropIncome(m); // its income is its owner's, never ours
        theirAdmin(m, owner, faction);
    }

    /** Their administrator as they have it (or one in their name, if they govern it themselves). */
    private static void theirAdmin(MarketAPI m, String owner, String faction) {
        JSONObject st = state(m);
        JSONObject a = st == null ? null : st.optJSONObject("admin");
        String key = faction + ":" + owner + ":" + (a == null ? "" : String.valueOf(a.toString().hashCode()));
        PersonAPI admin = m.getAdmin();
        if (admin != null && admin.getMemoryWithoutUpdate().getBoolean(STAND_IN)
                && key.equals(admin.getMemoryWithoutUpdate().getString(ADMIN_KEY))) return;
        if (a != null) {
            admin = person(a, faction);
        } else {
            admin = Global.getFactory().createPerson();
            admin.setFaction(faction);
            admin.getName().setFirst(owner);
            admin.getName().setLast("");
            admin.setRankId(Ranks.SPACE_CAPTAIN);
            admin.setPostId(Ranks.POST_ADMINISTRATOR);
        }
        admin.getMemoryWithoutUpdate().set(STAND_IN, true);
        admin.getMemoryWithoutUpdate().set(ADMIN_KEY, key);
        m.setAdmin(admin);
    }

    /** Their stability as their game has it, whatever ours would make of it. */
    private static void holdStability(MarketAPI m) {
        MemoryAPI mem = m.getMemoryWithoutUpdate();
        if (!mem.contains(STABILITY)) return;
        float want = mem.getFloat(STABILITY);
        MutableStat st = m.getStability();
        st.unmodifyFlat(STABILITY_MOD);
        float diff = want - st.getModifiedValue();
        if (Math.abs(diff) > 0.01f) st.modifyFlat(STABILITY_MOD, diff, "As its owner's colony is");
    }

    /**
     * Another player's colony, held where their game has it: size, disruption, unrest, construction. On the host's
     * game, more than they have is an NPC faction's doing here, and that counts: it goes to their game (or, while
     * they're away, stays on the colony here, which is what they get back).
     */
    private static void hold(Session s, MarketAPI m, String owner, boolean hosting) {
        JSONObject st = state(m);
        if (st == null) return;
        boolean live = hosting && online(s, owner);
        boolean away = hosting && !live;
        List<Hit> pend = live ? pending.get(m.getId()) : null;
        if (hosting && !live) pending.remove(m.getId());
        int pendSize = 0, pendUnrest = 0;
        Map<String, Float> pendDisrupt = new HashMap<String, Float>();
        for (int i = 0; pend != null && i < pend.size(); i++) {
            Hit h = pend.get(i);
            pendSize += h.size;
            pendUnrest += h.unrest;
            for (Map.Entry<String, Float> e : h.disrupt.entrySet()) {
                Float had = pendDisrupt.get(e.getKey());
                pendDisrupt.put(e.getKey(), (had == null ? 0f : had) + e.getValue());
            }
        }
        Hit hit = new Hit();
        boolean rebased = false;
        try {
            int want = st.optInt("size", m.getSize()) + pendSize;
            if (want > 0 && m.getSize() != want) {
                if (m.getSize() < want && live) {
                    hit.size = m.getSize() - want;
                } else if (m.getSize() < want && away) {
                    st.put("size", m.getSize());
                    rebased = true;
                } else {
                    setSize(m, want);
                }
            }
            JSONArray inds = st.optJSONArray("industries");
            for (int i = 0; inds != null && i < inds.length(); i++) {
                JSONObject o = inds.getJSONObject(i);
                String id = o.optString("id");
                Industry ind = m.getIndustry(id);
                if (ind == null) continue;
                Float pd = pendDisrupt.get(id);
                float wantD = (float) o.optDouble("disrupted", 0) + (pd == null ? 0f : pd);
                float cur = ind.getDisruptedDays();
                // A hit is disruption going UP here since we last held it. Not "more than their numbers": days
                // count down on each game at its own pace (ours stands still in a battle or a menu), so that made
                // hits out of nothing, each one adding days on their game, over and over.
                Float prev = seenHere.get(m.getId() + ":" + id);
                if (live && prev != null && cur > prev + HIT_DAYS) {
                    hit.disrupt.put(id, cur - prev);
                } else if (live) {
                    if (Math.abs(cur - wantD) > HIT_DAYS && ind.canBeDisrupted()) ind.setDisrupted(wantD, false);
                } else if (cur > wantD + HIT_DAYS && away) {
                    o.put("disrupted", Math.round(cur));
                    rebased = true;
                } else if (Math.abs(cur - wantD) > HIT_DAYS && ind.canBeDisrupted()) {
                    ind.setDisrupted(wantD, false);
                }
                if (ind instanceof BaseIndustry && ind.isBuilding() && o.has("progress")) {
                    BaseIndustry b = (BaseIndustry) ind;
                    float held = Math.max(0f, Math.min((float) o.optDouble("progress"), b.getBuildTime() - 0.05f));
                    if (Math.abs(b.getBuildProgress() - held) > 0.01f) b.setBuildProgress(held);
                    builds.add(new Object[]{b, held});
                }
            }
            int wantU = st.optInt("unrest", 0) + pendUnrest;
            int curU = RecentUnrest.getPenalty(m);
            Float prevU = seenHere.get(m.getId() + ":unrest");
            if (live && prevU != null && curU > prevU) {
                hit.unrest = curU - Math.round(prevU); // it went up here since we last held it: that's a hit
            } else if (live) {
                if (curU != wantU) {
                    RecentUnrest ru = RecentUnrest.get(m, wantU > 0);
                    if (ru != null) ru.setPenalty(wantU);
                }
            } else if (curU > wantU && away) {
                st.put("unrest", curU);
                rebased = true;
            } else if (curU != wantU) {
                RecentUnrest ru = RecentUnrest.get(m, wantU > 0);
                if (ru != null) ru.setPenalty(wantU);
            }
            if (rebased) m.getMemoryWithoutUpdate().set(STATE, st.toString());
            if (hosting) {
                // Where we left it, to see what changes here before the next time.
                for (int i = 0; inds != null && i < inds.length(); i++) {
                    Industry ind = m.getIndustry(inds.getJSONObject(i).optString("id"));
                    if (ind != null) seenHere.put(m.getId() + ":" + ind.getId(), ind.getDisruptedDays());
                }
                seenHere.put(m.getId() + ":unrest", (float) RecentUnrest.getPenalty(m));
            }
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't hold " + m.getName() + " as its owner has it", e);
        }
        if (!hit.isEmpty()) sendHit(s, m, owner, hit);
    }

    /** Their construction doesn't go on by itself here: checked every frame, so it never finishes on its own. */
    private static void holdBuilds() {
        for (Object[] o : builds) {
            BaseIndustry b = (BaseIndustry) o[0];
            float held = (Float) o[1];
            if (b.isBuilding() && b.getBuildProgress() > held + 0.001f) b.setBuildProgress(held);
        }
    }

    private static void setSize(MarketAPI m, int size) {
        for (MarketConditionAPI c : new ArrayList<MarketConditionAPI>(m.getConditions())) {
            if (c.getId().startsWith(POPULATION)) m.removeSpecificCondition(c.getIdForPluginModifications());
        }
        m.setSize(size);
        m.addCondition(POPULATION + size);
    }

    /** Host: an NPC faction hit another player's colony here. It's hit on their game too. */
    private static void sendHit(Session s, MarketAPI m, String owner, Hit hit) {
        SectorEntityToken p = m.getPrimaryEntity();
        if (p == null || p.getContainingLocation() == null) return;
        hit.seq = Math.max(System.currentTimeMillis(), lastSeq + 1);
        lastSeq = hit.seq;
        try {
            JSONObject d = new JSONObject();
            for (Map.Entry<String, Float> e : hit.disrupt.entrySet()) d.put(e.getKey(), Math.round(e.getValue()));
            s.sendWorldEvent(new JSONObject().put("e", "colonyhit").put("loc", FleetSync.locationId(p.getContainingLocation()))
                    .put("planet", p.getId()).put("owner", owner).put("seq", hit.seq).put("size", hit.size)
                    .put("unrest", hit.unrest).put("disrupt", d).toString());
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't tell " + owner + " their colony was hit", e);
            return;
        }
        List<Hit> pend = pending.get(m.getId());
        if (pend == null) pending.put(m.getId(), pend = new ArrayList<Hit>());
        pend.add(hit);
        log.info("[MultiSector] " + owner + "'s colony " + m.getName() + " was hit here: size " + hit.size + ", unrest +"
                + hit.unrest + ", disrupted " + hit.disrupt.keySet());
    }

    // ================================================================ telling the others

    /** Our colonies, to everyone: when they change, and once a minute for anyone who's missing them. */
    private static void sendOurs(Session s, long now) {
        String me = me(s);
        for (MarketAPI m : Global.getSector().getEconomy().getMarketsCopy()) {
            if (!isColony(m) || !me.equals(ownerOf(m)) || !m.isPlayerOwned()) continue;
            try {
                JSONObject j = describe(m, me);
                if (j == null) continue;
                String text = j.toString();
                SubmarketAPI storage = m.getSubmarket(Submarkets.SUBMARKET_STORAGE);
                String store = storage == null ? null : storageOf(storage.getCargo()).toString();
                String key = m.getId();
                Long at = sentAt.get(key);
                boolean changed = !text.equals(sent.get(key));
                boolean storeChanged = store != null && !store.equals(sentStorage.get(key));
                boolean due = at == null || now - at >= RESEND_NANOS;
                if (!changed && !storeChanged && !due) continue;
                // The storage only when it changed, or with the once-a-minute resend: it can be big.
                if (store != null && (storeChanged || due)) {
                    // The stockpile (local resources) goes along: it grows a little every day, so it never
                    // makes a send itself.
                    j.put("storage", withStockpile(new JSONObject(store), m));
                }
                sent.put(key, text);
                if (store != null) sentStorage.put(key, store);
                sentAt.put(key, now);
                s.sendWorldEvent(j.toString());
                if (changed) log.info("[MultiSector] sent our colony " + m.getName() + " (size " + m.getSize() + ", "
                        + m.getIndustries().size() + " industries)");
            } catch (Exception e) {
                log.warn("[MultiSector] couldn't send our colony " + m.getName(), e);
            }
        }
    }

    /** All of our colony that isn't storage. Things that tick (days, growth) are rounded, so it's only sent as they move. */
    private static JSONObject describe(MarketAPI m, String owner) throws Exception {
        SectorEntityToken p = m.getPrimaryEntity();
        if (p == null || p.getContainingLocation() == null || p.getId() == null) return null;
        JSONObject j = new JSONObject();
        j.put("e", "colony").put("loc", FleetSync.locationId(p.getContainingLocation())).put("planet", p.getId());
        j.put("owner", owner).put("name", m.getName()).put("size", m.getSize()).put("freePort", m.isFreePort());
        j.put("stability", Math.round(m.getStabilityValue()));
        j.put("unrest", RecentUnrest.getPenalty(m));
        if (m.getMemoryWithoutUpdate().getBoolean(NexSync.CAPTURED)) j.put("captured", true);
        JSONArray inds = new JSONArray();
        for (Industry ind : m.getIndustries()) {
            JSONObject o = new JSONObject().put("id", ind.getId());
            if (ind.isBuilding() && !ind.isUpgrading()) o.put("building", true);
            if (ind.isUpgrading()) o.put("upgrading", true);
            if (ind.isBuilding() && ind instanceof BaseIndustry) {
                o.put("progress", Math.floor(((BaseIndustry) ind).getBuildProgress()));
            }
            if (ind.getDisruptedDays() > 0.5f) o.put("disrupted", Math.round(ind.getDisruptedDays()));
            if (ind.getAICoreId() != null) o.put("core", ind.getAICoreId());
            if (ind.isImproved()) o.put("improved", true);
            SpecialItemData item = ind.getSpecialItem();
            if (item != null) o.put("item", item.getId()).put("itemData", item.getData() == null ? "" : item.getData());
            inds.put(o);
        }
        j.put("industries", inds);
        JSONArray queue = new JSONArray();
        for (ConstructionQueue.ConstructionQueueItem q : m.getConstructionQueue().getItems()) {
            queue.put(new JSONObject().put("id", q.id).put("cost", q.cost));
        }
        j.put("queue", queue);
        JSONArray conds = new JSONArray();
        for (MarketConditionAPI c : m.getConditions()) {
            if (c.getId().startsWith(POPULATION)) continue;
            MarketConditionSpecAPI spec = Global.getSettings().getMarketConditionSpec(c.getId());
            if (spec != null && spec.isPlanetary()) conds.put(c.getId());
        }
        j.put("conds", conds);
        j.put("incentives", m.isImmigrationIncentivesOn()).put("incentiveCredits", Math.round(m.getIncentiveCredits()));
        j.put("stockpiles", m.isUseStockpilesForShortages());
        JSONObject pop = new JSONObject();
        for (Map.Entry<String, Float> e : m.getPopulation().getComp().entrySet()) {
            pop.put(e.getKey(), Math.round(e.getValue() * 10f) / 10f);
        }
        j.put("pop", pop).put("growth", Math.round(m.getPopulation().getWeightValue()));
        PersonAPI admin = m.getAdmin();
        PersonAPI me = Global.getSector().getPlayerPerson();
        if (admin == null || admin == me) {
            // We govern it ourselves: others see us as its administrator.
            JSONObject self = new JSONObject().put("first", me.getName().getFirst()).put("last", me.getName().getLast())
                    .put("gender", me.getGender() == null ? "MALE" : me.getGender().name()).put("portrait", me.getPortraitSprite());
            j.put("adminSelf", true).put("admin", self);
        } else {
            j.put("admin", ShipJson.person(admin, admin.getStats()));
        }
        List<Long> took = applied.get(m.getId());
        if (took != null) j.put("hits", new JSONArray(took));
        j.put("people", people(m));
        j.put("flags", new JSONObject().put("m", flags(m.getMemoryWithoutUpdate()))
                .put("e", flags(p.getMemoryWithoutUpdate())));
        return j;
    }

    // ---------------------------------------------------------------- comm directory and once-only flags

    /** The colony's comm directory as the owner has it (not the owner, not AI cores), in its order. */
    private static JSONArray people(MarketAPI m) throws Exception {
        JSONArray out = new JSONArray();
        PersonAPI me = Global.getSector().getPlayerPerson();
        for (com.fs.starfarer.api.campaign.CommDirectoryEntryAPI e : m.getCommDirectory().getEntriesCopy()) {
            if (!(e.getEntryData() instanceof PersonAPI)) continue;
            PersonAPI p = (PersonAPI) e.getEntryData();
            if (p == me || p.isAICore() || p.getId() == null || forHire(p)) continue;
            out.put(new JSONObject().put("id", p.getId())
                    .put("first", p.getName() == null || p.getName().getFirst() == null ? "" : p.getName().getFirst())
                    .put("last", p.getName() == null || p.getName().getLast() == null ? "" : p.getName().getLast())
                    .put("gender", p.getGender() == null ? "MALE" : p.getGender().name())
                    .put("portrait", p.getPortraitSprite() == null ? "" : p.getPortraitSprite())
                    .put("post", p.getPostId() == null ? "" : p.getPostId())
                    .put("rank", p.getRankId() == null ? "" : p.getRankId())
                    .put("faction", p.getFaction() == null ? "" : sharedFaction(p.getFaction().getId()))
                    .put("hidden", e.isHidden()));
        }
        return out;
    }

    /**
     * The owner's comm directory, the same people on every game and after every join: a fresh copy brought the host's
     * (and the game made new ones when it became ours again). People missing from it go, unless a quest knows them.
     */
    private static void putPeople(MarketAPI m, JSONArray list, boolean ownGame) {
        if (list == null) return;
        try {
            com.fs.starfarer.api.campaign.CommDirectoryAPI dir = m.getCommDirectory();
            Map<String, PersonAPI> have = new HashMap<String, PersonAPI>();
            for (com.fs.starfarer.api.campaign.CommDirectoryEntryAPI e : dir.getEntriesCopy()) {
                if (e.getEntryData() instanceof PersonAPI) {
                    PersonAPI p = (PersonAPI) e.getEntryData();
                    if (p.getId() != null) have.put(p.getId(), p);
                }
            }
            PersonAPI me = Global.getSector().getPlayerPerson();
            Set<String> want = new HashSet<String>();
            int added = 0, gone = 0;
            for (int i = 0; i < list.length(); i++) {
                JSONObject o = list.getJSONObject(i);
                String id = o.optString("id", "");
                // Officers and admins for hire: each game's own, come and gone by themselves (a copy never left).
                if (id.isEmpty() || FOR_HIRE.contains(o.optString("post", ""))) continue;
                want.add(id);
                PersonAPI p = have.get(id);
                boolean isNew = p == null;
                if (p == null) p = Global.getSector().getImportantPeople().getPerson(id);
                if (p == null) {
                    p = Global.getFactory().createPerson();
                    p.setId(id);
                }
                p.setName(new com.fs.starfarer.api.characters.FullName(o.optString("first", ""), o.optString("last", ""),
                        "FEMALE".equals(o.optString("gender")) ? com.fs.starfarer.api.characters.FullName.Gender.FEMALE
                                : com.fs.starfarer.api.characters.FullName.Gender.MALE));
                p.setGender(p.getName().getGender());
                if (!o.optString("portrait", "").isEmpty()) p.setPortraitSprite(o.optString("portrait"));
                if (!o.optString("post", "").isEmpty()) p.setPostId(o.optString("post"));
                if (!o.optString("rank", "").isEmpty()) p.setRankId(o.optString("rank"));
                String fac = localFaction(o.optString("faction", ""));
                if (fac != null && !fac.isEmpty() && Global.getSector().getFaction(fac) != null) p.setFaction(fac);
                if (isNew) {
                    m.addPerson(p);
                    dir.addPerson(p);
                    added++;
                }
                com.fs.starfarer.api.campaign.CommDirectoryEntryAPI e = dir.getEntryForPerson(p);
                if (e != null && e.isHidden() != o.optBoolean("hidden")) e.setHidden(o.optBoolean("hidden"));
            }
            for (Map.Entry<String, PersonAPI> e : have.entrySet()) {
                PersonAPI p = e.getValue();
                if (want.contains(e.getKey()) || p == me || p.isAICore() || p == m.getAdmin()) continue;
                if (forHire(p) && hiring(p) != null) continue; // this game's own, for hire here now
                // A quest's person stays on a game that isn't the owner's: that quest is that game's.
                if (!ownGame && Global.getSector().getImportantPeople().getPerson(e.getKey()) != null) continue;
                dir.removePerson(p);
                m.removePerson(p);
                gone++;
            }
            if (added + gone > 0) {
                log.info("[MultiSector] " + m.getName() + "'s comm directory as its owner has it: " + added
                        + " added, " + gone + " gone, " + want.size() + " in all");
            }
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't put back " + m.getName() + "'s comm directory", e);
        }
    }

    private static final Set<String> FOR_HIRE = new HashSet<String>(java.util.Arrays.asList(
            Ranks.POST_OFFICER_FOR_HIRE, Ranks.POST_FREELANCE_ADMIN, Ranks.POST_MERCENARY));

    private static boolean forHire(PersonAPI p) {
        return (p.getPostId() != null && FOR_HIRE.contains(p.getPostId())) || hiring(p) != null;
    }

    /** The game's own offer of this person for hire, or null. */
    private static Object hiring(PersonAPI p) {
        try {
            for (com.fs.starfarer.api.EveryFrameScript s : Global.getSector().getScripts()) {
                if (!(s instanceof com.fs.starfarer.api.impl.campaign.events.OfficerManagerEvent)) continue;
                com.fs.starfarer.api.impl.campaign.events.OfficerManagerEvent ev =
                        (com.fs.starfarer.api.impl.campaign.events.OfficerManagerEvent) s;
                Object o = ev.getOfficer(p.getId());
                return o != null ? o : ev.getAdmin(p.getId());
            }
        } catch (RuntimeException ignored) {
            // can't tell: treated as not for hire
        }
        return null;
    }

    private static boolean ourKey(String k) {
        return k == null || k.startsWith("$multisector") || k.startsWith("$nex_");
    }

    /** Lasting yes/no and text flags (a report already read, an event already done): not ours, not timed ones. */
    private static JSONObject flags(MemoryAPI mem) throws Exception {
        JSONObject o = new JSONObject();
        for (String k : mem.getKeys()) {
            if (ourKey(k) || mem.getExpire(k) > 0f) continue;
            Object v = mem.get(k);
            if (v instanceof Boolean || v instanceof String) o.put(k, v);
        }
        return o;
    }

    /** The owner's flags back on their own game: what they'd done (a report read) stays done after a join. */
    private static int putFlags(MemoryAPI mem, JSONObject want) {
        if (want == null) return 0;
        int n = 0;
        for (String k : new ArrayList<String>(mem.getKeys())) {
            if (ourKey(k) || mem.getExpire(k) > 0f || want.has(k)) continue;
            Object v = mem.get(k);
            if (v instanceof Boolean || v instanceof String) {
                mem.unset(k);
                n++;
            }
        }
        for (Iterator<?> it = want.keys(); it.hasNext(); ) {
            String k = (String) it.next();
            Object v = want.opt(k);
            if (!(v instanceof Boolean || v instanceof String) || v.equals(mem.get(k))) continue;
            mem.set(k, v);
            n++;
        }
        return n;
    }

    private static JSONObject storageOf(CargoAPI c) throws Exception {
        JSONObject o = new JSONObject();
        o.put("cargo", MarketSync.stacks(c));
        JSONArray ships = new JSONArray();
        if (c.getMothballedShips() != null) {
            for (FleetMemberAPI m : c.getMothballedShips().getMembersListCopy()) ships.put(ShipJson.ship(m));
        }
        o.put("ships", ships);
        return o;
    }

    /**
     * The colony's stockpile (local resources: what it produced and kept, with stockpiling on) added to its storage's
     * record as "stockpile". Before 0.2.7_1 only storage went, so the owner's stockpile came back empty.
     */
    private static JSONObject withStockpile(JSONObject storage, MarketAPI m) throws Exception {
        SubmarketAPI local = m.getSubmarket(Submarkets.LOCAL_RESOURCES);
        if (local != null && local.getCargo() != null) {
            storage.put("stockpile", new JSONObject().put("cargo", MarketSync.stacks(local.getCargo())));
        }
        return storage;
    }

    private static void fillStorage(CargoAPI c, JSONObject o) throws Exception {
        c.clear();
        if (c.getMothballedShips() != null) c.getMothballedShips().clear();
        JSONArray stacks = o.optJSONArray("cargo");
        for (int i = 0; stacks != null && i < stacks.length(); i++) MarketSync.add(c, stacks.getJSONObject(i));
        JSONArray ships = o.optJSONArray("ships");
        List<String> skipped = new ArrayList<String>();
        for (int i = 0; ships != null && i < ships.length(); i++) {
            FleetMemberAPI m = ShipJson.buildShip(ships.getJSONObject(i), skipped);
            if (m != null && c.getMothballedShips() != null) c.getMothballedShips().addFleetMember(m);
        }
        if (!skipped.isEmpty()) log.info("[MultiSector] storage: missing here: " + skipped);
    }

    // ================================================================ from the other games

    /** Colony and players' faction messages ride the world-object channel. */
    static boolean handles(JSONObject j) {
        String e = j.optString("e");
        return "colony".equals(e) || "colonygone".equals(e) || "colonytaken".equals(e) || "colonyhit".equals(e)
                || "colonydeciv".equals(e) || "captains".equals(e) || "captainlook".equals(e) || Homeworld.handles(j);
    }

    static void apply(JSONObject j) {
        if (Homeworld.handles(j)) {
            Homeworld.apply(j); // an own-faction start's homeworld
            return;
        }
        try {
            String e = j.optString("e");
            Session s = Session.get();
            if ("captains".equals(e)) {
                if (isHost(s)) return; // ours to say
                if (j.has("slots")) {
                    JSONObject was = slots(), now = j.getJSONObject("slots");
                    keep(SLOTS_KEY, now);
                    // A player who took another colour: what's theirs here moves to that colour's faction.
                    for (Iterator<?> it = now.keys(); it.hasNext(); ) {
                        String n = (String) it.next();
                        int a = was.optInt(n, -1), b = now.optInt(n, -1);
                        if (a >= 0 && b >= 0 && a != b) moved(SLOT_PREFIX + a, SLOT_PREFIX + b);
                    }
                }
                if (j.has("looks")) keep(LOOKS_KEY, j.getJSONObject("looks"));
                return;
            }
            if ("captainlook".equals(e)) {
                if (!isHost(s)) return; // the host keeps it and passes it on in its list
                String owner = j.optString("owner", "");
                JSONObject look = j.optJSONObject("look");
                if (owner.isEmpty() || look == null) return;
                JSONObject looks = looks();
                looks.put(owner, look);
                keep(LOOKS_KEY, looks);
                assign(s, owner);
                return;
            }
            LocationAPI loc = FleetSync.findLocation(j.optString("loc"));
            SectorEntityToken planet = loc == null ? null : loc.getEntityById(j.optString("planet"));
            MarketAPI m = planet == null ? null : planet.getMarket();
            if (m == null) return; // a place this copy of the world doesn't have
            String owner = j.optString("owner", "");
            SectorEntityToken talking = NpcSync.dialogTarget();
            if (talking != null && talking.getMarket() == m) {
                deferred.add(j); // never change a colony under someone docked there
                return;
            }
            if ("colonytaken".equals(e)) {
                if (owner.equals(ownerOf(m))) lose(m, owner, j.optString("faction"));
                return;
            }
            if ("colonydeciv".equals(e)) {
                if (!owner.equals(ownerOf(m)) || m.isPlanetConditionMarketOnly()) return;
                boolean mine = owner.equals(me(s));
                forgetColony(m);
                DecivTracker.decivilize(m, false, mine);
                log.info("[MultiSector] " + owner + "'s colony " + m.getName() + " was ruined on the host's game");
                s.notice((mine ? "Your" : owner + "'s") + " colony " + m.getName() + " was ruined on the host's game.");
                return;
            }
            if ("colonyhit".equals(e)) {
                if (owner.equals(me(s)) && owner.equals(ownerOf(m)) && m.isPlayerOwned()) hit(m, j);
                return; // everyone else gets it in the owner's next report
            }
            if (owner.equals(me(s))) return; // ours: our game runs it
            if ("colonygone".equals(e)) {
                if (!m.isPlanetConditionMarketOnly() && !m.isPlayerOwned() && owner.equals(ownerOf(m))) {
                    forgetColony(m);
                    DecivTracker.removeColony(m, false);
                    log.info("[MultiSector] " + owner + " abandoned " + m.getName());
                }
                return;
            }
            String faction = isHost(s) ? assign(s, owner) : factionOf(owner);
            if (faction == null) {
                deferred.add(j); // the host hasn't told us their faction yet
                return;
            }
            boolean fresh = m.isPlanetConditionMarketOnly() || !m.isInEconomy();
            if (fresh) {
                found(m, planet, j, faction);
            } else if (!isColony(m)) {
                FactionAPI to = Global.getSector().getFaction(faction);
                if (!j.optBoolean("captured") || to == null) {
                    log.info("[MultiSector] " + owner + "'s colony at " + planet.getName() + " is an NPC faction's market"
                            + " here; leaving it");
                    return;
                }
                // They took it themselves (their own invasion): it's their colony now, on every game.
                String was = m.getFaction().getDisplayNameWithArticle();
                Nex.transfer(m, to, true);
                log.info("[MultiSector] " + owner + " took " + m.getName() + " from " + was + "; their colony now");
                s.notice(owner + " took " + m.getName() + " from " + was + ": it's their colony now.");
            }
            m.getMemoryWithoutUpdate().set(OWNER, owner);
            if (isHost(s)) acked(m, j.optJSONArray("hits"));
            update(m, j);
            theirs(m, owner, faction);
            hold(s, m, owner, isHost(s));
        } catch (Exception ex) {
            log.warn("[MultiSector] couldn't apply another player's colony", ex);
        }
    }

    /** Host: the hits their game says it has taken are in their numbers now. */
    private static void acked(MarketAPI m, JSONArray hits) {
        List<Hit> pend = pending.get(m.getId());
        if (pend == null || hits == null) return;
        Set<Long> took = new HashSet<Long>();
        for (int i = 0; i < hits.length(); i++) took.add(hits.optLong(i));
        for (Iterator<Hit> it = pend.iterator(); it.hasNext(); ) if (took.contains(it.next().seq)) it.remove();
        if (pend.isEmpty()) pending.remove(m.getId());
    }

    /** Owner: an NPC faction hit our colony on the host's game. The same here. */
    private static void hit(MarketAPI m, JSONObject j) throws Exception {
        long seq = j.optLong("seq");
        List<Long> took = applied.get(m.getId());
        if (took == null) applied.put(m.getId(), took = new ArrayList<Long>());
        if (took.contains(seq)) return;
        took.add(seq);
        while (took.size() > 20) took.remove(0);
        List<String> what = new ArrayList<String>();
        int unrest = j.optInt("unrest");
        if (unrest > 0) {
            RecentUnrest.get(m, true).add(unrest, "Hostile action");
            what.add("stability -" + unrest);
        }
        int size = j.optInt("size");
        for (int i = 0; i < -size; i++) CoreImmigrationPluginImpl.reduceMarketSize(m);
        if (size < 0) what.add("size " + size);
        JSONObject d = j.optJSONObject("disrupt");
        Iterator<?> it = d == null ? null : d.keys();
        int n = 0;
        while (it != null && it.hasNext()) {
            String id = (String) it.next();
            Industry ind = m.getIndustry(id);
            if (ind == null || !ind.canBeDisrupted()) continue;
            ind.setDisrupted(ind.getDisruptedDays() + (float) d.optDouble(id, 0), false);
            n++;
        }
        if (n > 0) what.add(n + (n == 1 ? " industry" : " industries") + " disrupted");
        sent.remove(m.getId()); // tell the host we have it, now
        log.info("[MultiSector] our colony " + m.getName() + " was hit on the host's game: " + what);
        Session.get().notice("Your colony " + m.getName() + " was attacked on the host's game: " + join(what) + ".");
    }

    private static String join(List<String> parts) {
        StringBuilder b = new StringBuilder();
        for (String p : parts) b.append(b.length() == 0 ? "" : ", ").append(p);
        return b.length() == 0 ? "no lasting harm" : b.toString();
    }

    /** Another player founded a colony: the same on our copy, as the game makes a new one. */
    private static void found(MarketAPI m, SectorEntityToken planet, JSONObject j, String faction) {
        int size = Math.max(1, j.optInt("size", 3));
        m.setSize(size);
        m.addCondition(POPULATION + size);
        m.setFactionId(faction);
        m.setPlanetConditionMarketOnly(false);
        if (m.hasCondition(Conditions.DECIVILIZED)) {
            m.removeCondition(Conditions.DECIVILIZED);
            m.addCondition(Conditions.DECIVILIZED_SUBPOP);
        }
        if (!m.hasIndustry(Industries.POPULATION)) m.addIndustry(Industries.POPULATION);
        m.addSubmarket(Submarkets.SUBMARKET_OPEN);
        m.getMemoryWithoutUpdate().set(ADDED_OPEN, true);
        m.setSurveyLevel(MarketAPI.SurveyLevel.FULL);
        for (MarketConditionAPI c : m.getConditions()) c.setSurveyed(true);
        Global.getSector().getEconomy().addMarket(m, true);
        planet.setFaction(faction);
        m.setPlayerOwned(false);
        log.info("[MultiSector] " + j.optString("owner") + " founded " + j.optString("name") + " at " + planet.getName());
        Session.get().notice(j.optString("owner") + " founded a colony: " + j.optString("name") + ".");
    }

    private static final String NO_TARIFF = "multisector_player_colony";

    /** As its owner has it: name, size, stability, what's built and how far along, conditions, free port, storage. */
    private static void update(MarketAPI m, JSONObject j) throws Exception {
        String name = j.optString("name", "");
        if (!name.isEmpty() && !name.equals(m.getName())) m.setName(name);
        int size = j.optInt("size", m.getSize());
        if (size != m.getSize() && size > 0) setSize(m, size);
        if (j.has("stability")) m.getMemoryWithoutUpdate().set(STABILITY, (float) j.optDouble("stability"));
        if (j.has("freePort") && m.isFreePort() != j.optBoolean("freePort")) m.setFreePort(j.optBoolean("freePort"));
        // Another player's colony: no tariffs for us, both ways. A colony founded on another game came in with none, but
        // the host's own colonies kept their player tariff in a friend's copy, so friends paid at the host's only.
        m.getTariff().modifyMult(NO_TARIFF, 0f);
        JSONArray conds = j.optJSONArray("conds");
        if (conds != null) {
            // The planet's own conditions (a terraforming mod changes them); not the ones events and buildings bring.
            Set<String> want = new HashSet<String>();
            for (int i = 0; i < conds.length(); i++) want.add(conds.optString(i));
            for (MarketConditionAPI c : new ArrayList<MarketConditionAPI>(m.getConditions())) {
                if (c.getId().startsWith(POPULATION) || want.contains(c.getId())) continue;
                MarketConditionSpecAPI spec = Global.getSettings().getMarketConditionSpec(c.getId());
                if (spec != null && spec.isPlanetary()) m.removeSpecificCondition(c.getIdForPluginModifications());
            }
            for (String id : want) {
                if (!m.hasCondition(id) && Global.getSettings().getMarketConditionSpec(id) != null) m.addCondition(id);
            }
        }
        JSONArray inds = j.optJSONArray("industries");
        if (inds != null) {
            Set<String> want = new HashSet<String>();
            for (int i = 0; i < inds.length(); i++) want.add(inds.getJSONObject(i).optString("id"));
            for (Industry ind : new ArrayList<Industry>(m.getIndustries())) {
                if (!want.contains(ind.getId())) m.removeIndustry(ind.getId(), null, false);
            }
            for (int i = 0; i < inds.length(); i++) {
                JSONObject o = inds.getJSONObject(i);
                String id = o.optString("id");
                if (Global.getSettings().getIndustrySpec(id) == null) continue; // from a mod this game doesn't have
                if (!m.hasIndustry(id)) {
                    m.addIndustry(id);
                    Industry added = m.getIndustry(id);
                    if (added != null && o.optBoolean("building") && !added.isBuilding()) added.startBuilding();
                }
                Industry ind = m.getIndustry(id);
                if (ind == null) continue;
                if (!o.optBoolean("building") && ind.isBuilding() && !ind.isUpgrading()) ind.finishBuildingOrUpgrading();
                boolean upgrading = o.optBoolean("upgrading");
                if (upgrading && !ind.isUpgrading() && ind.getSpec() != null && ind.getSpec().getUpgrade() != null) {
                    ind.startUpgrading();
                } else if (!upgrading && ind.isUpgrading()) {
                    ind.cancelUpgrade();
                }
                String core = o.optString("core", "");
                String had = ind.getAICoreId() == null ? "" : ind.getAICoreId();
                if (!core.equals(had)) ind.setAICoreId(core.isEmpty() ? null : core);
                if (ind.isImproved() != o.optBoolean("improved")) ind.setImproved(o.optBoolean("improved"));
                String item = o.optString("item", "");
                SpecialItemData now = ind.getSpecialItem();
                if (item.isEmpty()) {
                    if (now != null) ind.setSpecialItem(null);
                } else if (now == null || !item.equals(now.getId())) {
                    String data = o.optString("itemData", "");
                    ind.setSpecialItem(new SpecialItemData(item, data.isEmpty() ? null : data));
                }
            }
        }
        putPeople(m, j.optJSONArray("people"), false);
        JSONObject storage = j.optJSONObject("storage");
        if (storage != null) {
            String wasText = m.getMemoryWithoutUpdate().getString(STORAGE);
            JSONObject was = wasText == null ? new JSONObject() : new JSONObject(wasText);
            JSONObject stock = storage.optJSONObject("stockpile");
            // Logged so a test can tell whether a friend's colony storage reached the host (it's kept in the save).
            // Only when the storage itself changed: the stockpile grows every day.
            if (!String.valueOf(storage.opt("cargo")).equals(String.valueOf(was.opt("cargo")))
                    || !String.valueOf(storage.opt("ships")).equals(String.valueOf(was.opt("ships")))
                    || (stock != null) != was.has("stockpile")) {
                JSONArray cargo = storage.optJSONArray("cargo"), ships = storage.optJSONArray("ships");
                JSONArray stockCargo = stock == null ? null : stock.optJSONArray("cargo");
                log.info("[MultiSector] kept the owner's storage at " + m.getName() + ": "
                        + (cargo == null ? 0 : cargo.length()) + " stacks, " + (ships == null ? 0 : ships.length())
                        + " ships; stockpile " + (stockCargo == null ? "not sent" : stockCargo.length() + " kinds"));
            }
            m.getMemoryWithoutUpdate().set(STORAGE, storage.toString());
        }
        // The rest (admin, growth, hazard pay, queue, construction, disruption, unrest): held here, and theirs to take back.
        JSONObject st = new JSONObject(j.toString());
        st.remove("storage");
        st.remove("e");
        m.getMemoryWithoutUpdate().set(STATE, st.toString());
        Ledger.noteColonies(j.optString("owner", "")); // for the host's join check
    }

    /**
     * Host: what it keeps for a player's colony, as its owner last described it: {state, storage (or null)}. Null
     * if the colony isn't that player's or nothing is kept.
     */
    static JSONObject[] keptFor(MarketAPI m, String owner) {
        if (m == null || owner == null || !owner.equals(ownerOf(m))) return null;
        try {
            String st = m.getMemoryWithoutUpdate().getString(STATE);
            if (st == null || st.isEmpty()) return null;
            String storage = m.getMemoryWithoutUpdate().getString(STORAGE);
            return new JSONObject[]{new JSONObject(st), storage == null || storage.isEmpty() ? null : new JSONObject(storage)};
        } catch (Exception e) {
            return null;
        }
    }

    // ================================================================ founding and abandoning, on the founder's game

    public void reportPlayerColonizedPlanet(PlanetAPI planet) {
        Session s = Session.get();
        MarketAPI m = planet == null ? null : planet.getMarket();
        if (m == null || !s.isActive()) return;
        m.getMemoryWithoutUpdate().set(OWNER, me(s));
        sent.remove(m.getId()); // sent at the next look
        log.info("[MultiSector] we founded " + m.getName());
    }

    public void reportPlayerAbandonedColony(MarketAPI m) {
        Session s = Session.get();
        if (m == null || !s.isActive()) return;
        String owner = ownerOf(m);
        if (owner != null && !owner.equals(me(s))) return;
        try {
            SectorEntityToken p = m.getPrimaryEntity();
            s.sendWorldEvent(new JSONObject().put("e", "colonygone").put("loc", FleetSync.locationId(p.getContainingLocation()))
                    .put("planet", p.getId()).put("owner", me(s)).toString());
            log.info("[MultiSector] we abandoned " + m.getName());
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't tell the others we abandoned " + m.getName(), e);
        }
        forgetColony(m);
        sent.remove(m.getId());
        sentStorage.remove(m.getId());
        sentAt.remove(m.getId());
    }

    /** A save is loading. */
    public static void forget() {
        tookStock = false;
        restoredLook = false;
        protecting = true; // whatever the save has marked, unmarked if we're offline
        sent.clear();
        sentStorage.clear();
        sentAt.clear();
        deferred.clear();
        copies.clear();
        pending.clear();
        seenHere.clear();
        applied.clear();
        builds.clear();
        lookSent = null;
        captainsSent = null;
    }
}
