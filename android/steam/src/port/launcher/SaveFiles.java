package port.launcher;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/** Where the saves that CloudSync compares lie on this device, and what they are called in the cloud. A save has one key,
 *  the same for the file here and for the one in the cloud; it is also the name of its copies, so it has no separator. */
abstract class SaveFiles {
    /** Part of the names the host writes under before a save is complete. */
    static final String UNFINISHED = ".tmp-";

    /** The working files lie beside this path, on the same file system as the saves. */
    final File base;
    /** The kept copies lie beside this one, where nothing that replaces the game reaches them. */
    final File copies;

    private SaveFiles(File base, File copies) { this.base = base; this.copies = copies; }

    /** The saves that are there, by key: whole files only, not what the host is writing. */
    abstract Map<String, File> local() throws IOException;
    /** The key of a cloud file; null for one that is none of these saves. */
    abstract String key(String cloudName);
    /** Where a save of the cloud goes; its folder may be missing yet. */
    abstract File file(String key, String cloudName) throws IOException;
    /** The name a save gets in the cloud that is not there yet. */
    abstract String cloudName(String key) throws IOException;
    /** What the player is shown. */
    abstract String title(String key, String cloudName) throws IOException;
    /** Whether a save that is gone can have been deleted by the game: not when its whole folder was emptied or lost. */
    abstract boolean deletable(String key, Set<String> here);
    /** Tells one place from another, where the player can choose the folder or replace the game in it; empty for the only
     *  one there is. A place that was never marked is like no other. */
    abstract String place();
    /** Marks the place anew and gives its name; known is the recorded one. The mark counts up while it is the known one, so an
     *  older copy of the folder, put back later, is not taken for it. */
    abstract String mark(String known) throws IOException;
    /** Whether two names are of one place, marked at different times. */
    static boolean same(String place, String other) {
        return place.substring(0, place.lastIndexOf('|') + 1).equals(other.substring(0, other.lastIndexOf('|') + 1));
    }
    /** Whether a download is preceded by a copy of all saves, else of those it replaces. */
    abstract boolean copiesAll();

    private static boolean whole(File file) {
        return file.isFile() && !file.getName().startsWith(".") && !file.getName().contains(UNFINISHED);
    }

    /** Steam Remote Storage as the host keeps it: one flat folder. */
    static SaveFiles flat(File folder) { return new Flat(folder); }

    /** Files of the game's own folder that Steam keeps in step by itself on the PC (Auto-Cloud). The cloud's names are
     *  prefix ("%GameInstall%") and the path below root; patterns say which of them are saves ("Save/*.sav"), with
     *  wildcards only in the file's name. Case does not count, as on Windows. */
    static SaveFiles inGame(File root, File copies, String prefix, List<String> patterns) { return new InGame(root, copies, prefix, patterns); }

    private static final class Flat extends SaveFiles {
        Flat(File folder) { super(folder, folder); }

        @Override Map<String, File> local() {
            Map<String, File> result = new TreeMap<>();
            File[] files = base.listFiles();
            if (files != null) for (File file : files) if (whole(file)) result.put(file.getName(), file);
            return result;
        }

        /** The host's rule: one flat folder, nothing hidden. */
        @Override String key(String cloudName) {
            StringBuilder flat = new StringBuilder(cloudName);
            for (int i = 0; i < flat.length(); ++i) {
                char c = flat.charAt(i);
                if (c == '/' || c == '\\' || c == ':' || c < 32 || (i == 0 && c == '.')) flat.setCharAt(i, '_');
            }
            return flat.indexOf(UNFINISHED) >= 0 ? null : flat.toString();
        }

        @Override File file(String key, String cloudName) { return new File(base, key); }
        @Override String cloudName(String key) { return key; }
        @Override String title(String key, String cloudName) { return key; }
        @Override boolean deletable(String key, Set<String> here) { return !here.isEmpty(); }
        @Override String place() { return ""; }
        @Override String mark(String known) { return ""; }
        @Override boolean copiesAll() { return true; }
    }

    private static final class InGame extends SaveFiles {
        /** Goes with the folder: an import or a download puts another one in its place, with other saves. */
        private static final String MARK = "SteamCloud.id";

        private final File root;
        private final String prefix;
        private final List<Glob> patterns = new ArrayList<>();

        InGame(File root, File copies, String prefix, List<String> patterns) {
            super(new File(root, "SteamCloud"), copies);
            this.root = root;
            this.prefix = prefix;
            for (String pattern : patterns) this.patterns.add(new Glob(pattern));
        }

        private static String folder(String path) { return path.substring(0, path.lastIndexOf('/') + 1); }
        private static String name(String path) { return path.substring(path.lastIndexOf('/') + 1); }
        private static String keyOf(String path) { return path.toLowerCase(Locale.ROOT).replace('/', '+'); }

        /** The pattern of a path below the root; null when it is no save. */
        private Glob pattern(String path) {
            String name = name(path);
            if (name.isEmpty() || name.startsWith(".") || name.contains(UNFINISHED)) return null;
            for (int i = 0; i < name.length(); ++i) if (name.charAt(i) < 32 || name.charAt(i) == ':') return null;
            for (Glob glob : patterns) if (glob.matches(path)) return glob;
            return null;
        }

        /** By path, spelled as the patterns and the files are. */
        private Map<String, File> found() throws IOException {
            Map<String, File> result = new TreeMap<>();
            for (Glob glob : patterns) {
                String folder = folder(glob.source);
                File at = Install.child(root, folder);
                if (at == null) continue;
                File[] files = at.listFiles();
                if (files == null) throw new IOException("a folder of saves cannot be read");
                Arrays.sort(files);
                for (File file : files)
                    if (whole(file) && pattern(folder + file.getName()) == glob) result.put(folder + file.getName(), file);
            }
            return result;
        }

        @Override Map<String, File> local() throws IOException {
            Map<String, File> result = new TreeMap<>();
            for (Map.Entry<String, File> each : found().entrySet()) result.put(keyOf(each.getKey()), each.getValue());
            return result;
        }

        private String path(String cloudName) {
            String name = cloudName.replace('\\', '/');
            return name.regionMatches(true, 0, prefix, 0, prefix.length()) ? name.substring(prefix.length()) : null;
        }

        @Override String key(String cloudName) {
            String path = path(cloudName);
            return path == null || pattern(path) == null ? null : keyOf(path);
        }

        @Override File file(String key, String cloudName) throws IOException {
            File there = local().get(key);
            if (there != null || cloudName == null) return there != null ? there : new File(root, key.replace('+', '/'));
            String path = path(cloudName), folder = folder(pattern(path).source);
            File at = Install.child(root, folder);
            return new File(at != null ? at : new File(root, folder), name(path));
        }

        @Override String cloudName(String key) throws IOException {
            for (String path : found().keySet()) if (keyOf(path).equals(key)) return prefix + path;
            throw new IOException("a save changed during the sync");
        }

        @Override String title(String key, String cloudName) throws IOException {
            String path = cloudName == null ? null : path(cloudName);
            if (path == null) for (String one : found().keySet()) if (keyOf(one).equals(key)) path = one;
            if (path == null) return key;
            /* An add-on in a folder of its own often has saves of the same names as the game. */
            String[] folders = path.split("/");
            return folders.length > 2 ? name(path) + " (" + folders[0] + ")" : name(path);
        }

        @Override boolean deletable(String key, Set<String> here) {
            String folder = key.substring(0, key.lastIndexOf('+') + 1);
            for (String other : here) if (other.substring(0, other.lastIndexOf('+') + 1).equals(folder)) return true;
            return false;
        }

        @Override String place() {
            String id = "";
            try { id = new String(Files.readAllBytes(new File(root, MARK).toPath()), StandardCharsets.US_ASCII).trim(); }
            catch (IOException none) { }
            return root.getAbsolutePath() + "|" + (id.isEmpty() ? "unmarked" : id);
        }

        @Override String mark(String known) throws IOException {
            String now = place(), id = UUID.randomUUID() + "|1";
            if (now.equals(known)) {
                int count = now.lastIndexOf('|');
                try { id = now.substring(now.lastIndexOf('|', count - 1) + 1, count) + "|" + (Long.parseLong(now.substring(count + 1)) + 1); }
                catch (NumberFormatException damaged) { }
            }
            Files.write(new File(root, MARK).toPath(), id.getBytes(StandardCharsets.US_ASCII));
            return place();
        }

        @Override boolean copiesAll() { return false; }
    }
}
