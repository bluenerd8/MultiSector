package multisector.sync;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.econ.Industry;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.impl.campaign.econ.RecentUnrest;
import com.fs.starfarer.api.impl.campaign.ids.Industries;
import com.fs.starfarer.api.impl.campaign.intel.deciv.DecivTracker;
import multisector.net.Session;
import multisector.nex.Nex;
import org.apache.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/**
 * NPC factions' markets as the host has them, and what a friend does to them
 * going up to the host (phase 2 of sharing Nexerelin's world).
 *
 * <ul>
 * <li><b>The host</b> sends each NPC market's recent unrest, industries and
 *     disrupted industries ({@code {"e":"nexstate","m":{key:{u,i:[ids],d:{id:days}}}}}),
 *     every 10 s when it changed and once a minute. Its world is where raids,
 *     invasions, agents and Nexerelin's planners leave their mark.</li>
 * <li><b>A friend</b> following the host's Nexerelin sets theirs to match:
 *     industries added or removed (never the population), disruption, unrest.
 *     Never at a market they're docked at.</li>
 * <li><b>What the friend did themselves</b> (a raid, a bombardment, one of
 *     their agents' operations) shows as more unrest, longer disruption, a
 *     smaller market or a ruined one than the host's state allows for. It
 *     counts only if they were at that market in the last minute, or their
 *     own agent just worked there (anything else is this copy's own roll of
 *     the dice, which the host's state replaces). It goes to the host
 *     ({@code {"e":"nexhit",key,by,u,s,d,deciv}}), whose world takes it in,
 *     and so everyone's does. Until the host's state for that market changes
 *     (or 20 s pass), the friend leaves it as it is.</li>
 * </ul>
 */
final class NexMarkets {

    private static final Logger log = Global.getLogger(NexMarkets.class);
    private static final long STATE_NANOS = 10_000_000_000L;
    private static final long RESEND_NANOS = 60_000_000_000L;
    private static final long CHECK_NANOS = 2_000_000_000L;
    private static final long PENDING_NANOS = 20_000_000_000L;
    /** A friend was at the market this recently: what changed there is theirs. */
    private static final long VISIT_NANOS = 60_000_000_000L;
    /** Disruption more than this many days over what the host's allows for counts. */
    private static final float DISRUPT_SLACK = 1.5f;

    private NexMarkets() {
    }

    // ---- host
    private static String stateSent;
    private static long stateAt, nextState;

    // ---- friend
    /** What the host's state left each market at (and when, for disruption running down). */
    private static final class Base {
        int unrest;
        int size;
        long at;
        final Map<String, Float> disrupt = new HashMap<String, Float>();
    }

    private static final Map<String, Base> base = new HashMap<String, Base>();
    private static final Map<String, Long> pendingUntil = new HashMap<String, Long>();
    private static final Map<String, String> lastState = new HashMap<String, String>();
    private static final Map<String, Long> visited = new HashMap<String, Long>();
    private static final Set<String> ruinedHere = new HashSet<String>();
    private static long nextCheck;

    static void forget() {
        stateSent = null;
        base.clear();
        pendingUntil.clear();
        lastState.clear();
        visited.clear();
        ruinedHere.clear();
    }

    static boolean handles(String e) {
        return "nexstate".equals(e) || "nexhit".equals(e);
    }

    // ================================================================ host

    static void hostFrame(Session s, long now) throws Exception {
        if (now - nextState < 0) return;
        nextState = now + STATE_NANOS;
        JSONObject all = new JSONObject();
        for (MarketAPI m : Global.getSector().getEconomy().getMarketsCopy()) {
            if (!NexSync.shared(m)) continue;
            all.put(NexSync.key(m), describe(m));
        }
        String text = all.toString();
        if (text.equals(stateSent) && now - stateAt < RESEND_NANOS) return;
        stateSent = text;
        stateAt = now;
        s.sendWorldEvent(new JSONObject().put("e", "nexstate").put("m", all).toString());
    }

    private static JSONObject describe(MarketAPI m) throws Exception {
        JSONObject o = new JSONObject();
        o.put("u", RecentUnrest.getPenalty(m));
        JSONArray inds = new JSONArray();
        JSONObject d = new JSONObject();
        for (Industry ind : m.getIndustries()) {
            inds.put(ind.getId());
            if (ind.isDisrupted()) d.put(ind.getId(), (int) Math.ceil(ind.getDisruptedDays()));
        }
        o.put("i", inds);
        if (d.length() > 0) o.put("d", d);
        return o;
    }

    /** Host: a friend's raid, bombardment or agent: our world takes it in, and everyone's follows. */
    private static void hit(Session s, JSONObject j) throws Exception {
        String key = j.optString("key");
        String by = j.optString("by", "a player");
        SectorEntityToken e = NexSync.entityOf(key);
        MarketAPI m = e == null ? null : e.getMarket();
        if (!NexSync.shared(m)) return;
        StringBuilder what = new StringBuilder();
        if (j.optBoolean("deciv")) {
            log.info("[MultiSector] " + by + " ruined " + m.getName() + " on their game; ruined here too");
            s.notice(by + " ruined " + m.getName() + ".");
            DecivTracker.decivilize(m, false, true);
            stateSent = null;
            return;
        }
        int u = j.optInt("u", 0);
        if (u > 0) {
            RecentUnrest.get(m, true).add(u, "Unrest caused by " + by);
            what.append(" +").append(u).append(" unrest");
        }
        int sz = j.optInt("s", 0);
        if (sz > 0 && m.getSize() - sz >= 1) {
            NexSync.setSize(m, m.getSize() - sz);
            what.append(" size -").append(sz);
        }
        JSONObject d = j.optJSONObject("d");
        Iterator<?> it = d == null ? null : d.keys();
        while (it != null && it.hasNext()) {
            String id = (String) it.next();
            Industry ind = m.getIndustry(id);
            float days = (float) d.optDouble(id, 0);
            if (ind == null || days <= 0 || !ind.canBeDisrupted()) continue;
            ind.setDisrupted(ind.getDisruptedDays() + days);
            what.append(" ").append(id).append(" +").append(Math.round(days)).append("d");
        }
        if (what.length() == 0) return;
        log.info("[MultiSector] " + by + " hit " + m.getName() + " on their game:" + what);
        stateSent = null; // the new state goes out on the next pass
        nextState = 0;
    }

    // ================================================================ friend

    static void apply(Session s, JSONObject j) throws Exception {
        String e = j.optString("e");
        if ("nexhit".equals(e)) {
            if (s.getState() == Session.State.HOSTING) hit(s, j);
            return;
        }
        if (s.getState() == Session.State.HOSTING) return;
        check(s, true); // anything we did here goes up before the host's state is laid over it
        JSONObject all = j.getJSONObject("m");
        SectorEntityToken talking = NpcSync.dialogTarget();
        long now = System.nanoTime();
        Iterator<?> it = all.keys();
        while (it.hasNext()) {
            String key = (String) it.next();
            JSONObject o = all.optJSONObject(key);
            if (o == null) continue;
            SectorEntityToken ent = NexSync.entityOf(key);
            MarketAPI m = ent == null ? null : ent.getMarket();
            if (!NexSync.shared(m)) continue;
            if (talking != null && talking.getMarket() == m) continue; // never under someone docked there
            String text = o.toString();
            Long until = pendingUntil.get(key);
            if (until != null) {
                if (now - until < 0 && text.equals(lastState.get(key))) continue; // the host hasn't taken our hit in yet
                pendingUntil.remove(key);
            }
            lastState.put(key, text);
            follow(m, o);
            Base b = new Base();
            b.unrest = RecentUnrest.getPenalty(m);
            b.size = m.getSize();
            b.at = Global.getSector().getClock().getTimestamp();
            for (Industry ind : m.getIndustries()) if (ind.isDisrupted()) b.disrupt.put(ind.getId(), ind.getDisruptedDays());
            base.put(key, b);
        }
    }

    /** One market as the host has it. */
    private static void follow(MarketAPI m, JSONObject o) {
        JSONArray inds = o.optJSONArray("i");
        if (inds != null && inds.length() > 0) {
            Set<String> want = new HashSet<String>();
            for (int i = 0; i < inds.length(); i++) want.add(inds.optString(i));
            for (String id : want) {
                if (m.hasIndustry(id) || Global.getSettings().getIndustrySpec(id) == null) continue;
                try {
                    m.addIndustry(id);
                } catch (RuntimeException ex) {
                    log.warn("[MultiSector] couldn't add " + id + " to " + m.getName(), ex);
                }
            }
            for (Industry ind : new java.util.ArrayList<Industry>(m.getIndustries())) {
                String id = ind.getId();
                if (want.contains(id) || Industries.POPULATION.equals(id)) continue;
                try {
                    m.removeIndustry(id, null, false);
                } catch (RuntimeException ex) {
                    log.warn("[MultiSector] couldn't remove " + id + " from " + m.getName(), ex);
                }
            }
        }
        JSONObject d = o.optJSONObject("d");
        for (Industry ind : m.getIndustries()) {
            if (!ind.canBeDisrupted()) continue;
            float want = d == null ? 0f : (float) d.optDouble(ind.getId(), 0);
            float have = ind.isDisrupted() ? ind.getDisruptedDays() : 0f;
            if (Math.abs(want - have) > 1f) ind.setDisrupted(want);
        }
        int u = o.optInt("u", 0);
        if (u != RecentUnrest.getPenalty(m)) {
            RecentUnrest r = RecentUnrest.get(m, u > 0);
            if (r != null) r.setPenalty(u);
        }
    }

    /**
     * Friend: what we did to NPC markets since the host's state, sent up. {@code now} runs it at once (before
     * the host's state or owners are laid over ours); otherwise every 2 s.
     */
    static void check(Session s, boolean now) {
        long t = System.nanoTime();
        // Where we are: changes there in the next minute are ours (a raid, a bombardment).
        SectorEntityToken talking = NpcSync.dialogTarget();
        if (talking != null && talking.getMarket() != null && NexSync.shared(talking.getMarket())) {
            visited.put(NexSync.key(talking.getMarket()), t);
        }
        if (!now && t - nextCheck < 0) return;
        nextCheck = t + CHECK_NANOS;
        if (base.isEmpty()) return;
        String me = s.playerName(s.getMyId());
        for (Iterator<Map.Entry<String, Base>> it = base.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, Base> e = it.next();
            String key = e.getKey();
            Base b = e.getValue();
            SectorEntityToken ent = NexSync.entityOf(key);
            MarketAPI m = ent == null ? null : ent.getMarket();
            if (talking != null && m != null && talking.getMarket() == m) continue; // once they've left the market
            Long v = visited.get(key);
            boolean ours = (v != null && t - v < VISIT_NANOS) || (m != null && Nex.ourAgentActedAt(m));
            try {
                if (m == null || m.isPlanetConditionMarketOnly() || !m.isInEconomy()) {
                    it.remove();
                    if (!ours) continue;
                    ruinedHere.add(key);
                    send(s, new JSONObject().put("e", "nexhit").put("key", key).put("by", me).put("deciv", true), key, t);
                    log.info("[MultiSector] we ruined a market (" + key + "); the host's world follows");
                    continue;
                }
                if (!ours) continue;
                JSONObject hit = new JSONObject();
                int u = RecentUnrest.getPenalty(m);
                if (u > b.unrest) hit.put("u", u - b.unrest);
                if (m.getSize() < b.size) hit.put("s", b.size - m.getSize());
                float since = Global.getSector().getClock().getElapsedDaysSince(b.at);
                JSONObject d = new JSONObject();
                for (Industry ind : m.getIndustries()) {
                    if (!ind.isDisrupted()) continue;
                    Float had = b.disrupt.get(ind.getId());
                    float expected = had == null ? 0f : Math.max(0f, had - since);
                    float extra = ind.getDisruptedDays() - expected;
                    if (extra > DISRUPT_SLACK) d.put(ind.getId(), Math.round(extra));
                }
                if (d.length() > 0) hit.put("d", d);
                if (hit.length() == 0) continue;
                send(s, hit.put("e", "nexhit").put("key", key).put("by", me), key, t);
                log.info("[MultiSector] we hit " + m.getName() + " (" + hit + "); the host's world follows");
                // What it is now is the new starting point, so this isn't sent twice.
                b.unrest = u;
                b.size = m.getSize();
                b.at = Global.getSector().getClock().getTimestamp();
                b.disrupt.clear();
                for (Industry ind : m.getIndustries()) if (ind.isDisrupted()) b.disrupt.put(ind.getId(), ind.getDisruptedDays());
            } catch (Exception ex) {
                log.warn("[MultiSector] couldn't tell the host what we did to " + key, ex);
            }
        }
    }

    private static void send(Session s, JSONObject j, String key, long now) {
        s.sendWorldEvent(j.toString());
        pendingUntil.put(key, now + PENDING_NANOS);
    }

    /** Friend: we've just sent the host a hit on this market and it hasn't come back yet: leave it be. */
    static boolean pending(String key) {
        Long until = pendingUntil.get(key);
        return until != null && System.nanoTime() - until < 0;
    }

    /** Friend: we ruined this market ourselves; the host's world is about to follow, so don't found it again. */
    static boolean ruinedHere(String key) {
        return ruinedHere.contains(key);
    }

    /** Friend: the host's owners set this market's size: that's the starting point now. */
    static void sawSize(String key, int size) {
        Base b = base.get(key);
        if (b != null) b.size = size;
    }

    /** Friend: the host's world changed this market here (it changed hands): what it is now isn't our doing. */
    static void rebase(String key, MarketAPI m) {
        Base b = base.get(key);
        if (b == null) return;
        b.unrest = RecentUnrest.getPenalty(m);
        b.size = m.getSize();
        b.at = Global.getSector().getClock().getTimestamp();
        b.disrupt.clear();
        for (Industry ind : m.getIndustries()) if (ind.isDisrupted()) b.disrupt.put(ind.getId(), ind.getDisruptedDays());
    }

    /** Friend: the host's world ruined it, not us. */
    static void gone(String key) {
        base.remove(key);
    }
}
