package multisector.sync;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.PersonImportance;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.campaign.econ.SubmarketAPI;
import com.fs.starfarer.api.characters.FullName;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.impl.campaign.ids.Submarkets;
import com.fs.starfarer.api.impl.campaign.intel.contacts.ContactIntel;
import com.fs.starfarer.api.impl.campaign.submarkets.StoragePlugin;
import multisector.character.CharacterExporter;
import multisector.character.ProfileApplier;
import multisector.character.ShipJson;
import multisector.net.Session;
import multisector.ui.MultiSectorConfig;
import org.apache.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * A friend's progress that belongs to the world rather than the character,
 * kept by the host in its save: contacts, learned blueprints, and what they
 * keep in storage at ports that aren't a player's colony (rented storage,
 * abandoned stations).
 *
 * <p>A friend plays on a fresh copy of the host's save each session, so
 * anything that lives only in their copy was lost on the next download. The
 * character and fleet are portable (the per-world character file). This is
 * the rest:
 * <ul>
 * <li><b>The friend's game</b> checks its record every 5 s and sends it to the
 *     host whenever it changed: {@code {"k":"wb","v":1,"w":seed,"seq":n,
 *     "sum":hex,"d":text}}. It sends again every 10 s until the host answers
 *     with the same sequence and checksum.</li>
 * <li><b>The host</b> checks it whole (format, its own world, the checksum,
 *     the record's shape) and keeps it in the save's persistent data under
 *     the sender's name, unless it already has a newer one. It answers
 *     {@code {"k":"wback","seq":n,"sum":hex,"ok":true}}, or why not. It also
 *     writes a readable backup to {@code saves/common}, never loaded.</li>
 * <li><b>A fresh copy</b> carries the host's records. The friend's game
 *     applies its own once, all or nothing: the record is checked and parsed
 *     before anything changes. A copy they keep playing (offline, or not
 *     downloaded again) is marked, so an older record never replaces what they
 *     did since. Nothing is sent before the record is applied, so a copy that
 *     hasn't caught up can't overwrite the host's.</li>
 * </ul>
 * Contacts are the friend's alone: on a fresh copy the host's contacts end,
 * and theirs come back, at the same market, in the same state, with the same
 * standing. A contact whose market is gone, or a blueprint this game doesn't
 * know (a mod), is kept in the record and sent again, never dropped.
 * Blueprints are only ever added: the copy keeps what the host's faction
 * knows. Storage is the friend's alone too: on a fresh copy every storage that
 * isn't a colony's is emptied of the host's things and filled with theirs
 * (cargo and ships), and one they paid to open is open (never closed). A port
 * that's gone, or an item or hull this game doesn't have, is kept in the
 * record. Colonies' storage is {@link ColonySync}'s.
 */
public final class WorldBound {

    static final int FORMAT = 1;
    /** Host's save: player name -> {seq, sum, d, day}, as one JSON text. */
    private static final String STORE_KEY = "$multisector_worldbound";
    /** A friend's copy: {name, dl, seq, carried}, set once our record is applied here. */
    private static final String LOCAL_KEY = "$multisector_worldboundLocal";
    /**
     * A friend's copy: the storage here is the friend's own, so it goes into
     * their character file (from 0.1.32 storage is kept there, with the fleet).
     */
    private static final String STORAGE_OURS_KEY = "$multisector_storageOurs";
    /** A friend's copy: storage of theirs that can't be here (a port that's gone, a missing mod's item). */
    private static final String STORAGE_CARRIED_KEY = "$multisector_storageCarried";

    private static final long CHECK_NANOS = 5_000_000_000L;
    private static final long RESEND_NANOS = 10_000_000_000L;
    private static final long BACKUP_NANOS = 30_000_000_000L;

    private static final Logger log = Global.getLogger(WorldBound.class);

    private WorldBound() {
    }

    // ---- friend
    private static boolean ready;
    /** Never send this session (the host has newer, or our record couldn't be read). */
    private static boolean blocked;
    private static String myName;
    private static long seq;
    private static String lastSent = "";
    private static String lastSum = "";
    private static boolean acked = true;
    /** Our record started empty this load (the copy had none of ours): the host's, if it has one, is the real one. */
    private static boolean startedEmpty;
    private static long nextCheck;
    private static long nextResend;
    /** What we couldn't apply here: {contacts: [...], bp: {ships, weapons, fighters, mods, charMods}, storage: {market: {cargo, ships}}}. */
    private static JSONObject carried = new JSONObject();

    // ---- host
    private static boolean backupDirty;
    private static long nextBackup;
    /** This load's records have been checked against the backup. */
    private static boolean backupMerged;

    // ================================================================ every frame

    static void frame(Session s) {
        if (!MultiSectorConfig.isKeepWorldProgress()) return;
        long now = System.nanoTime();
        try {
            if (s.getState() == Session.State.HOSTING) {
                if (!backupMerged) {
                    backupMerged = true;
                    mergeBackup();
                }
                if (backupDirty && now - nextBackup >= 0) {
                    nextBackup = now + BACKUP_NANOS;
                    backupDirty = false;
                    writeBackup();
                }
                return;
            }
            if (s.getState() != Session.State.CONNECTED || s.getMyId() < 0) return;
            if (ProfileApplier.appliedFor() == null) return; // the copy still has the host's character
            if (!ready) prepare(s);
            if (blocked || !ready) return;
            if (now - nextCheck >= 0) {
                nextCheck = now + CHECK_NANOS;
                String d = record().toString();
                if (!d.equals(lastSent)) {
                    seq++;
                    lastSent = d;
                    lastSum = sum(d);
                    acked = false;
                    keepLocal();
                    send(s);
                    nextResend = now + RESEND_NANOS;
                    return;
                }
            }
            if (!acked && now - nextResend >= 0) {
                nextResend = now + RESEND_NANOS;
                send(s);
            }
        } catch (Exception e) {
            log.warn("[MultiSector] world-bound progress failed this frame", e);
            nextCheck = now + CHECK_NANOS;
        }
    }

    private static void send(Session s) throws Exception {
        s.sendSocialTo(Session.hostId(), new JSONObject().put("k", "wb").put("v", FORMAT)
                .put("w", Global.getSector().getSeedString()).put("seq", seq).put("sum", lastSum)
                .put("d", lastSent).toString());
    }

    /** A "wb" (on the host) or "wback" (on the friend). */
    static void received(Session s, Session.PlayerMessage m, String k, JSONObject j) throws Exception {
        if (!MultiSectorConfig.isKeepWorldProgress()) return;
        if ("wb".equals(k) && s.getState() == Session.State.HOSTING) {
            store(s, m, j);
        } else if ("wback".equals(k) && s.getState() == Session.State.CONNECTED && m.from == Session.hostId()) {
            if (j.optBoolean("ok")) {
                if (j.optLong("seq", -1) == seq && lastSum.equals(j.optString("sum"))) acked = true;
            } else if (j.has("have") && startedEmpty && takeHosts(s, j)) {
                // done: the host's record is in, and ours goes out again on the next check
            } else if (j.has("have")) {
                blocked = true;
                log.warn("[MultiSector] the host has a newer record of our progress (" + j.optLong("have")
                        + ", ours " + seq + "): not sending this copy's");
                s.notice("The host has newer contacts and blueprints of yours than this copy of the world. "
                        + "This copy's aren't kept: get a fresh copy (F8) to carry on with them.");
            } else {
                log.warn("[MultiSector] the host refused our progress record: " + j.optString("why"));
                acked = true; // resending the same thing won't help; a change sends again
            }
        }
    }

    /**
     * The host has a newer record of ours than this copy, and this copy never had one (a restored character, or a
     * copy whose own record was missing): bring the host's in, as a fresh copy would have, instead of playing on with
     * the host's blueprints and contacts. False if it didn't come with one we can read.
     */
    private static boolean takeHosts(Session s, JSONObject j) {
        String text = j.optString("d", "");
        long have = j.optLong("have", 0);
        if (text.isEmpty() || !sum(text).equals(j.optString("sum"))) return false;
        try {
            JSONObject d = new JSONObject(text);
            check(d);
            MissionsKept.beforeApply();
            String result = apply(d);
            seq = have;
            lastSent = ""; // send ours again, now with the host's in it
            startedEmpty = false;
            keepLocal();
            log.info("[MultiSector] this copy had no record of ours; took the host's (" + have + "): " + result);
            s.notice("Your contacts and blueprints in this world are back (from the host): " + result + ".");
            return true;
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't take the host's record of our progress", e);
            return false;
        }
    }

    // ================================================================ host

    private static void store(Session s, Session.PlayerMessage m, JSONObject j) throws Exception {
        String name = m.fromName == null ? "" : m.fromName.trim();
        long n = j.optLong("seq", -1);
        String sum = j.optString("sum", "");
        String d = j.optString("d", "");
        String why = null;
        if (j.optInt("v", -1) != FORMAT) why = "format " + j.optInt("v", -1);
        else if (name.isEmpty()) why = "no player name";
        else if (!Global.getSector().getSeedString().equals(j.optString("w"))) why = "another world";
        else if (n <= 0) why = "no sequence";
        else if (!sum(d).equals(sum)) why = "checksum";
        else {
            try {
                check(new JSONObject(d));
            } catch (Exception e) {
                why = "unreadable: " + e.getMessage();
            }
        }
        if (why != null) {
            log.warn("[MultiSector] refused " + name + "'s progress record (" + why + ")");
            s.sendSocialTo(m.from, new JSONObject().put("k", "wback").put("seq", n).put("ok", false).put("why", why).toString());
            return;
        }
        JSONObject all = storeOrNull();
        if (all == null) {
            // Never replace every player's records with this one: the stored text is damaged.
            log.warn("[MultiSector] the players' progress records in this save can't be read; not changing them");
            s.sendSocialTo(m.from, new JSONObject().put("k", "wback").put("seq", n).put("ok", false)
                    .put("why", "the host's records are damaged").toString());
            return;
        }
        JSONObject had = all.optJSONObject(name);
        long have = had == null ? 0 : had.optLong("seq", 0);
        if (had != null && (n < have || (n == have && !sum.equals(had.optString("sum"))))) {
            log.warn("[MultiSector] " + name + " sent an older progress record (" + n + ", kept " + have + "): kept ours");
            // With ours: a friend whose copy had none of theirs (a restored character) takes it in.
            s.sendSocialTo(m.from, new JSONObject().put("k", "wback").put("seq", n).put("ok", false).put("have", have)
                    .put("d", had.optString("d", "")).put("sum", had.optString("sum", "")).toString());
            return;
        }
        if (had == null || n > have) {
            all.put(name, new JSONObject().put("seq", n).put("sum", sum).put("d", d)
                    .put("day", Global.getSector().getClock().getTimestamp()));
            Global.getSector().getPersistentData().put(STORE_KEY, all.toString());
            backupDirty = true;
            log.info("[MultiSector] kept " + name + "'s contacts and blueprints (" + n + ")");
        }
        Ledger.noteRecord(name); // ours matches theirs now: for the host's join check
        s.sendSocialTo(m.from, new JSONObject().put("k", "wback").put("seq", n).put("sum", sum).put("ok", true).toString());
    }

    private static String backupFile() {
        return CharacterExporter.worldFile(Global.getSector().getSeedString())
                .replace("multisector_world_", "multisector_worldbound_");
    }

    /**
     * Host, once per load: a player whose record in the backup is newer than
     * the one in this save (an older save was loaded) gets the backup's. A
     * friend's fleet never goes back with the host's save, so what they keep
     * here mustn't either. Each record's checksum is checked; a damaged one
     * is left out.
     */
    private static void mergeBackup() {
        JSONObject backup;
        try {
            String text = Global.getSettings().readTextFileFromCommon(backupFile());
            if (text == null || text.trim().isEmpty()) return;
            backup = new JSONObject(text);
        } catch (Exception e) {
            return; // no backup yet
        }
        JSONObject all = storeOrNull();
        if (all == null) return; // damaged: never touched
        boolean changed = false;
        Iterator<?> it = backup.keys();
        while (it.hasNext()) {
            String name = (String) it.next();
            JSONObject b = backup.optJSONObject(name);
            if (b == null) continue;
            String d = b.optString("d", "");
            if (!sum(d).equals(b.optString("sum"))) {
                log.warn("[MultiSector] the backup of " + name + "'s progress is damaged; not using it");
                continue;
            }
            JSONObject had = all.optJSONObject(name);
            long have = had == null ? 0 : had.optLong("seq", 0);
            if (b.optLong("seq", 0) <= have) continue;
            try {
                check(new JSONObject(d));
            } catch (Exception e) {
                log.warn("[MultiSector] the backup of " + name + "'s progress can't be read; not using it");
                continue;
            }
            put(all, name, b);
            changed = true;
            log.info("[MultiSector] " + name + "'s progress in this save was older (" + have + ") than the backup's ("
                    + b.optLong("seq", 0) + "): using the backup's");
        }
        if (changed) Global.getSector().getPersistentData().put(STORE_KEY, all.toString());
    }

    /** A readable copy for recovery, and for loading an older save (see mergeBackup). */
    private static void writeBackup() {
        try {
            String file = backupFile();
            JSONObject all = storeOrNull();
            if (all == null) return; // keep the last good backup
            Global.getSettings().writeTextFileToCommon(file, all.toString(2));
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't write the backup of players' progress records", e);
        }
    }

    // ================================================================ friend: applying

    /** Once per load, before anything is sent: our record from the host's save, applied if this is a fresh copy. */
    private static void prepare(Session s) {
        myName = s.playerName(s.getMyId());
        ready = true;
        JSONObject local = json(LOCAL_KEY);
        JSONObject all = storeOrNull();
        JSONObject entry = all == null ? null : all.optJSONObject(myName);
        long stored = entry == null ? 0 : entry.optLong("seq", 0);
        String dl = String.valueOf(ProfileApplier.appliedFor());
        if (myName.equals(local.optString("name")) && dl.equals(local.optString("dl"))) {
            // This copy is the one we've been playing: what's in it is newer than the record it came with.
            seq = Math.max(stored, local.optLong("seq", 0));
            JSONObject c = local.optJSONObject("carried");
            carried = c == null ? new JSONObject() : c;
            // Before 0.1.32 the record carried storage too: what it held for later goes with the character now.
            JSONObject oldSt = carried.optJSONObject("storage");
            if (oldSt != null) {
                if (!storageIsOurs()) setCarriedStorage(oldSt);
                carried.remove("storage");
            }
            markStorageOurs(); // our record was applied here before: the storage in this copy is ours
            try {
                // Finished missions: this copy has ours; the host's record may hold some of a contact not here.
                String text = entry == null ? "" : entry.optString("d", "");
                if (!text.isEmpty() && sum(text).equals(entry.optString("sum"))) MissionsKept.continuing(new JSONObject(text));
            } catch (Exception e) {
                log.warn("[MultiSector] couldn't read the finished missions in our record", e);
            }
            startedEmpty = seq == 0;
            log.info("[MultiSector] continuing this copy's own contacts and blueprints (" + seq + ")");
            return;
        }
        JSONObject d;
        try {
            if (all == null) throw new IllegalStateException("the records in the host's save are damaged");
            if (entry == null) {
                d = new JSONObject(); // nothing kept yet: start with our own (none)
            } else {
                String text = entry.optString("d", "");
                if (!sum(text).equals(entry.optString("sum"))) throw new IllegalStateException("checksum doesn't match");
                d = new JSONObject(text);
                check(d);
            }
        } catch (Exception e) {
            blocked = true; // never overwrite the host's record with a copy that couldn't take it in
            log.warn("[MultiSector] our progress record in the host's save is damaged: " + e.getMessage());
            s.notice("Your contacts, blueprints and storage kept in the host's world couldn't be read, so nothing changed "
                    + "and nothing is sent this session. The host's backup in saves/common has them.");
            return;
        }
        boolean tookStorage = !storageIsOurs();
        MissionsKept.beforeApply();
        String result = apply(d);
        seq = stored;
        startedEmpty = entry == null;
        keepLocal();
        log.info("[MultiSector] applied our progress record (" + stored + "): " + result);
        if (tookStorage) {
            // Storage is kept with the fleet from now on: write it there at once, so it's never in neither place.
            log.info("[MultiSector] our storage came from the host's record this once; it's kept with our character now");
            SessionGuard.exportCharacter("storage now kept with the character");
        }
        if (entry != null) s.notice("Your contacts and blueprints in this world are back: " + result + ".");
        else if (result.contains("host's")) s.notice("Contacts and storage here are your own now: " + result + ".");
    }

    private static void keepLocal() {
        try {
            Global.getSector().getPersistentData().put(LOCAL_KEY, new JSONObject().put("name", myName)
                    .put("dl", String.valueOf(ProfileApplier.appliedFor())).put("seq", seq).put("carried", carried).toString());
        } catch (Exception ignored) {
            // a JSON put with a string key can't fail
        }
    }

    /** The record's shape, all of it, before anything is applied. Throws on anything wrong. */
    private static void check(JSONObject d) throws Exception {
        JSONArray contacts = d.optJSONArray("contacts");
        if (d.has("contacts") && contacts == null) throw new IllegalArgumentException("contacts isn't a list");
        for (int i = 0; contacts != null && i < contacts.length(); i++) {
            JSONObject c = contacts.getJSONObject(i);
            if (c.optString("id", "").isEmpty()) throw new IllegalArgumentException("a contact without an id");
            c.getJSONObject("person");
            ContactIntel.ContactState.valueOf(c.getString("state"));
        }
        JSONObject bp = d.optJSONObject("bp");
        if (d.has("bp") && bp == null) throw new IllegalArgumentException("bp isn't an object");
        for (String key : BP_KEYS) {
            if (bp == null || !bp.has(key)) continue;
            JSONArray a = bp.getJSONArray(key);
            for (int i = 0; i < a.length(); i++) a.getString(i);
        }
        if (d.has("done") && d.optJSONObject("done") == null) throw new IllegalArgumentException("done isn't an object");
        JSONArray cs = d.optJSONArray("contracts");
        if (d.has("contracts") && cs == null) throw new IllegalArgumentException("contracts isn't a list");
        for (int i = 0; cs != null && i < cs.length(); i++) cs.getJSONObject(i);
        JSONArray ms = d.optJSONArray("missions");
        if (d.has("missions") && ms == null) throw new IllegalArgumentException("missions isn't a list");
        if (d.has("production") && d.optJSONObject("production") == null) throw new IllegalArgumentException("production isn't an object");
        for (int i = 0; ms != null && i < ms.length(); i++) ms.getJSONObject(i);
        JSONObject st = d.optJSONObject("storage");
        if (d.has("storage") && st == null) throw new IllegalArgumentException("storage isn't an object");
        Iterator<?> it = st == null ? null : st.keys();
        while (it != null && it.hasNext()) {
            JSONObject one = st.getJSONObject((String) it.next());
            if (one.has("cargo")) {
                JSONArray a = one.getJSONArray("cargo");
                for (int i = 0; i < a.length(); i++) a.getJSONObject(i);
            }
            if (one.has("ships")) {
                JSONArray a = one.getJSONArray("ships");
                for (int i = 0; i < a.length(); i++) a.getJSONObject(i).getString("hull");
            }
        }
    }

    private static final String[] BP_KEYS = {"ships", "weapons", "fighters", "mods", "charMods"};

    /** Puts the record into this copy. Anything that can't be applied here goes to {@link #carried}. */
    private static String apply(JSONObject d) {
        carried = new JSONObject();
        JSONArray keptContacts = new JSONArray();
        int contacts = 0, ended = 0, learned = 0;
        // Contacts: ours, not the host's.
        Set<String> ours = new HashSet<String>();
        JSONArray list = d.optJSONArray("contacts");
        for (int i = 0; list != null && i < list.length(); i++) ours.add(list.optJSONObject(i).optString("id"));
        for (ContactIntel c : contacts()) {
            if (ours.contains(c.getPerson().getId())) continue;
            try {
                c.endImmediately();
                Global.getSector().getIntelManager().removeIntel(c);
                ended++;
            } catch (RuntimeException e) {
                log.warn("[MultiSector] couldn't end the host's contact " + c.getPerson().getNameString(), e);
            }
        }
        for (int i = 0; list != null && i < list.length(); i++) {
            JSONObject c = list.optJSONObject(i);
            try {
                if (restoreContact(c)) contacts++;
                else keptContacts.put(c);
            } catch (Exception e) {
                log.warn("[MultiSector] couldn't bring back contact " + c.optString("id"), e);
                keptContacts.put(c);
            }
        }
        // Blueprints: added, never taken away.
        JSONObject bp = d.optJSONObject("bp");
        JSONObject keptBp = new JSONObject();
        FactionAPI pf = Global.getSector().getPlayerFaction();
        for (String key : BP_KEYS) {
            JSONArray a = bp == null ? null : bp.optJSONArray(key);
            JSONArray kept = new JSONArray();
            for (int i = 0; a != null && i < a.length(); i++) {
                String id = a.optString(i);
                try {
                    if (!known(key, id)) {
                        kept.put(id);
                        continue;
                    }
                    if (has(pf, key, id)) continue;
                    learn(pf, key, id);
                    learned++;
                } catch (RuntimeException e) {
                    kept.put(id);
                }
            }
            if (kept.length() > 0) put(keptBp, key, kept);
        }
        // Storage is our character's (put back with the fleet). Only a character file from before 0.1.32 has
        // none: then it comes from this record, this once.
        int[] n = null;
        JSONObject keptSt = new JSONObject();
        if (!storageIsOurs()) {
            n = new int[2];
            keptSt = fillAll(d.optJSONObject("storage"), n);
            setCarriedStorage(keptSt);
            markStorageOurs();
        }
        if (keptContacts.length() > 0) put(carried, "contacts", keptContacts);
        if (keptBp.length() > 0) put(carried, "bp", keptBp);
        String r = contacts + " contact" + (contacts == 1 ? "" : "s") + ", " + learned + " blueprint"
                + (learned == 1 ? "" : "s") + " added";
        if (n != null) r += ", " + storageNote(n);
        String missions = MissionsKept.apply(d);
        if (!missions.isEmpty()) r += ", " + missions;
        if (ended > 0) r += " (the host's " + ended + " ended on your copy)";
        if (keptContacts.length() + keptBp.length() + keptSt.length() > 0) r += "; some kept for later (missing here)";
        return r;
    }

    private static String storageNote(int[] n) {
        String r = n[0] + " storage" + (n[0] == 1 ? "" : "s") + " filled";
        if (n[1] > 0) r += " (the host's things taken out of " + n[1] + " storage" + (n[1] == 1 ? "" : "s") + " on your copy)";
        return r;
    }

    /**
     * Every storage here that isn't a colony's: the host's things out, ours in.
     * n gets {filled, emptied}. Returns what can't be here, kept for later.
     */
    private static JSONObject fillAll(JSONObject st, int[] n) {
        JSONObject keptSt = new JSONObject();
        Map<String, SubmarketAPI> here = storages();
        for (Map.Entry<String, SubmarketAPI> e : here.entrySet()) {
            JSONObject mine = st == null ? null : st.optJSONObject(e.getKey());
            try {
                CargoAPI c = e.getValue().getCargo();
                boolean hostHad = !c.isEmpty()
                        || (c.getMothballedShips() != null && !c.getMothballedShips().getMembersListCopy().isEmpty());
                JSONObject left = fill(e.getValue(), mine);
                if (hostHad) n[1]++;
                if (left.length() > 0) put(keptSt, e.getKey(), left);
                if (mine != null && (has(mine, "cargo") || has(mine, "ships"))) n[0]++;
            } catch (Exception ex) {
                log.warn("[MultiSector] couldn't put back our storage at " + e.getKey(), ex);
                if (mine != null) put(keptSt, e.getKey(), mine);
            }
        }
        Iterator<?> it = st == null ? null : st.keys();
        while (it != null && it.hasNext()) {
            String id = (String) it.next();
            if (!here.containsKey(id)) put(keptSt, id, st.optJSONObject(id)); // that port isn't here
        }
        return keptSt;
    }

    // ================================================================ storage, kept with the character

    /**
     * Our character is being put into this copy: so is our storage, from the
     * character file, saved together with the fleet so the two always match.
     * Returns a summary.
     */
    public static String applyStorage(JSONObject st) {
        int[] n = new int[2];
        JSONObject kept = fillAll(st, n);
        setCarriedStorage(kept);
        markStorageOurs();
        String r = storageNote(n) + (kept.length() > 0 ? "; some kept for later (missing here)" : "");
        log.info("[MultiSector] put back our storage from our character: " + r);
        return r;
    }

    /**
     * Our storage for the character file, or null if the storage in this copy
     * isn't ours yet (the host's things are still in it).
     */
    public static JSONObject storageForExport() {
        if (!storageIsOurs()) return null;
        try {
            return storageNow(json(STORAGE_CARRIED_KEY));
        } catch (Exception e) {
            log.warn("[MultiSector] couldn't read our storage for the character file", e);
            return null;
        }
    }

    private static boolean storageIsOurs() {
        return Boolean.TRUE.equals(Global.getSector().getPersistentData().get(STORAGE_OURS_KEY));
    }

    private static void markStorageOurs() {
        Global.getSector().getPersistentData().put(STORAGE_OURS_KEY, Boolean.TRUE);
    }

    private static void setCarriedStorage(JSONObject kept) {
        if (kept == null || kept.length() == 0) Global.getSector().getPersistentData().remove(STORAGE_CARRIED_KEY);
        else Global.getSector().getPersistentData().put(STORAGE_CARRIED_KEY, kept.toString());
    }

    /**
     * Every storage in this world that isn't a player's colony's, by market id.
     * The whole sector, not just the economy: abandoned stations' markets aren't in it.
     */
    private static Map<String, SubmarketAPI> storages() {
        Map<String, SubmarketAPI> out = new TreeMap<String, SubmarketAPI>();
        for (LocationAPI loc : Global.getSector().getAllLocations()) {
            for (SectorEntityToken e : loc.getAllEntities()) {
                MarketAPI m = e.getMarket();
                if (m == null || out.containsKey(m.getId()) || colony(m)) continue;
                SubmarketAPI sm = m.getSubmarket(Submarkets.SUBMARKET_STORAGE);
                if (sm != null && sm.getCargo() != null) out.put(m.getId(), sm);
            }
        }
        return out;
    }

    /** A player's colony (ours, the host's, another friend's): its storage is ColonySync's business. */
    private static boolean colony(MarketAPI m) {
        if (m.isPlayerOwned() || Factions.PLAYER.equals(m.getFactionId())) return true;
        if (ColonySync.isPlayersFaction(m.getFactionId())) return true;
        String o = m.getMemoryWithoutUpdate().getString(ColonySync.OWNER);
        return o != null && !o.isEmpty();
    }

    /** This copy's storage as we left it: the host's things out, ours in. Returns what can't be here. */
    private static JSONObject fill(SubmarketAPI sm, JSONObject mine) throws Exception {
        CargoAPI c = sm.getCargo();
        JSONArray stacks = mine == null ? null : mine.optJSONArray("cargo");
        JSONArray ships = mine == null ? null : mine.optJSONArray("ships");
        // Our ships first: nothing is emptied if building one of them throws.
        List<FleetMemberAPI> built = new ArrayList<FleetMemberAPI>();
        JSONArray leftShips = new JSONArray();
        List<String> skipped = new ArrayList<String>();
        for (int i = 0; ships != null && i < ships.length(); i++) {
            JSONObject o = ships.getJSONObject(i);
            FleetMemberAPI f = ShipJson.buildShip(o, skipped);
            if (f == null) leftShips.put(o);
            else built.add(f);
        }
        c.clear();
        if (c.getMothballedShips() != null) c.getMothballedShips().clear();
        else if (!built.isEmpty()) c.initMothballedShips(Factions.PLAYER);
        for (FleetMemberAPI f : built) c.getMothballedShips().addFleetMember(f);
        JSONArray leftStacks = new JSONArray();
        for (int i = 0; stacks != null && i < stacks.length(); i++) {
            JSONObject o = stacks.getJSONObject(i);
            CargoAPI.CargoItemType t = MarketSync.type(o);
            if (t == null || !MarketSync.known(o, t)) leftStacks.put(o);
            else MarketSync.add(c, o);
        }
        if (mine != null && mine.optBoolean("unlocked") && sm.getPlugin() instanceof StoragePlugin) {
            ((StoragePlugin) sm.getPlugin()).setPlayerPaidToUnlock(true); // only ever opened, never closed
        }
        if (!skipped.isEmpty()) log.info("[MultiSector] storage at " + sm.getMarket().getName() + ": missing here: " + skipped);
        JSONObject left = new JSONObject();
        if (leftStacks.length() > 0) left.put("cargo", leftStacks);
        if (leftShips.length() > 0) left.put("ships", leftShips);
        return left;
    }

    private static boolean has(JSONObject o, String key) {
        JSONArray a = o.optJSONArray(key);
        return a != null && a.length() > 0;
    }

    /** True if it's in place now; false if it can't be here (its market is gone): kept for later. */
    private static boolean restoreContact(JSONObject c) throws Exception {
        String id = c.getString("id");
        MarketAPI market = Global.getSector().getEconomy().getMarket(c.optString("market", ""));
        if (market == null) return false;
        ContactIntel.ContactState state = ContactIntel.ContactState.valueOf(c.getString("state"));
        JSONObject pj = c.getJSONObject("person");
        for (ContactIntel have : contacts()) {
            if (!id.equals(have.getPerson().getId())) continue;
            // The host had them too: same person, our state and standing.
            if (state != ContactIntel.ContactState.POTENTIAL && have.getState() == ContactIntel.ContactState.POTENTIAL) {
                have.develop(null);
            }
            have.setState(state);
            have.getPerson().getRelToPlayer().setRel((float) pj.optDouble("rel", have.getPerson().getRelToPlayer().getRel()));
            return true;
        }
        PersonAPI p = Global.getSector().getImportantPeople().getPerson(id);
        if (p == null) {
            for (PersonAPI q : market.getPeopleCopy()) if (id.equals(q.getId())) p = q;
        }
        if (p == null) {
            p = Global.getFactory().createPerson();
            p.setId(id);
            FullName.Gender g = "FEMALE".equalsIgnoreCase(pj.optString("gender")) ? FullName.Gender.FEMALE
                    : "ANY".equalsIgnoreCase(pj.optString("gender")) ? FullName.Gender.ANY : FullName.Gender.MALE;
            p.setName(new FullName(pj.optString("first", ""), pj.optString("last", ""), g));
            p.setGender(g);
            if (!pj.optString("portrait", "").isEmpty()) p.setPortraitSprite(pj.optString("portrait"));
            String fac = pj.optString("faction", market.getFactionId());
            p.setFaction(Global.getSector().getFaction(fac) != null ? fac : market.getFactionId());
            if (!pj.optString("rank", "").isEmpty()) p.setRankId(pj.optString("rank"));
            if (!pj.optString("post", "").isEmpty()) p.setPostId(pj.optString("post"));
            if (!pj.optString("voice", "").isEmpty()) p.setVoice(pj.optString("voice"));
            try {
                p.setImportance(PersonImportance.valueOf(pj.optString("importance", "MEDIUM")));
            } catch (IllegalArgumentException e) {
                p.setImportance(PersonImportance.MEDIUM);
            }
            JSONArray tags = pj.optJSONArray("tags");
            for (int i = 0; tags != null && i < tags.length(); i++) p.addTag(tags.optString(i));
            if (pj.has("cw")) p.setContactWeight((float) pj.optDouble("cw"));
            Global.getSector().getImportantPeople().addPerson(p);
            market.addPerson(p);
        }
        p.getRelToPlayer().setRel((float) pj.optDouble("rel", p.getRelToPlayer().getRel()));
        ContactIntel ci = new ContactIntel(p, market);
        ci.develop(null); // comm directory, mission hub, at the market
        ci.setState(state);
        Global.getSector().getIntelManager().addIntel(ci, true);
        return true;
    }

    // ================================================================ friend: the record

    /** Our contacts and blueprints as they are now, plus what we're carrying. Sorted, so equal means unchanged. */
    private static JSONObject record() throws Exception {
        TreeMap<String, JSONObject> byId = new TreeMap<String, JSONObject>();
        for (ContactIntel c : contacts()) {
            ContactIntel.ContactState st = c.getState();
            if (st == ContactIntel.ContactState.LOST_CONTACT || st == ContactIntel.ContactState.LOST_CONTACT_DECIV) continue;
            PersonAPI p = c.getPerson();
            SectorEntityToken at = c.getMapLocation(null);
            MarketAPI market = at == null ? null : at.getMarket();
            if (market == null) market = p.getMarket();
            if (market == null) continue;
            JSONObject pj = new JSONObject();
            FullName n = p.getName();
            pj.put("first", n == null || n.getFirst() == null ? "" : n.getFirst());
            pj.put("last", n == null || n.getLast() == null ? "" : n.getLast());
            pj.put("gender", p.getGender() == null ? "ANY" : p.getGender().name());
            pj.put("portrait", p.getPortraitSprite() == null ? "" : p.getPortraitSprite());
            pj.put("faction", p.getFaction() == null ? "" : p.getFaction().getId());
            pj.put("rank", p.getRankId() == null ? "" : p.getRankId());
            pj.put("post", p.getPostId() == null ? "" : p.getPostId());
            pj.put("voice", p.getVoice() == null ? "" : p.getVoice());
            pj.put("importance", p.getImportance() == null ? "MEDIUM" : p.getImportance().name());
            pj.put("tags", sorted(p.getTags()));
            pj.put("cw", p.getContactWeight());
            pj.put("rel", Math.round(p.getRelToPlayer().getRel() * 1000f) / 1000.0);
            byId.put(p.getId(), new JSONObject().put("id", p.getId()).put("market", market.getId())
                    .put("state", st.name()).put("person", pj));
        }
        JSONArray carriedContacts = carried.optJSONArray("contacts");
        for (int i = 0; carriedContacts != null && i < carriedContacts.length(); i++) {
            JSONObject c = carriedContacts.optJSONObject(i);
            if (c != null && !byId.containsKey(c.optString("id"))) byId.put(c.optString("id"), c);
        }
        JSONArray contacts = new JSONArray();
        for (JSONObject c : byId.values()) contacts.put(c);

        FactionAPI pf = Global.getSector().getPlayerFaction();
        JSONObject bp = new JSONObject();
        JSONObject carriedBp = carried.optJSONObject("bp");
        for (String key : BP_KEYS) {
            TreeSet<String> ids = new TreeSet<String>(current(pf, key));
            JSONArray extra = carriedBp == null ? null : carriedBp.optJSONArray(key);
            for (int i = 0; extra != null && i < extra.length(); i++) ids.add(extra.optString(i));
            bp.put(key, new JSONArray(ids));
        }
        JSONObject out = new JSONObject().put("contacts", contacts).put("bp", bp);
        MissionsKept.record(out); // finished missions and production contracts
        return out;
    }

    /** Each storage's contents now, plus what we're carrying for ports or items that aren't here. Sorted. */
    private static JSONObject storageNow(JSONObject carriedSt) throws Exception {
        JSONObject storage = new JSONObject();
        Map<String, SubmarketAPI> here = storages();
        Set<String> ids = new TreeSet<String>(here.keySet());
        Iterator<?> ci = carriedSt == null ? null : carriedSt.keys();
        while (ci != null && ci.hasNext()) ids.add((String) ci.next());
        for (String id : ids) {
            SubmarketAPI sm = here.get(id);
            JSONObject extra = carriedSt == null ? null : carriedSt.optJSONObject(id);
            JSONArray cargo = new JSONArray(), ships = new JSONArray();
            boolean unlocked = false;
            if (sm != null) {
                CargoAPI c = sm.getCargo();
                cargo = MarketSync.stacks(c);
                if (c.getMothballedShips() != null) {
                    for (FleetMemberAPI f : c.getMothballedShips().getMembersListCopy()) ships.put(ShipJson.ship(f));
                }
                unlocked = sm.getPlugin() instanceof StoragePlugin && ((StoragePlugin) sm.getPlugin()).isPlayerPaidToUnlock();
            } else if (extra != null) {
                unlocked = extra.optBoolean("unlocked");
            }
            JSONArray ec = extra == null ? null : extra.optJSONArray("cargo");
            for (int i = 0; ec != null && i < ec.length(); i++) cargo.put(ec.get(i));
            JSONArray es = extra == null ? null : extra.optJSONArray("ships");
            for (int i = 0; es != null && i < es.length(); i++) ships.put(es.get(i));
            if (cargo.length() == 0 && ships.length() == 0 && !unlocked) continue;
            JSONObject one = new JSONObject();
            if (cargo.length() > 0) one.put("cargo", cargo);
            if (ships.length() > 0) one.put("ships", ships);
            if (unlocked) one.put("unlocked", true);
            storage.put(id, one);
        }
        return storage;
    }

    private static List<ContactIntel> contacts() {
        List<ContactIntel> out = new ArrayList<ContactIntel>();
        for (IntelInfoPlugin i : Global.getSector().getIntelManager().getIntel(ContactIntel.class)) {
            // The game's own contacts only: another mod's kind can't be rebuilt from this.
            if (i.getClass() == ContactIntel.class && !i.isEnded() && ((ContactIntel) i).getPerson() != null) {
                out.add((ContactIntel) i);
            }
        }
        return out;
    }

    private static Collection<String> current(FactionAPI pf, String key) {
        if ("ships".equals(key)) return pf.getKnownShips();
        if ("weapons".equals(key)) return pf.getKnownWeapons();
        if ("fighters".equals(key)) return pf.getKnownFighters();
        if ("mods".equals(key)) return pf.getKnownHullMods();
        return Global.getSector().getCharacterData().getHullMods();
    }

    private static boolean has(FactionAPI pf, String key, String id) {
        if ("ships".equals(key)) return pf.knowsShip(id);
        if ("weapons".equals(key)) return pf.knowsWeapon(id);
        if ("fighters".equals(key)) return pf.knowsFighter(id);
        if ("mods".equals(key)) return pf.knowsHullMod(id);
        return Global.getSector().getCharacterData().knowsHullMod(id);
    }

    private static void learn(FactionAPI pf, String key, String id) {
        if ("ships".equals(key)) pf.addKnownShip(id, false);
        else if ("weapons".equals(key)) pf.addKnownWeapon(id, false);
        else if ("fighters".equals(key)) pf.addKnownFighter(id, false);
        else if ("mods".equals(key)) pf.addKnownHullMod(id);
        else Global.getSector().getCharacterData().addHullMod(id);
    }

    /** This game has it (a ship, weapon, wing or hullmod from a mod it doesn't run doesn't). */
    private static boolean known(String key, String id) {
        if (id == null || id.isEmpty()) return false;
        if ("ships".equals(key)) {
            try {
                return Global.getSettings().getHullSpec(id) != null;
            } catch (Throwable t) {
                return false;
            }
        }
        if ("weapons".equals(key)) return ShipJson.exists("weapon", id);
        if ("fighters".equals(key)) return ShipJson.exists("wing", id);
        return ShipJson.exists("hullmod", id);
    }

    // ================================================================ helpers

    private static JSONArray sorted(Collection<String> c) {
        return new JSONArray(new TreeSet<String>(c == null ? new HashSet<String>() : c));
    }

    private static void put(JSONObject o, String k, Object v) {
        try {
            o.put(k, v);
        } catch (Exception ignored) {
            // a string key can't fail
        }
    }

    private static JSONObject json(String key) {
        try {
            Object o = Global.getSector().getPersistentData().get(key);
            return o instanceof String ? new JSONObject((String) o) : new JSONObject();
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    /** Every player's records, or null if they're stored but can't be read (never treated as none). */
    /** Host: the contacts and blueprints record it keeps for this player, or null. */
    static JSONObject recordOf(String name) {
        JSONObject all = storeOrNull();
        JSONObject had = all == null || name == null ? null : all.optJSONObject(name.trim());
        if (had == null) return null;
        try {
            Object d = had.opt("d");
            return d instanceof JSONObject ? (JSONObject) d : d == null ? null : new JSONObject(d.toString());
        } catch (Exception e) {
            return null;
        }
    }

    private static JSONObject storeOrNull() {
        Object o = Global.getSector().getPersistentData().get(STORE_KEY);
        if (o == null) return new JSONObject();
        try {
            return new JSONObject((String) o);
        } catch (Exception e) {
            return null;
        }
    }

    /** FNV-1a, 64 bits, over the text's characters: catches a record changed or cut short on the way. */
    static String sum(String text) {
        long h = 0xcbf29ce484222325L;
        for (int i = 0; i < text.length(); i++) {
            h ^= text.charAt(i);
            h *= 0x100000001b3L;
        }
        return Long.toHexString(h);
    }

    /** A save is loading: everything is read again from it. */
    static void forget() {
        ready = false;
        blocked = false;
        startedEmpty = false;
        myName = null;
        seq = 0;
        lastSent = "";
        lastSum = "";
        acked = true;
        nextCheck = 0;
        carried = new JSONObject();
        backupDirty = false;
        backupMerged = false;
    }
}
