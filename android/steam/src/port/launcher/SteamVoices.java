package port.launcher;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** The voices a player can choose beside those of the game itself (app.steam.voices), or its add-ons and languages
 *  (app.steam.extras). Each pack is a folder of its own in the game that holds nothing else, so it comes and goes as a whole,
 *  by one rename, and no other file is touched. An add-on's folder may also hold what the player made there, such as saved
 *  games (Pack.keep): that stays when the add-on goes, and when it comes back. */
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
        /** Of app.steam.extras: something to play, not a language. */
        boolean addon;
        /** All of its depots is put below path, where Steam has it beside the game's own files. */
        boolean moved;
        /** What must be there for the pack to count as there; empty: anything in its folder. */
        final List<String> required = new ArrayList<>();
        /** The player's own files in its folder. */
        final List<Glob> keep = new ArrayList<>();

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
    /** app.steam.extras: the button's words, and the bytes of the game without any pack. */
    boolean extras;
    Object button;
    long size;
    /** The game's own file that names its language, and the key in it; null: it is always the base. */
    String ownFile, ownKey;
    /** Its values, each with the id of the pack that means the same language. */
    final Map<String, String> ownValues = new HashMap<>();
    final List<Pack> packs = new ArrayList<>();

    SteamVoices(Object base, Object note, String option) {
        this.base = base;
        this.note = note;
        this.option = option;
    }

    private SteamVoices(JSONObject json) {
        this(json.opt("base"), json.opt("note"), json.optString("option", ""));
        button = json.opt("button");
        size = json.optLong("size");
        JSONObject own = json.optJSONObject("own"), values = own == null ? null : own.optJSONObject("values");
        if (values != null) {
            ownFile = own.optString("file");
            ownKey = own.optString("key");
            for (Iterator<String> i = values.keys(); i.hasNext(); ) { String value = i.next(); ownValues.put(value, values.optString(value)); }
        }
        JSONArray all = json.optJSONArray("packs");
        if (all != null) for (int i = 0; i < all.length(); ++i) {
            JSONObject one = all.optJSONObject(i);
            JSONArray of = one.optJSONArray("depots");
            int[] depots = new int[of.length()];
            for (int n = 0; n < depots.length; ++n) depots[n] = of.optInt(n);
            Pack pack = new Pack(one.optString("id"), one.opt("title"), one.optString("path"), one.optLong("size"), depots);
            pack.addon = one.optBoolean("addon");
            pack.moved = one.optBoolean("moved");
            JSONArray required = one.optJSONArray("required"), keep = one.optJSONArray("keep");
            if (required != null) for (int n = 0; n < required.length(); ++n) pack.required.add(required.optString(n));
            if (keep != null) for (int n = 0; n < keep.length(); ++n) pack.keep.add(new Glob(keep.optString(n)));
            packs.add(pack);
        }
    }

    /** Those of a part of the game; null when it has none to choose from. */
    static SteamVoices of(JSONObject steam, String distribution, String part) {
        JSONObject voices = steam == null ? null : steam.optJSONObject("voices"), json = voices != null || steam == null ? voices : steam.optJSONObject("extras");
        if (json == null) return null;
        String of = json.optString("part");
        if (!of.equals(part) && !of.equals(distribution + "/" + part)) return null;
        SteamVoices found = new SteamVoices(json);
        found.extras = voices == null;
        return found;
    }

    /** The packs with these ids, in their own order. */
    List<Pack> pick(Collection<String> ids) {
        List<Pack> picked = new ArrayList<>();
        for (Pack p : packs) if (ids.contains(p.id)) picked.add(p);
        return picked;
    }

    /** The language of the game's own files when that is not the base, as in a copy of a PC game in that language: a pack's
     *  id. Packs of other languages would only cover a part of it. */
    String own(File game) {
        File file = ownFile == null || game == null ? null : Install.child(game, ownFile);
        if (file == null || !file.isFile() || file.length() > 1 << 16) return null;
        try {
            String text = new String(Files.readAllBytes(file.toPath()), StandardCharsets.ISO_8859_1).replace("\0", "");   /* UTF-16 too */
            for (String line : text.split("[\r\n]+"))
                if (line.regionMatches(true, 0, ownKey + "=", 0, ownKey.length() + 1)) return ownValues.get(line.substring(ownKey.length() + 1).trim());
        } catch (IOException unreadable) { /* then it is taken for the base */ }
        return null;
    }

    List<Pack> there(File game) {
        List<Pack> there = new ArrayList<>();
        for (Pack p : packs) if (there(game, p)) there.add(p);
        return there;
    }

    static boolean there(File game, Pack pack) {
        for (String path : pack.required) if (!has(game, path)) return false;
        return !pack.required.isEmpty() || has(game, pack.path);
    }

    private static boolean has(File game, String path) {
        if (!path.endsWith("/")) { File file = Install.child(game, path); return file != null && file.isFile(); }
        File folder = Install.child(game, path);
        String[] inside = folder == null ? null : folder.list();
        return inside != null && inside.length > 0;
    }

    /** The app whose licence covers a depot: an add-on has one of its own (app.steam.licences). */
    static int licence(JSONObject steam, int depot) {
        JSONObject all = steam.optJSONObject("licences");
        if (all != null) for (Iterator<String> i = all.keys(); i.hasNext(); ) {
            String app = i.next();
            JSONArray of = all.optJSONArray(app);
            for (int n = 0; of != null && n < of.length(); ++n) if (of.optInt(n) == depot) return Integer.parseInt(app);
        }
        return steam.optInt("appId");
    }

    /** Whether the account has what the pack needs at least: a depot. has: SteamSession.licences; null: not known. */
    static Boolean licensed(JSONObject steam, Pack pack, Map<Integer, Boolean> has) {
        Boolean licensed = false;
        for (int depot : pack.depots) {
            Boolean one = has.get(licence(steam, depot));
            if (Boolean.TRUE.equals(one)) return true;
            if (one == null) licensed = null;
        }
        return licensed;
    }

    /** Every app whose licence counts. */
    static Set<Integer> licences(JSONObject steam) {
        Set<Integer> apps = new LinkedHashSet<>();
        apps.add(steam.optInt("appId"));
        JSONObject all = steam.optJSONObject("licences");
        if (all != null) for (Iterator<String> i = all.keys(); i.hasNext(); ) apps.add(Integer.parseInt(i.next()));
        return apps;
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
            if (all.get(depot) != null && !p.moved) all.get(depot).add(p.path);
        }
        return all;
    }

    /** The depots whose files all go into a folder of their own, with that folder. */
    static Map<Integer, String> moved(List<Pack> packs) {
        Map<Integer, String> moved = new HashMap<>();
        for (Pack p : packs) if (p.moved) for (int depot : p.depots) moved.put(depot, p.path);
        return moved;
    }

    /** What the finished packs must hold beside a file in each folder that depots() names. */
    static List<String> musts(List<Pack> packs) {
        List<String> musts = new ArrayList<>();
        for (Pack p : packs) {
            musts.addAll(p.required);
            if (p.moved) musts.add(p.path);
        }
        return musts;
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
            if (folder != null) sum += Download.size(folder) - (p.keep.isEmpty() ? 0 : kept(folder, p.path, p));
        }
        return sum;
    }

    /** Bytes of the player's own files below a pack's folder; path: that folder in the game. */
    private static long kept(File folder, String path, Pack p) {
        long sum = 0;
        File[] inside = folder.listFiles();
        if (inside != null) for (File f : inside)
            if (f.isDirectory()) sum += kept(f, path + f.getName() + "/", p);
            else if (keeps(p, path + f.getName())) sum += f.length();
        return sum;
    }

    private static boolean keeps(Pack p, String path) { return !p.keep.isEmpty() && Install.wanted(path, p.keep); }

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
            if (!p.required.isEmpty()) { join(files, game, p); continue; }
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

    /** Moves an add-on into a folder that may hold files of the player's already. What it requires comes last, and of that
     *  what is missing, so that it counts as there only when all of it is. */
    private static void join(File files, File game, Pack p) throws IOException {
        List<String> last = new ArrayList<>();
        for (String path : p.required) if (has(game, path)) last.add(path);
        for (String path : p.required) if (!has(game, path)) last.add(path);
        join(onDisk(files, p.path), made(game, p.path), p.path, p, last);
        for (String path : last) {
            File from = onDisk(files, path);
            if (from == null) continue;   /* an earlier try got that far */
            int slash = path.lastIndexOf('/', path.length() - 2);
            File to = made(game, path.substring(0, slash + 1)), there = onDisk(to, from.getName());
            if (from.isDirectory() && there != null) join(from, there, path, p, Collections.<String>emptyList());
            else put(from, to, there, path, p);
        }
    }

    /** All below one folder except what is in later. */
    private static void join(File from, File to, String path, Pack p, List<String> later) throws IOException {
        File[] inside = from.listFiles();
        if (inside == null) throw new Failure(Failure.READ_ONLY, from.getPath());
        for (File f : inside) {
            String name = path + f.getName();
            boolean waits = false, above = false;
            for (String l : later) {
                String lower = Download.lower(l), mine = Download.lower(name);
                waits |= lower.equals(mine) || lower.equals(mine + "/");
                above |= lower.length() > mine.length() + 1 && lower.startsWith(mine + "/");
            }
            if (waits) continue;
            File there = onDisk(to, f.getName());
            if (f.isDirectory() && (above || there != null)) join(f, there != null ? there : made(to, f.getName()), name + "/", p, later);
            else put(f, to, there, name, p);
        }
    }

    private static void put(File from, File folder, File there, String path, Pack p) throws IOException {
        if (there != null) {
            if (keeps(p, path)) return;   /* the player's own stays */
            if (!there.delete()) throw new Failure(Failure.READ_ONLY, there.getPath());
        }
        if (!from.renameTo(new File(folder, from.getName()))) throw new Failure(Failure.READ_ONLY, folder.getPath());
    }

    /** A folder below another one, by the names on the disk where it exists. */
    private static File made(File root, String path) throws IOException {
        File at = root;
        for (String name : path.split("/")) {
            if (name.isEmpty()) continue;
            File next = onDisk(at, name);
            at = next != null ? next : new File(at, name);
        }
        if (!at.isDirectory() && !at.mkdirs()) throw new Failure(Failure.READ_ONLY, at.getPath());
        return at;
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
                if (p.keep.isEmpty()) {
                    out(folder, old);
                    if (p.moved) folder.getParentFile().delete();   /* when nothing else is in it */
                } else {   /* its files leave one by one: a note has an app that ends meanwhile finish it the next time */
                    if (!new File(old, p.id + LEAVES).createNewFile() && !new File(old, p.id + LEAVES).isFile()) throw new Failure(Failure.READ_ONLY, old.getPath());
                    leave(game, p, old);
                }
            }
        } finally { tidy(game, packs); }
    }

    private static final String LEAVES = ".leaves";

    private static void out(File what, File old) throws Failure {
        String[] before = old.list();
        File out;
        int n = before == null ? 0 : before.length;
        do out = new File(old, String.valueOf(n++)); while (out.exists());
        if (!what.renameTo(out)) throw new Failure(Failure.READ_ONLY, what.getPath());
    }

    /** All of a pack but the player's own files; first what makes it count as there. */
    private static void leave(File game, Pack p, File old) throws IOException {
        for (String path : p.required) {
            File first = onDisk(game, path);
            if (first != null && !holds(path, p)) out(first, old);
        }
        File folder = onDisk(game, p.path);
        if (folder != null && folder.isDirectory()) leave(folder, p.path, p, old);
    }

    /** Whether a path of the pack is, or can have below it, something of the player's. */
    private static boolean holds(String path, Pack p) {
        if (!path.endsWith("/")) return keeps(p, path);
        for (Glob g : p.keep) if (g.mayMatchBelow(path.substring(0, path.length() - 1))) return true;
        return false;
    }

    private static void leave(File folder, String path, Pack p, File old) throws IOException {
        File[] inside = folder.listFiles();
        if (inside == null) throw new Failure(Failure.READ_ONLY, folder.getPath());
        for (File f : inside) {
            String name = path + f.getName() + (f.isDirectory() ? "/" : "");
            if (!holds(name, p)) out(f, old);
            else if (f.isDirectory()) leave(f, name, p, old);
        }
        folder.delete();   /* when nothing of the player's is in it */
    }

    static boolean untidy(File game) { return new File(game.getPath() + OLD).isDirectory(); }

    /** packs: all that may have been on their way out. */
    static synchronized void tidy(File game, List<Pack> packs) {
        if (!untidy(game)) return;
        File old = new File(game.getPath() + OLD);
        try { for (Pack p : packs) if (new File(old, p.id + LEAVES).isFile()) leave(spelled(game), p, old); }
        catch (IOException again) {   /* the note stays for the next time */
            Work.warn("a pack could not be deleted: " + again.getMessage(), null);
            File[] gone = old.listFiles();
            if (gone != null) for (File f : gone) if (!f.getName().endsWith(LEAVES)) Install.delete(f);
            return;
        }
        Install.delete(old);
    }

    /** Only deleting, for which Steam is not needed. */
    static final class Removal extends Work.Job {
        private final List<Pack> packs;
        Removal(String title, File game, List<Pack> packs) { super(title, game); this.packs = packs; }
        @Override void work() throws Exception { remove(target, packs); }
    }
}
