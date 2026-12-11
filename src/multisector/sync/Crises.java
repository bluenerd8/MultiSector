package multisector.sync;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.impl.campaign.ids.Commodities;
import com.fs.starfarer.api.impl.campaign.ids.Stats;
import com.fs.starfarer.api.impl.campaign.intel.PerseanLeagueMembership;
import com.fs.starfarer.api.impl.campaign.intel.events.DiktatFuelBonusScript;
import com.fs.starfarer.api.impl.campaign.intel.events.HegemonyHostileActivityFactor;
import com.fs.starfarer.api.impl.campaign.intel.events.LuddicChurchHostileActivityFactor;
import com.fs.starfarer.api.impl.campaign.intel.events.LuddicPathHostileActivityFactor;
import com.fs.starfarer.api.impl.campaign.intel.events.PirateHostileActivityFactor;
import com.fs.starfarer.api.impl.campaign.intel.events.SindrianDiktatHostileActivityFactor;
import com.fs.starfarer.api.impl.campaign.intel.events.TriTachyonHostileActivityFactor;
import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin;
import com.fs.starfarer.api.impl.campaign.intel.BaseIntelPlugin;
import com.fs.starfarer.api.impl.campaign.intel.MessageIntel;
import com.fs.starfarer.api.impl.campaign.intel.events.EventFactor;
import com.fs.starfarer.api.impl.campaign.intel.events.HostileActivityEventIntel;
import com.fs.starfarer.api.impl.campaign.intel.group.FGAction;
import com.fs.starfarer.api.impl.campaign.intel.group.GenericRaidFGI;
import multisector.net.Session;
import org.apache.log4j.Logger;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Colony crises: each player's own, run on their own game, and told to everyone.
 *
 * <p>The game keeps one "colony crises" meter per player ({@link HostileActivityEventIntel}, 600 points). It fills
 * each month from that player's own colonies; at 300 a minor event, at 600 a crisis, then a reset. Another
 * player's colonies are their colour's faction here, so they never count towards ours. Crises are mostly fleet
 * operations aimed at the player ({@link GenericRaidFGI#isPlayerTargeted}).
 *
 * <ul>
 * <li><b>Carried over</b> in the character file (same world only): the meter's points. A friend's fresh copy had
 *     the host's meter, and the host's crisis fleets going for the host's colonies; both are taken out
 *     ({@link #dropHosts}), and the friend's own points put back ({@link #startFrom}).</li>
 * <li><b>Told to everyone</b> ({@code {"e":"world","w":"crisis"}}): the meter passing the minor event mark, a
 *     reset, and each crisis operation's stages (assembling, on its way, at the target, over). Shown as a map
 *     message and a chat line in the player's colour; the latest is kept per player for the players window.</li>
 * </ul>
 */
public final class Crises {

    private static final Logger log = Global.getLogger(Crises.class);
    public static final String KEY = "crisis";
    private static final String W = "crisis";
    private static final long SCAN_NANOS = 5_000_000_000L;
    private static final long STATUS_NANOS = 60_000_000_000L;
    private static final int STEP = 100;
    private static final String ICON = "graphics/icons/markets/hostile_activity.png";

    private static long nextScan, nextStatus;
    private static boolean primed;
    private static int band = -1, lastProgress = -1;
    private static final Map<IntelInfoPlugin, String> ops = new IdentityHashMap<IntelInfoPlugin, String>();
    /** Each other player's latest, for the players window. */
    private static final Map<Integer, String> status = new ConcurrentHashMap<Integer, String>();

    private Crises() {
    }

    public static void forget() {
        nextScan = nextStatus = 0;
        primed = false;
        band = lastProgress = -1;
        pending = -1;
        appliedTo = null;
        ops.clear();
        status.clear();
    }

    static boolean handles(String w) {
        return W.equals(w);
    }

    /** Another player's crisis news: "" if none heard. */
    public static String statusOf(int player) {
        String s = status.get(player);
        return s == null ? "" : s;
    }

    // ---------------------------------------------------------------- carried over

    /** Our meter, for the character file (null if we have none). */
    public static JSONObject current() {
        try {
            // Still waiting to go back: saved as it was, not lost.
            JSONObject out = new JSONObject();
            JSONObject flags = outcomes();
            if (flags.length() > 0) out.put("flags", flags);
            if (pending >= 0 && appliedTo == null) return out.put("progress", pending);
            HostileActivityEventIntel ha = HostileActivityEventIntel.get();
            if (ha == null || ha.isEnded()) return out.length() == 0 ? null : out;
            return out.put("progress", ha.getProgress());
        } catch (Exception e) {
            return null;
        }
    }

    /** A friend's fresh copy: the host's meter and the host's crisis fleets aren't ours. */
    public static String dropHosts() {
        List<String> done = new ArrayList<String>();
        try {
            HostileActivityEventIntel ha = HostileActivityEventIntel.get();
            if (ha != null && ha.getProgress() > 0) {
                done.add("crisis meter (" + ha.getProgress() + " points)");
                ha.setProgress(0);
            }
            int n = 0;
            for (IntelInfoPlugin i : new ArrayList<IntelInfoPlugin>(Global.getSector().getIntelManager().getIntel())) {
                if (!(i instanceof GenericRaidFGI)) continue;
                GenericRaidFGI g = (GenericRaidFGI) i;
                if (g.isEnded() || g.isEnding() || !g.isPlayerTargeted()) continue;
                g.setListener(null); // or calling it off counts as our win over it (flags, rewards)
                g.abort();
                n++;
            }
            if (n > 0) done.add(n + " crisis operation" + (n == 1 ? "" : "s") + " against the host's colonies");
            int k = clearOutcomes();
            if (k > 0) done.add("the host's " + k + " crisis outcome" + (k == 1 ? "" : "s") + " (attacks beaten, deals made)");
        } catch (RuntimeException e) {
            log.warn("[MultiSector] couldn't take the host's colony crises out of this copy", e);
        }
        return done.isEmpty() ? "" : String.join(", ", done);
    }

    // ---------------------------------------------------------------- outcomes

    /**
     * What the game remembers of a player's crises once they're settled: attacks beaten, deals made or broken,
     * inspections. All in the player's memory, which a fresh copy has from the host, so they're carried in the
     * character file. Without them a beaten crisis comes back after a rejoin (the Diktat's attack, for one,
     * only stops for good once {@code $defeatedDiktatAttack} is set).
     */
    private static final String[] OUTCOMES = {
            SindrianDiktatHostileActivityFactor.DEFEATED_DIKTAT_ATTACK,
            SindrianDiktatHostileActivityFactor.MADE_DIKTAT_DEAL,
            SindrianDiktatHostileActivityFactor.BROKE_DIKTAT_DEAL,
            HegemonyHostileActivityFactor.DEFEATED_HEGEMONY,
            HegemonyHostileActivityFactor.INSPECTION_ATTEMPTS,
            HegemonyHostileActivityFactor.INSPECTIONS_DEFEATED,
            LuddicChurchHostileActivityFactor.DEFEATED_LUDDIC_CHURCH_EXPEDITION,
            LuddicChurchHostileActivityFactor.MADE_IMMIGRATION_DEAL_WITH_LUDDIC_CHURCH,
            LuddicChurchHostileActivityFactor.BROKE_LUDDIC_CHURCH_DEAL,
            LuddicPathHostileActivityFactor.DEFEATED_PATHER_EXPEDITION,
            PirateHostileActivityFactor.DEFEATED_LARGE_PIRATE_RAID,
            TriTachyonHostileActivityFactor.COUNTER_RAIDED_TRITACH,
            TriTachyonHostileActivityFactor.DEFEATED_MERC_ATTACK,
            TriTachyonHostileActivityFactor.BRIBED_MERC_ATTACK,
            PerseanLeagueMembership.DEFEATED_BLOCKADE,
    };

    private static JSONObject outcomes() throws Exception {
        MemoryAPI m = Global.getSector().getPlayerMemoryWithoutUpdate();
        JSONObject j = new JSONObject();
        for (String k : OUTCOMES) {
            if (!m.contains(k)) continue;
            Object v = m.get(k);
            if (v instanceof Boolean || v instanceof Number) j.put(k, v);
        }
        return j;
    }

    private static int clearOutcomes() {
        MemoryAPI m = Global.getSector().getPlayerMemoryWithoutUpdate();
        int n = 0;
        for (String k : OUTCOMES) {
            if (m.contains(k)) {
                m.unset(k);
                n++;
            }
        }
        fuelBonus(false);
        return n;
    }

    private static int restoreOutcomes(JSONObject flags) {
        if (flags == null) return 0;
        MemoryAPI m = Global.getSector().getPlayerMemoryWithoutUpdate();
        int n = 0;
        for (String k : OUTCOMES) {
            Object v = flags.opt(k);
            if (v instanceof Boolean) m.set(k, v);
            else if (v instanceof Number) m.set(k, ((Number) v).intValue());
            else continue;
            n++;
        }
        // The Diktat's reward for beating its attack: a stat on the player, which the copy doesn't have.
        if (flags.optBoolean(SindrianDiktatHostileActivityFactor.DEFEATED_DIKTAT_ATTACK, false)) fuelBonus(true);
        return n;
    }

    private static void fuelBonus(boolean on) {
        try {
            com.fs.starfarer.api.combat.MutableStat st = Global.getSector().getPlayerStats().getDynamic()
                    .getStat(Stats.getCommodityExportCreditsMultId(Commodities.FUEL));
            if (on) {
                st.modifyMult(DiktatFuelBonusScript.MOD_ID, 1f + DiktatFuelBonusScript.FUEL_EXPORT_BONUS,
                        "Proven stable source (due to outcome of Diktat conflict)");
            } else {
                st.unmodify(DiktatFuelBonusScript.MOD_ID);
            }
        } catch (RuntimeException e) {
            log.warn("[MultiSector] couldn't " + (on ? "put back" : "take out") + " the Diktat fuel export bonus", e);
        }
    }

    // ---------------------------------------------------------------- an attack's strength

    /** How much of an attack is left: its fleets' points against what it set out with, and when it's beaten. */
    static String strength(GenericRaidFGI g) {
        float spawned = g.getTotalFPSpawned();
        if (spawned <= 0f || !g.isSpawnedFleets()) return "";
        float left = 0f;
        for (CampaignFleetAPI f : g.getFleets()) {
            if (f != null && f.isAlive()) left += f.getFleetPoints();
        }
        return String.format(Locale.ROOT, "%.0f%% of its strength left (beaten below %.0f%%)",
                100f * left / spawned, 100f * g.getGroupAbortsMissionFPFraction());
    }

    /** Our own crisis operation this fleet is part of, as "name: strength", or null. */
    static String attackOf(CampaignFleetAPI f) {
        try {
            for (IntelInfoPlugin i : Global.getSector().getIntelManager().getIntel()) {
                if (!(i instanceof GenericRaidFGI)) continue;
                GenericRaidFGI g = (GenericRaidFGI) i;
                if (!g.isPlayerTargeted() || !g.getFleets().contains(f)) continue;
                return g.getBaseName() + ": " + strength(g);
            }
        } catch (RuntimeException e) {
            // just a log line
        }
        return null;
    }

    /** Our own meter back from the character file (same world only). */
    public static void startFrom(JSONObject export) {
        JSONObject c = export.optJSONObject(KEY);
        if (c == null) {
            log.info("[MultiSector] the character file has no colony crisis meter; ours starts at 0");
            return;
        }
        try {
            if (!Global.getSector().getSeedString().equals(export.optString("sourceWorld", ""))) {
                log.info("[MultiSector] the character file's crisis meter is from another world; ours starts at 0");
                return;
            }
            int flags = restoreOutcomes(c.optJSONObject("flags"));
            if (flags > 0) log.info("[MultiSector] our colony crisis outcomes are back: " + c.optJSONObject("flags"));
            if (!c.has("progress")) return;
            int want = Math.max(0, c.optInt("progress", 0));
            // Watched for a while: until our colonies are ours again there's no meter, and the game may start a new
            // one (at 0) after we've put ours into the copy's old one. Each one it starts gets ours.
            pending = want;
            appliedTo = null;
            watchUntil = System.nanoTime() + WATCH_NANOS;
            HostileActivityEventIntel ha = HostileActivityEventIntel.get();
            if (ha != null && !ha.isEnded()) {
                putBack(ha, want);
            } else {
                log.info("[MultiSector] no colony crisis meter here yet; ours (" + want + ") goes back when it starts");
            }
        } catch (RuntimeException e) {
            log.warn("[MultiSector] couldn't put our colony crisis meter back", e);
        }
    }

    /** Our meter from the character file, put into each meter the game starts while watched (-1: none). */
    private static int pending = -1;
    private static HostileActivityEventIntel appliedTo;
    private static long watchUntil;
    private static final long WATCH_NANOS = 600_000_000_000L;

    private static void putBack(HostileActivityEventIntel ha, int want) {
        int p = Math.min(ha.getMaxProgress(), Math.max(want, ha.getProgress()));
        ha.setProgress(p);
        appliedTo = ha;
        // Quiet: a meter put back isn't news (no "passed 300" on every join).
        primed = false;
        band = lastProgress = -1;
        log.info("[MultiSector] our colony crisis meter is back: " + p + " of " + ha.getMaxProgress());
    }

    // ---------------------------------------------------------------- told to everyone

    static void frame(Session s, long now) {
        if (now - nextScan < 0) return;
        nextScan = now + SCAN_NANOS;
        if (pending >= 0) {
            try {
                HostileActivityEventIntel ha = HostileActivityEventIntel.get();
                if (ha != null && !ha.isEnded() && ha != appliedTo) {
                    if (appliedTo != null) log.info("[MultiSector] the game started a new colony crisis meter; ours goes into it too");
                    putBack(ha, pending);
                }
                if (now - watchUntil > 0) {
                    pending = -1;
                    appliedTo = null;
                }
            } catch (RuntimeException e) {
                log.warn("[MultiSector] couldn't put our colony crisis meter back", e);
                pending = -1;
            }
        }
        try {
            scan(s, now);
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't check our colony crises", e);
        }
    }

    private static void scan(Session s, long now) throws Exception {
        String meter = "";
        HostileActivityEventIntel ha = HostileActivityEventIntel.get();
        if (ha != null && !ha.isEnded()) {
            int p = ha.getProgress();
            int max = ha.getMaxProgress();
            int minorAt = ha.getRequiredProgress(HostileActivityEventIntel.Stage.MINOR_EVENT);
            int b = minorAt > 0 && p >= minorAt ? 1 : 0;
            String top = topFactor(ha);
            meter = "crisis meter " + p + "/" + max + (top.isEmpty() ? "" : ", mostly " + top);
            if (primed && lastProgress >= 0 && p < lastProgress - 100) {
                send(s, "their colony crisis meter was reset (" + p + "/" + max + ")", meter);
            } else if (primed && band >= 0 && b > band) {
                send(s, "their colony crisis meter passed the minor event mark (" + p + "/" + max + ")"
                        + (top.isEmpty() ? "" : "; most pressure from " + top), meter);
            } else if (primed && lastProgress >= 0 && p / STEP > lastProgress / STEP) {
                // Every 100 points told too, so friends see it coming well before an event.
                send(s, "their colony crisis meter is at " + p + "/" + max
                        + (top.isEmpty() ? "" : ", mostly " + top), meter);
            }
            band = b;
            lastProgress = p;
        }
        for (IntelInfoPlugin i : Global.getSector().getIntelManager().getIntel()) {
            if (!(i instanceof GenericRaidFGI)) continue;
            GenericRaidFGI g = (GenericRaidFGI) i;
            if (!g.isPlayerTargeted()) continue;
            boolean over = g.isEnded() || g.isEnding();
            if (over && !ops.containsKey(g)) continue;
            String st = state(g);
            String old = ops.put(g, st);
            if (st.equals(old)) continue;
            String text = describe(g, st);
            if (primed || !over) {
                if (primed) send(s, text, meter);
                log.info("[MultiSector] our colony crisis: " + text);
            }
        }
        // Ended ones, once told.
        for (java.util.Iterator<Map.Entry<IntelInfoPlugin, String>> it = ops.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<IntelInfoPlugin, String> e = it.next();
            if (e.getValue().startsWith("over")) it.remove();
        }
        if (!primed) {
            primed = true; // what was already going on at load: kept quiet, the players window still shows it
        }
        if (now - nextStatus > 0) {
            nextStatus = now + STATUS_NANOS;
            String ongoing = "";
            for (Map.Entry<IntelInfoPlugin, String> e : ops.entrySet()) {
                ongoing = describe((GenericRaidFGI) e.getKey(), e.getValue());
                break;
            }
            String line = ongoing.isEmpty() ? meter : ongoing + (meter.isEmpty() ? "" : "; " + meter);
            if (!line.isEmpty()) {
                s.sendWorldEvent(new JSONObject().put("e", "world").put("w", W).put("p", s.getMyId())
                        .put("status", line).put("quiet", true).toString());
            }
        }
    }

    private static void send(Session s, String text, String meter) throws Exception {
        s.sendWorldEvent(new JSONObject().put("e", "world").put("w", W).put("p", s.getMyId())
                .put("text", text).put("status", meter.isEmpty() ? text : text + "; " + meter).toString());
        log.info("[MultiSector] told everyone about our colony crisis: " + text);
    }

    static void apply(JSONObject j) {
        int p = j.optInt("p", -1);
        Session s = Session.get();
        if (p < 0 || p == s.getMyId()) return;
        String st = j.optString("status", "");
        String who = s.playerName(p);
        // Logged on change, so a test can tell whether a friend's crisis meter reached us.
        if (!st.isEmpty() && !st.equals(status.put(p, st))) log.info("[MultiSector] " + who + "'s colony crises: " + st);
        if (j.optBoolean("quiet")) return;
        String text = j.optString("text", "");
        if (text.isEmpty()) return;
        log.info("[MultiSector] " + who + "'s colony crisis: " + text);
        String name = who == null || who.isEmpty() ? "Player " + p : who;
        Social.news(p, name, text);
        popup(p, name, text);
    }

    /** The game's own notification on the right, like its crisis alerts: the chat line alone was missed. */
    private static void popup(int p, String name, String text) {
        if (multisector.ui.PlayersIntel.crisisNews(p, name, text)) return;
        try {
            com.fs.starfarer.api.campaign.CampaignUIAPI ui = Global.getSector().getCampaignUI();
            if (ui == null) return;
            MessageIntel m = new MessageIntel(name + "'s colony crisis", Social.colorOf(p));
            m.addLine(BaseIntelPlugin.BULLET + multisector.ui.PlayersIntel.lit(text), com.fs.starfarer.api.util.Misc.getTextColor());
            m.setIcon(ICON);
            ui.addMessage(m);
        } catch (RuntimeException e) {
            log.warn("[MultiSector] couldn't show " + name + "'s colony crisis notice", e);
        }
    }

    // ---------------------------------------------------------------- describing

    private static String state(GenericRaidFGI g) {
        if (g.isAborted()) return "over: called off";
        if (g.isEnded() || g.isEnding()) {
            if (g.isSucceeded()) return "over: it succeeded";
            if (g.isFailed()) return "over: beaten back";
            return "over";
        }
        if (!g.isSpawnedFleets()) return "assembling";
        FGAction a = g.getCurrentAction();
        if (a != null && GenericRaidFGI.PAYLOAD_ACTION.equals(a.getId())) return "at the target";
        return "on its way";
    }

    private static String describe(GenericRaidFGI g, String st) {
        String name = g.getBaseName();
        String where = "";
        try {
            if (g.getParams() != null && g.getParams().raidParams != null && g.getParams().raidParams.where != null) {
                where = g.getParams().raidParams.where.getBaseName();
            }
        } catch (RuntimeException ignored) {
            // no place, then
        }
        String eta = "";
        if (st.equals("assembling") || st.equals("on its way")) {
            try {
                float days = g.getETAUntil(GenericRaidFGI.PAYLOAD_ACTION);
                if (days > 0f) eta = String.format(Locale.ROOT, ", about %.0f days out", days);
            } catch (RuntimeException ignored) {
                // no estimate
            }
        }
        return (name == null || name.isEmpty() ? "a crisis operation" : name) + " against their colonies"
                + (where.isEmpty() ? "" : " in " + where) + ": " + st + eta + left(g, st);
    }

    private static String left(GenericRaidFGI g, String st) {
        if (st.startsWith("over") || st.equals("assembling")) return "";
        try {
            String k = strength(g);
            return k.isEmpty() ? "" : ", " + k;
        } catch (RuntimeException e) {
            return "";
        }
    }

    /** The factor adding the most to the meter now, by its own description. */
    private static String topFactor(HostileActivityEventIntel ha) {
        EventFactor best = null;
        int most = 0;
        for (EventFactor f : ha.getFactors()) {
            try {
                if (f.isOneTime()) continue;
                int p = f.getProgress(ha);
                if (p > most) {
                    most = p;
                    best = f;
                }
            } catch (RuntimeException ignored) {
                // a mod's factor that can't say
            }
        }
        if (best == null) return "";
        try {
            String d = best.getDesc(ha);
            return d == null ? "" : d.trim();
        } catch (RuntimeException e) {
            return "";
        }
    }
}
