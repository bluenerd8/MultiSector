package multisector.launcher;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * A friend's characters (saves/common/multisector_world_&lt;seed&gt;.json.data,
 * written by the game) backed up before each join, the last 5 of each, in
 * saves/common/multisector_backups. Restoring one puts it back as the
 * character the game brings in next time (the current one is backed up first).
 */
final class CharacterBackups {

    static final int KEEP = 5;
    private static final String PREFIX = "multisector_world_";
    private static final String SUFFIX = ".json.data";

    private CharacterBackups() {
    }

    static final class Backup {
        final File file;
        final String world;
        final long at;
        final String summary;

        Backup(File file, String world, long at, String summary) {
            this.file = file;
            this.world = world;
            this.at = at;
            this.summary = summary;
        }

        @Override
        public String toString() {
            return new SimpleDateFormat("d MMM HH:mm", Locale.ROOT).format(new Date(at)) + "  -  " + summary;
        }
    }

    private static File dir(GameInstall game) {
        return new File(game.common, "multisector_backups");
    }

    /** Backs up every world character that changed since its newest backup. Returns how many were backed up. */
    static int backupAll(GameInstall game) {
        File[] files = game.common.listFiles();
        if (files == null) return 0;
        int n = 0;
        for (File f : files) {
            if (!f.isFile() || !f.getName().startsWith(PREFIX) || !f.getName().endsWith(SUFFIX)) continue;
            try {
                if (backup(game, f)) n++;
            } catch (IOException ignored) {
                // a backup that couldn't be written: the original is still there
            }
        }
        return n;
    }

    private static boolean backup(GameInstall game, File f) throws IOException {
        String world = f.getName().substring(0, f.getName().length() - SUFFIX.length());
        List<Backup> have = list(game, world);
        byte[] now = Files.readAllBytes(f.toPath());
        if (!have.isEmpty() && Arrays.equals(now, Files.readAllBytes(have.get(0).file.toPath()))) return false;
        File d = dir(game);
        if (!d.isDirectory() && !d.mkdirs()) throw new IOException("can't create " + d);
        File to = new File(d, world + "@" + System.currentTimeMillis() + SUFFIX);
        Files.write(to.toPath(), now);
        List<Backup> all = list(game, world);
        for (int i = KEEP; i < all.size(); i++) all.get(i).file.delete();
        return true;
    }

    /** That world's backups (null: every world's), newest first. */
    static List<Backup> list(GameInstall game, String world) {
        List<Backup> out = new ArrayList<Backup>();
        File[] files = dir(game).listFiles();
        if (files == null) return out;
        for (File f : files) {
            String name = f.getName();
            int at = name.lastIndexOf('@');
            if (at < 0 || !name.endsWith(SUFFIX)) continue;
            String w = name.substring(0, at);
            if (world != null && !world.equals(w)) continue;
            long when;
            try {
                when = Long.parseLong(name.substring(at + 1, name.length() - SUFFIX.length()));
            } catch (NumberFormatException e) {
                continue;
            }
            out.add(new Backup(f, w, when, summary(f)));
        }
        out.sort(Comparator.comparingLong((Backup b) -> b.at).reversed());
        return out;
    }

    /** Puts that backup back as its world's character, backing up the current one first. */
    static void restore(GameInstall game, Backup b) throws IOException {
        File current = new File(game.common, b.world + SUFFIX);
        if (current.isFile()) backup(game, current);
        Files.copy(b.file.toPath(), current.toPath(), StandardCopyOption.REPLACE_EXISTING);
    }

    /** "Febs, level 3, 4 ships, 75,000 credits". */
    private static String summary(File f) {
        try {
            org.json.JSONObject j = new org.json.JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
            org.json.JSONObject ch = j.optJSONObject("character");
            org.json.JSONArray fleet = j.optJSONArray("fleet");
            int ships = fleet == null ? 0 : fleet.length();
            String name = ch == null ? "character" : (ch.optString("first", "") + " " + ch.optString("last", "")).trim();
            return (name.isEmpty() ? "character" : name) + ", level " + (ch == null ? 1 : ch.optInt("level", 1)) + ", "
                    + ships + (ships == 1 ? " ship" : " ships")
                    + String.format(Locale.ROOT, ", %,d credits", j.optLong("credits", 0));
        } catch (Exception e) {
            return "character";
        }
    }
}
