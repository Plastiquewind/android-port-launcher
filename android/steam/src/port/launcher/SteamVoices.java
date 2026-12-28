package port.launcher;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** The voices a player can choose beside those of the game itself (app.steam.voices). Each pack is a folder of its own in
 *  the game that holds nothing else, so it comes and goes as a whole, by one rename, and no other file is touched. */
final class SteamVoices {
    /** Beside the game's folder: "&lt;game&gt;.voices" is the target of a Download of packs for a game that is there
     *  already, and what is deleted waits in "&lt;game&gt;.voices.old". */
    private static final String ADDED = ".voices", OLD = ".voices.old";

    static final class Pack {
        /** The value of the option that means this language. */
        final String id;
        final Object title;
        final List<Integer> depots = new ArrayList<>();
        /** Its folder in the game, with a slash at the end. */
        final String path;
        /** Bytes on the device, about: shown before Steam is asked. */
        final long size;

        Pack(String id, Object title, String path, long size, int... depots) {
            this.id = id;
            this.title = title;
            this.path = path;
            this.size = size;
            for (int depot : depots) this.depots.add(depot);
        }
    }

    final Object base, note;   /* the title of the game's own voices, and a line about the choice */
    final String option;
    final List<Pack> packs = new ArrayList<>();

    SteamVoices(Object base, Object note, String option) {
        this.base = base;
        this.note = note;
        this.option = option;
    }

    private SteamVoices(JSONObject json) {
        this(json.opt("base"), json.opt("note"), json.optString("option", ""));
        JSONArray all = json.optJSONArray("packs");
        if (all != null) for (int i = 0; i < all.length(); ++i) {
            JSONObject one = all.optJSONObject(i);
            JSONArray of = one.optJSONArray("depots");
            int[] depots = new int[of.length()];
            for (int n = 0; n < depots.length; ++n) depots[n] = of.optInt(n);
            packs.add(new Pack(one.optString("id"), one.opt("title"), one.optString("path"), one.optLong("size"), depots));
        }
    }

    /** Those of a part of the game; null when it has none to choose from. */
    static SteamVoices of(JSONObject steam, String distribution, String part) {
        JSONObject json = steam == null ? null : steam.optJSONObject("voices");
        if (json == null) return null;
        String of = json.optString("part");
        return of.equals(part) || of.equals(distribution + "/" + part) ? new SteamVoices(json) : null;
    }

    /** The packs with these ids, in their own order. */
    List<Pack> pick(Collection<String> ids) {
        List<Pack> picked = new ArrayList<>();
        for (Pack p : packs) if (ids.contains(p.id)) picked.add(p);
        return picked;
    }

    List<Pack> there(File game) {
        List<Pack> there = new ArrayList<>();
        for (Pack p : packs) if (there(game, p)) there.add(p);
        return there;
    }

    static boolean there(File game, Pack pack) {
        File folder = Install.child(game, pack.path);
        String[] inside = folder == null ? null : folder.list();
        return inside != null && inside.length > 0;
    }

    static Set<String> ids(Collection<Pack> packs) {
        Set<String> ids = new LinkedHashSet<>();
        for (Pack p : packs) ids.add(p.id);
        return ids;
    }

    /** What to ask Steam for: each depot with the folders wanted from it, null for all that the game needs. */
    static Map<Integer, List<String>> depots(List<Integer> game, List<Pack> packs) {
        Map<Integer, List<String>> all = new LinkedHashMap<>();
        for (int depot : game) all.put(depot, null);
        for (Pack p : packs) for (int depot : p.depots) {
            if (!all.containsKey(depot)) all.put(depot, new ArrayList<>());
            if (all.get(depot) != null) all.get(depot).add(p.path);
        }
        return all;
    }

    static File target(File game) { return new File(game.getPath() + ADDED); }
    static File game(File target) {
        String path = target.getPath();
        return new File(path.endsWith(ADDED) ? path.substring(0, path.length() - ADDED.length()) : path);
    }

    static long size(File game, Collection<Pack> packs) {
        long sum = 0;
        for (Pack p : packs) {
            File folder = Install.child(game, p.path);
            if (folder != null) sum += Download.size(folder);
        }
        return sum;
    }

    /** Install.child with every name as it stands on the disk. Android 13's media database refuses to rename a folder by a
     *  path in another case ("Operation not permitted"), although the file system opens it by any. */
    static File onDisk(File root, String path) {
        File at = root;
        for (String part : path.split("/")) {
            String found = name(at, part);
            if (found == null) return null;
            at = new File(at, found);
        }
        return at;
    }

    private static String name(File folder, String part) {
        String[] names = folder.list();
        String found = null;
        if (names != null) for (String name : names)
            if (name.equals(part) || found == null && name.equalsIgnoreCase(part)) found = name;
        return found;
    }

    /** The same for the path of a folder that is there. What lies above the app's reach cannot be listed and stays as it is. */
    static File spelled(File folder) {
        File parent = folder.getParentFile();
        if (parent == null) return folder;
        parent = spelled(parent);
        String found = name(parent, folder.getName());
        return new File(parent, found != null ? found : folder.getName());
    }

    /** Moves finished packs into the game. One that has come there in another way meanwhile stays as it is. After a process
     *  that ended on the way, the packs that are there already are not asked for again. */
    static void place(File files, File game, List<Pack> packs) throws IOException {
        if (!game.isDirectory()) throw new Failure(Failure.READ_ONLY, game.getPath());   /* never the beginning of a new one */
        files = spelled(files);
        game = spelled(game);
        for (Pack p : packs) {
            if (there(game, p)) continue;
            File from = onDisk(files, p.path);
            if (from == null) throw new Failure(Failure.NOT_FOUND, p.path);
            String[] names = p.path.split("/");
            File at = game;
            for (int i = 0; i < names.length - 1; ++i) {
                File next = onDisk(at, names[i]);
                at = next != null ? next : new File(at, names[i]);
            }
            if (!at.isDirectory() && !at.mkdirs()) throw new Failure(Failure.READ_ONLY, at.getPath());
            File empty = onDisk(at, names[names.length - 1]);
            if (empty != null && !(empty.isDirectory() && empty.delete())) throw new Failure(Failure.READ_ONLY, empty.getPath());   /* not a pack: the player's */
            if (!from.renameTo(new File(at, from.getName()))) throw new Failure(Failure.READ_ONLY, at.getPath());
        }
    }

    /** Deletes packs from the game. They leave it whole first, so that an app that ends meanwhile leaves no half of one. */
    static synchronized void remove(File game, List<Pack> packs) throws IOException {   /* not while an earlier rest is tidied up */
        if (!game.isDirectory()) return;
        game = spelled(game);
        File old = new File(game.getPath() + OLD);
        try {
            for (Pack p : packs) {
                File folder = onDisk(game, p.path);
                if (folder == null || !folder.isDirectory()) continue;
                if (!old.isDirectory() && !old.mkdirs()) throw new Failure(Failure.READ_ONLY, old.getPath());
                File out;
                int n = 0;
                do out = new File(old, String.valueOf(n++)); while (out.exists());
                if (!folder.renameTo(out)) throw new Failure(Failure.READ_ONLY, folder.getPath());
            }
        } finally { tidy(game); }
    }

    static boolean untidy(File game) { return new File(game.getPath() + OLD).isDirectory(); }
    static synchronized void tidy(File game) { if (untidy(game)) Install.delete(new File(game.getPath() + OLD)); }

    /** Only deleting, for which Steam is not needed. */
    static final class Removal extends Work.Job {
        private final List<Pack> packs;
        Removal(String title, File game, List<Pack> packs) { super(title, game); this.packs = packs; }
        @Override void work() throws Exception { remove(target, packs); }
    }
}
