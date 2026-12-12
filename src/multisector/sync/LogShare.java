package multisector.sync;

import com.fs.starfarer.api.Global;
import multisector.net.Session;
import multisector.ui.MultiSectorConfig;
import org.apache.log4j.AppenderSkeleton;
import org.apache.log4j.Level;
import org.apache.log4j.Logger;
import org.apache.log4j.spi.LoggingEvent;
import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A friend's log lines go to the host, so bugs can be found without asking for their starsector.log
 * ({@code shareLogWithHost}).
 * <ul>
 *   <li><b>Captured</b> on every game: every MultiSector line, and warnings and errors from anything
 *   (other mods, the game), with the first lines of their stack traces.</li>
 *   <li><b>Friend:</b> sent to the host every few seconds while connected. Lines not sent yet are kept on
 *   this PC ({@code multisector_mylog}, at once for an error), so after a crash or an offline stretch they
 *   go to the host on the next join.</li>
 *   <li><b>Host:</b> written to {@code saves/common/multisector_log_<player>.data}, one file per friend,
 *   newest at the end, kept to the last ~2 MB.</li>
 * </ul>
 */
public final class LogShare {

    private static final Logger log = Global.getLogger(LogShare.class);
    private static final String MINE = "multisector_mylog";
    private static final String HOSTS_PREFIX = "multisector_log_";
    private static final int QUEUE_MAX = 6000;
    private static final int KEEP_LOCAL = 3000;
    private static final int HOST_FILE_MAX = 2_000_000;
    private static final int CHUNK_LINES = 300;
    private static final int CHUNK_CHARS = 60_000;
    private static final long SEND_NANOS = 5_000_000_000L;
    private static final long KEEP_NANOS = 60_000_000_000L;
    private static final long WRITE_NANOS = 30_000_000_000L;

    /** Lines not yet sent to the host. */
    private static final ConcurrentLinkedQueue<String> pending = new ConcurrentLinkedQueue<String>();
    private static final AtomicInteger pendingCount = new AtomicInteger();
    /** The last session's lines from this PC, read at start: sent first on the next connection. */
    private static List<String> previous = new ArrayList<String>();
    private static boolean installed;
    private static boolean told;
    private static Session.State lastState;
    private static long nextSend, nextKeep, nextWrite;
    private static volatile boolean pendingChanged;

    /** Host: each friend's file, as written so far, and what came since. */
    private static final Map<String, StringBuilder> files = new HashMap<String, StringBuilder>();
    private static final Map<String, Boolean> dirty = new HashMap<String, Boolean>();

    private LogShare() {
    }

    /** At game start: catch log lines from here on, and pick up what the last session left on this PC. */
    public static void install() {
        if (installed) return;
        installed = true;
        try {
            String old = Global.getSettings().readTextFileFromCommon(MINE);
            if (old != null && !old.isEmpty()) {
                for (String l : old.split("\n")) if (!l.isEmpty()) previous.add(l);
            }
            // Not sent last time (a crash, or played offline): first in line, and kept until they're sent.
            if (!previous.isEmpty()) {
                queue("==== not sent from an earlier session on this PC (" + previous.size() + " lines) ====");
                for (String l : previous) if (!l.startsWith("==== not sent") && !l.startsWith("==== end of")) queue(l);
                queue("==== end of the earlier session's lines ====");
            }
        } catch (Throwable ignored) {
            // nothing kept yet
        }
        try {
            Logger.getRootLogger().addAppender(new Catcher());
            log.info("[MultiSector] log sharing ready (" + previous.size() + " unsent lines from an earlier session on this PC)");
            previous = null;
        } catch (Throwable t) {
            log.warn("[MultiSector] couldn't catch log lines to share: " + t);
        }
    }

    /** Every frame on the campaign map. */
    static void frame(Session s) {
        long now = System.nanoTime();
        Session.State st = s.getState();
        if (st != lastState) {
            if (lastState == Session.State.CONNECTED) keepLocal(); // leaving: the latest lines stay on this PC
            if (lastState == Session.State.HOSTING) writeFiles();
            lastState = st;
            told = false;
        }
        if (st == Session.State.HOSTING) {
            // The host has its own starsector.log: nothing of ours to send or keep.
            if (!pending.isEmpty()) {
                pending.clear();
                pendingCount.set(0);
            }
        } else if (now - nextKeep > 0) {
            nextKeep = now + KEEP_NANOS;
            keepLocal();
        }
        if (st == Session.State.CONNECTED && MultiSectorConfig.isShareLogWithHost() && s.getMyId() >= 0) {
            if (!told) {
                told = true;
                s.notice("Your MultiSector log lines go to the host, to help find bugs (shareLogWithHost in multisector.json).");
            }
            if (now - nextSend > 0) {
                nextSend = now + SEND_NANOS;
                send(s);
            }
        }
        if (st == Session.State.HOSTING && now - nextWrite > 0) {
            nextWrite = now + WRITE_NANOS;
            writeFiles();
        }
    }

    private static void send(Session s) {
        try {
            for (int n = 0; n < 4 && !pending.isEmpty(); n++) {
                JSONArray a = new JSONArray();
                int chars = 0;
                String l;
                while (a.length() < CHUNK_LINES && chars < CHUNK_CHARS && (l = pending.poll()) != null) {
                    pendingCount.decrementAndGet();
                    chars += l.length();
                    a.put(l);
                }
                if (a.length() > 0) s.sendSocialTo(Session.hostId(), new JSONObject().put("k", "log").put("l", a).toString());
            }
            pendingChanged = true;
            keepLocal(); // what's on this PC is only what the host hasn't had
        } catch (Exception e) {
            // a line too odd for JSON: drop it, the rest go next time
        }
    }

    /** Host: lines from a friend. */
    static void received(Session s, Session.PlayerMessage m, JSONObject j) {
        if (s.getState() != Session.State.HOSTING) return;
        JSONArray a = j.optJSONArray("l");
        if (a == null || a.length() == 0) return;
        String who = m.fromName == null || m.fromName.isEmpty() ? "player" + m.from : m.fromName;
        StringBuilder b = fileOf(who);
        for (int i = 0; i < a.length(); i++) b.append(a.optString(i)).append('\n');
        dirty.put(who, Boolean.TRUE);
    }

    private static StringBuilder fileOf(String who) {
        StringBuilder b = files.get(who);
        if (b != null) return b;
        b = new StringBuilder();
        try {
            String old = Global.getSettings().readTextFileFromCommon(fileName(who));
            if (old != null) b.append(old);
        } catch (Throwable ignored) {
            // a new file
        }
        b.append("==== ").append(stamp("yyyy-MM-dd HH:mm:ss")).append(": ").append(who)
                .append(" connected (host's clock) ====\n");
        files.put(who, b);
        return b;
    }

    private static void writeFiles() {
        for (Map.Entry<String, Boolean> e : dirty.entrySet()) {
            if (!e.getValue()) continue;
            StringBuilder b = files.get(e.getKey());
            if (b == null) continue;
            if (b.length() > HOST_FILE_MAX) {
                int cut = b.indexOf("\n", b.length() - HOST_FILE_MAX);
                b.delete(0, cut < 0 ? b.length() - HOST_FILE_MAX : cut + 1);
            }
            try {
                Global.getSettings().writeTextFileToCommon(fileName(e.getKey()), b.toString());
                e.setValue(Boolean.FALSE);
            } catch (Throwable t) {
                log.warn("[MultiSector] couldn't write " + e.getKey() + "'s log: " + t);
            }
        }
    }

    private static String fileName(String who) {
        return HOSTS_PREFIX + who.replaceAll("[^A-Za-z0-9_-]", "_");
    }

    private static synchronized void keepLocal() {
        if (!pendingChanged) return;
        pendingChanged = false;
        StringBuilder b = new StringBuilder();
        int skip = Math.max(0, pendingCount.get() - KEEP_LOCAL);
        for (String l : pending) {
            if (skip-- > 0) continue;
            b.append(l).append('\n');
        }
        try {
            Global.getSettings().writeTextFileToCommon(MINE, b.toString());
        } catch (Throwable ignored) {
            // tried again in a minute
        }
    }

    private static void queue(String l) {
        pending.add(l);
        if (pendingCount.incrementAndGet() > QUEUE_MAX && pending.poll() != null) pendingCount.decrementAndGet();
        pendingChanged = true;
    }

    private static String stamp(String f) {
        return new SimpleDateFormat(f).format(new Date());
    }

    /** Takes log lines as they're written, from any thread. */
    private static final class Catcher extends AppenderSkeleton {
        @Override
        protected void append(LoggingEvent e) {
            try {
                String name = e.getLoggerName();
                boolean ours = name != null && name.startsWith("multisector");
                if (!ours && !e.getLevel().isGreaterOrEqual(Level.WARN)) return;
                if (name != null && name.equals(LogShare.class.getName())) return;
                StringBuilder b = new StringBuilder();
                b.append(new SimpleDateFormat("HH:mm:ss").format(new Date(e.timeStamp))).append(' ')
                        .append(e.getLevel()).append(' ');
                String shortName = name == null ? "" : name.substring(name.lastIndexOf('.') + 1);
                b.append(shortName).append(" - ").append(e.getRenderedMessage());
                String[] trace = e.getThrowableStrRep();
                if (trace != null) {
                    for (int i = 0; i < trace.length && i < 15; i++) b.append("\n    ").append(trace[i]);
                }
                for (String l : b.toString().split("\n")) queue(l);
                // An error may be the game going down: keep it on this PC now, there may be no next frame.
                if (e.getLevel().isGreaterOrEqual(Level.ERROR)) keepLocal();
            } catch (Throwable ignored) {
                // never let logging break the game
            }
        }

        @Override
        public boolean requiresLayout() {
            return false;
        }

        @Override
        public void close() {
        }
    }
}
