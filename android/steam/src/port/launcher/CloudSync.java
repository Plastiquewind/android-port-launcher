package port.launcher;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.ParsePosition;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** Keeps the game's save folder and the account's Steam Cloud the same. What both sides last agreed on is recorded per
 *  file (its SHA-1), so a change is seen on the side it was made, whatever the clocks say. Nothing is replaced without
 *  a copy beside the save folder, and a file missing on one side is not taken for a deletion there: only a save that
 *  was present when the game started and is gone after it is deleted in the cloud. A run that stops anywhere leaves
 *  whole files and a record from which the next run goes on. */
final class CloudSync {
    /** The kept copies: the whole folder before downloads (the newest few), and what lost a choice or was deleted (all). */
    static final String BACKUP = ".backup", KEPT = ".conflicts", STAGING = ".sync";
    /** Part of the names the host writes under before a save is complete. */
    private static final String UNFINISHED = ".tmp-";
    private static final int BACKUPS = 3;
    private static final long START_MS = 20_000L;
    private static final String ACCOUNT = "account", NAME = "name", AGREED = "agreed.", STARTED = "started", TIME = "time",
        PLAYED = "played", UNDECIDED = "undecided", UNSENT = "unsent";

    /** A file in the cloud: its name there, SHA-1 in hexadecimal, size and time (milliseconds). */
    static final class Entry {
        final String name, sha;
        final long size, time;
        Entry(String name, String sha, long size, long time) { this.name = name; this.sha = sha; this.size = size; this.time = time; }
    }

    /** Steam, or a pretended one in the tests. Every method throws unless Steam confirmed the whole of it. */
    interface Cloud {
        List<Entry> list() throws IOException, InterruptedException;
        void download(Entry entry, File to) throws IOException, InterruptedException;
        /** Sends files by their cloud names and deletes others, as one batch; sent gets each name once it is done. */
        void send(Map<String, File> files, List<String> deleted, Sent sent) throws IOException, InterruptedException;
    }
    interface Sent { void done(String name); }

    /** Runs the short step that changes the save folder, or throws when the run was stopped: nobody who stopped a run
     *  sees files change after it. */
    interface Gate { void pass(Step step) throws IOException; }
    interface Step { void run() throws IOException; }

    enum Choice { DEVICE, STEAM }
    enum Outcome { SAME, CONFLICT, OTHER_ACCOUNT }

    /** One side of a question to the player. */
    static final class Side {
        final Set<String> names = new TreeSet<>();
        long time;
        void add(String name, long time) { names.add(name); this.time = Math.max(this.time, time); }
    }

    static final class Result {
        Outcome outcome = Outcome.SAME;
        final Side device = new Side(), steam = new Side();
        /** OTHER_ACCOUNT: the name of the account before; empty when it is not known. */
        String before = "";
        /** The cloud has no files, so its saves cannot be chosen. */
        boolean steamEmpty;
    }

    /** What the card shows without asking anybody. */
    static final class Status {
        long time;
        boolean undecided, unsent;
    }

    private enum Op { NONE, AGREE, DOWNLOAD, UPLOAD, DELETE, REMOVE, FORGET, CONFLICT }

    private final File folder, state;
    private final String record;

    /** The save folder, and the property file (State) of the record. */
    CloudSync(File folder, File state, String record) { this.folder = folder; this.state = state; this.record = record; }

    Status status() {
        Properties values = State.read(state, record);
        Status s = new Status();
        s.time = State.getLong(values, TIME, 0);
        s.undecided = values.containsKey(UNDECIDED);
        s.unsent = values.containsKey(UNSENT) || State.getLong(values, PLAYED, 0) > s.time;
        return s;
    }

    /** Whether the game ran since the last complete run. */
    boolean played() {
        Properties values = State.read(state, record);
        return State.getLong(values, PLAYED, 0) > State.getLong(values, TIME, 0);
    }

    /** The game was started a moment ago: its process may not be there yet. */
    boolean justStarted(long now) {
        long ago = now - State.getLong(State.read(state, record), PLAYED, 0);
        return ago >= 0 && ago < START_MS;
    }

    /** Whether this device has something that the last sync did not see. */
    boolean changed() throws IOException {
        Properties values = State.read(state, record);
        Map<String, String> here = hashes();
        for (Map.Entry<String, String> each : here.entrySet())
            if (!each.getValue().equals(values.getProperty(AGREED + each.getKey()))) return true;
        for (String name : started(values)) if (!here.isEmpty() && !here.containsKey(name)) return true;
        return false;
    }

    /** The game starts now. A deletion that could not be sent yet stays known. */
    void starting(long now) {
        Set<String> present = local().keySet();
        State.update(state, record, values -> {
            Set<String> names = new TreeSet<>(present);
            for (String name : started(values)) if (values.containsKey(AGREED + name)) names.add(name);
            values.setProperty(STARTED, String.join("/", names));   /* no local name has a separator */
            values.setProperty(PLAYED, Long.toString(now));
        });
    }

    /** Signing out: the files' record and a mark of the account stay, so that another account is noticed. */
    void signedOut() { State.update(state, record, values -> { values.remove(NAME); values.remove(UNDECIDED); }); }

    /** Compares and transfers. Before the game starts nothing is sent (send false): that waits until it has ended. With
     *  no choice, saves changed on both sides are left alone and reported. */
    Result run(Cloud cloud, Gate gate, String account, String accountName, boolean send, Choice choice) throws IOException, InterruptedException {
        String mark = sha(account.getBytes("UTF-8")).substring(0, 16);
        Map<String, Entry> there = byLocalName(cloud.list());
        Map<String, String> here = hashes();
        Properties values = State.read(state, record);
        String before = values.getProperty(ACCOUNT, "");
        boolean other = !before.isEmpty() && !before.equals(mark);
        Set<String> all = new TreeSet<>(here.keySet());
        all.addAll(there.keySet());
        for (String key : values.stringPropertyNames()) if (key.startsWith(AGREED)) all.add(key.substring(AGREED.length()));

        /* The game deleted a save: it was there at the start and others still are, so the folder was not just emptied. */
        Set<String> deleted = new HashSet<>();
        if (!other && !here.isEmpty()) deleted.addAll(started(values));
        deleted.removeAll(here.keySet());

        Map<String, Op> plan = new TreeMap<>();
        Map<String, String> settled = new LinkedHashMap<>();
        Result result = new Result();
        result.steamEmpty = there.isEmpty();
        boolean conflict = false, differs = false;
        for (String name : all) {
            String agreed = other ? null : values.getProperty(AGREED + name), mine = here.get(name);
            Entry entry = there.get(name);
            String theirs = entry == null ? null : entry.sha;
            Op op = decide(mine, agreed, theirs, deleted.contains(name));
            plan.put(name, op);
            conflict |= op == Op.CONFLICT;
            if (mine != null && !mine.equals(theirs)) differs = true;
            if (op == Op.CONFLICT || op == Op.UPLOAD || (other && op != Op.AGREE && mine != null))
                result.device.add(name, new File(folder, name).lastModified());
            if (op == Op.CONFLICT || op == Op.DOWNLOAD) result.steam.add(name, entry.time);
        }
        if (choice == null || (other && choice == Choice.STEAM && there.isEmpty())) {
            if (other && differs) {
                result.outcome = Outcome.OTHER_ACCOUNT;
                result.before = values.getProperty(NAME, "");
                note(UNDECIDED, true);
                return result;
            }
            if (conflict) {
                result.outcome = Outcome.CONFLICT;
                note(UNDECIDED, true);
                return result;
            }
        } else if (conflict || other) {
            for (Map.Entry<String, Op> each : plan.entrySet()) {
                String mine = here.get(each.getKey());
                Entry entry = there.get(each.getKey());
                each.setValue(chosen(choice, each.getValue(), mine, entry == null ? null : entry.sha, other));
                /* The device's file goes over one in the cloud that nobody has a copy of. */
                if (each.getValue() == Op.UPLOAD && entry != null) settled.put(each.getKey(), entry.sha);
            }
        }

        fresh(new File(folder.getPath() + STAGING));
        try {
            transfer(cloud, gate, mark, accountName, other, here, there, plan, settled.keySet(), conflict || other, send);
            if (send) send(cloud, here, there, plan);
        } finally { clear(new File(folder.getPath() + STAGING)); }

        boolean unsent = plan.containsValue(Op.UPLOAD) || plan.containsValue(Op.DELETE);
        /* Through the gate: a stopped run must not call a game that has started since synced. */
        gate.pass(() -> State.update(state, record, v -> {
            v.remove(UNDECIDED);
            if (!send && unsent) return;
            v.remove(UNSENT);
            v.remove(STARTED);
            v.setProperty(TIME, Long.toString(Math.max(System.currentTimeMillis(), State.getLong(v, PLAYED, 0))));
        }));
        return result;
    }

    /** What to do with a file: mine, what was agreed, theirs (null: not there). */
    private static Op decide(String mine, String agreed, String theirs, boolean deleted) {
        if (mine == null && theirs == null) return Op.FORGET;
        if (mine != null && mine.equals(theirs)) return Op.AGREE;
        if (mine == null) return deleted && theirs.equals(agreed) ? Op.DELETE : Op.DOWNLOAD;
        /* Gone from the cloud but unchanged here: kept, and not sent again, so neither side undoes the other. */
        if (theirs == null) return mine.equals(agreed) ? Op.NONE : Op.UPLOAD;
        if (agreed == null) return Op.CONFLICT;
        return mine.equals(agreed) ? Op.DOWNLOAD : theirs.equals(agreed) ? Op.UPLOAD : Op.CONFLICT;
    }

    /** The player's choice covers every file that differs, because a game's files belong together. A file only one
     *  side has is added to the other, except that one account's saves do not go to another unasked. */
    private static Op chosen(Choice choice, Op op, String mine, String theirs, boolean other) {
        if (op == Op.DELETE && choice == Choice.STEAM) return Op.DOWNLOAD;
        if (mine == null || mine.equals(theirs)) return op;
        if (choice == Choice.DEVICE) return theirs != null || other ? Op.UPLOAD : op;
        return theirs != null ? Op.DOWNLOAD : other ? Op.REMOVE : op;
    }

    /** Everything that changes this device, in one short step once all downloads are complete and right. */
    private void transfer(Cloud cloud, Gate gate, String mark, String accountName, boolean other, Map<String, String> here,
        Map<String, Entry> there, Map<String, Op> plan, Set<String> settled, boolean chosen,
        boolean send) throws IOException, InterruptedException {
        File staging = new File(folder.getPath() + STAGING, "in"), losers = new File(folder.getPath() + STAGING, "steam");
        List<String> incoming = new ArrayList<>(), replaced = new ArrayList<>(), keep = new ArrayList<>(settled);
        for (Map.Entry<String, Op> each : plan.entrySet()) {
            String name = each.getKey();
            if (each.getValue() == Op.DOWNLOAD) incoming.add(name);
            if (each.getValue() == Op.DELETE && send) keep.add(name);
            if ((each.getValue() == Op.DOWNLOAD || each.getValue() == Op.REMOVE) && here.containsKey(name)) replaced.add(name);
        }
        if (!incoming.isEmpty() && !staging.mkdirs()) throw new IOException("cannot create " + staging);
        for (String name : incoming) fetch(cloud, there.get(name), new File(staging, name));
        if (!keep.isEmpty() && !losers.mkdirs()) throw new IOException("cannot create " + losers);
        for (String name : keep) fetch(cloud, there.get(name), new File(losers, name));
        gate.pass(() -> {
            for (String name : plan.keySet()) {
                File file = new File(folder, name);
                String now = file.isFile() ? sha(file) : null;
                if (now == null ? here.containsKey(name) : !now.equals(here.get(name))) throw new IOException("a save changed during the sync");
            }
            if (!keep.isEmpty()) {
                File to = stamped(KEPT, "steam");
                for (String name : keep) copy(new File(losers, name), new File(to, name));
            }
            if (!replaced.isEmpty()) {
                File to = chosen ? stamped(KEPT, "device") : stamped(BACKUP, null);
                for (String name : chosen ? replaced : new ArrayList<>(here.keySet())) copy(new File(folder, name), new File(to, name));
                if (!chosen) prune();
            }
            if (!incoming.isEmpty() && !folder.isDirectory() && !folder.mkdirs()) throw new IOException("cannot create " + folder);
            for (String name : incoming) {
                File from = new File(staging, name);
                from.setLastModified(there.get(name).time);
                move(from, new File(folder, name));
            }
            for (Map.Entry<String, Op> each : plan.entrySet())
                if (each.getValue() == Op.REMOVE) Files.deleteIfExists(new File(folder, each.getKey()).toPath());
            settle(folder);
            boolean kept = State.update(state, record, values -> {
                if (other) for (String key : values.stringPropertyNames()) if (key.startsWith(AGREED) || key.equals(STARTED)) values.remove(key);
                values.setProperty(ACCOUNT, mark);
                values.remove(UNDECIDED);
                values.setProperty(NAME, accountName);
                for (Map.Entry<String, Op> each : plan.entrySet()) {
                    String name = each.getKey();
                    Op op = each.getValue();
                    if (op == Op.AGREE || op == Op.DOWNLOAD || settled.contains(name)) values.setProperty(AGREED + name, there.get(name).sha);
                    if (op == Op.FORGET || op == Op.REMOVE) values.remove(AGREED + name);
                    if (op == Op.UPLOAD || op == Op.DELETE) values.setProperty(UNSENT, "1");
                }
            });
            if (!kept) throw new IOException("the sync record could not be written");
        });
    }

    private void send(Cloud cloud, Map<String, String> here, Map<String, Entry> there, Map<String, Op> plan) throws IOException, InterruptedException {
        File staging = new File(folder.getPath() + STAGING, "send");
        Map<String, File> files = new LinkedHashMap<>();
        Map<String, String> localNames = new LinkedHashMap<>();
        List<String> deleted = new ArrayList<>();
        for (Map.Entry<String, Op> each : plan.entrySet()) {
            String name = each.getKey();
            if (each.getValue() != Op.UPLOAD && each.getValue() != Op.DELETE) continue;
            Entry entry = there.get(name);
            String cloudName = entry != null ? entry.name : name;
            localNames.put(cloudName, name);
            if (each.getValue() == Op.DELETE) { deleted.add(cloudName); continue; }
            if (!staging.isDirectory() && !staging.mkdirs()) throw new IOException("cannot create " + staging);
            /* A copy: what is sent stays what was compared. */
            File copy = new File(staging, name);
            copy(new File(folder, name), copy);
            if (!sha(copy).equals(here.get(name))) throw new IOException("a save changed during the sync");
            files.put(cloudName, copy);
        }
        if (localNames.isEmpty()) return;
        /* Another device may have sent something since the first look. */
        Map<String, Entry> again = byLocalName(cloud.list());
        for (String name : localNames.values()) {
            Entry was = there.get(name), is = again.get(name);
            if (was == null ? is != null : is == null || !is.sha.equals(was.sha)) throw new IOException("Steam Cloud changed during the sync");
        }
        cloud.send(files, deleted, cloudName -> {
            String name = localNames.get(cloudName);
            State.update(state, record, values -> {
                if (files.containsKey(cloudName)) values.setProperty(AGREED + name, here.get(name));
                else values.remove(AGREED + name);
            });
        });
    }

    private static void fetch(Cloud cloud, Entry entry, File to) throws IOException, InterruptedException {
        cloud.download(entry, to);
        if (to.length() != entry.size || !sha(to).equals(entry.sha)) throw new IOException("a download is not what Steam lists");
    }

    /* -------------------------------------------------------------- files */

    /** The name a cloud file has in the save folder: the host's rule (one flat folder, nothing hidden). */
    static String localName(String name) {
        StringBuilder flat = new StringBuilder(name);
        for (int i = 0; i < flat.length(); ++i) {
            char c = flat.charAt(i);
            if (c == '/' || c == '\\' || c == ':' || c < 32 || (i == 0 && c == '.')) flat.setCharAt(i, '_');
        }
        return flat.toString();
    }

    private static Map<String, Entry> byLocalName(List<Entry> entries) throws IOException {
        Map<String, Entry> result = new TreeMap<>();
        for (Entry entry : entries) {
            String name = localName(entry.name);
            if (name.contains(UNFINISHED)) continue;
            if (name.isEmpty() || result.put(name, entry) != null) throw new IOException("two cloud files with one name here");
        }
        return result;
    }

    /** The saves: whole files only, not what the host is writing. */
    private Map<String, File> local() {
        Map<String, File> result = new TreeMap<>();
        File[] files = folder.listFiles();
        if (files != null) for (File file : files)
            if (file.isFile() && !file.getName().startsWith(".") && !file.getName().contains(UNFINISHED)) result.put(file.getName(), file);
        return result;
    }

    private Map<String, String> hashes() throws IOException {
        Map<String, String> result = new TreeMap<>();
        for (Map.Entry<String, File> each : local().entrySet()) result.put(each.getKey(), sha(each.getValue()));
        return result;
    }

    private static List<String> started(Properties values) {
        String names = values.getProperty(STARTED, "");
        return names.isEmpty() ? Collections.<String>emptyList() : Arrays.asList(names.split("/"));
    }

    private void note(String key, boolean on) {
        State.update(state, record, values -> { if (on) values.setProperty(key, "1"); else values.remove(key); });
    }

    private File stamped(String kind, String part) throws IOException {
        /* Named after every earlier one, also when the clock was set back: the names tell which are the oldest. */
        File base = new File(folder.getPath() + kind);
        SimpleDateFormat format = new SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.ROOT);
        String stamp = format.format(new Date()), last = "";
        String[] names = base.list();
        if (names != null) for (String name : names) if (name.compareTo(last) > 0) last = name;
        if (stamp.compareTo(last) <= 0) {
            Date after = format.parse(last, new ParsePosition(0));
            if (after != null) stamp = format.format(new Date(after.getTime() + 1));
        }
        File at = new File(base, stamp), result = part == null ? at : new File(at, part);
        if (!result.mkdirs()) throw new IOException("cannot create " + result);
        return result;
    }

    private void prune() throws IOException {
        File[] all = new File(folder.getPath() + BACKUP).listFiles(File::isDirectory);
        if (all == null) return;
        Arrays.sort(all, (a, b) -> a.getName().compareTo(b.getName()));
        for (int i = 0; i < all.length - BACKUPS; ++i) clear(all[i]);
    }

    private static void fresh(File dir) throws IOException {
        clear(dir);
        if (!dir.mkdirs()) throw new IOException("cannot create " + dir);
    }

    /** Only ever a folder this class made: staging, or an old backup. */
    private static void clear(File dir) {
        File[] files = dir.listFiles();
        if (files != null) for (File file : files) if (file.isDirectory()) clear(file); else file.delete();
        dir.delete();
    }

    private static void copy(File from, File to) throws IOException {
        try (InputStream in = new FileInputStream(from); FileOutputStream out = new FileOutputStream(to)) {
            byte[] buffer = new byte[1 << 16];
            for (int n; (n = in.read(buffer)) > 0; ) out.write(buffer, 0, n);
            out.getFD().sync();
        }
        to.setLastModified(from.lastModified());
    }

    /** The renames reach the storage before the record that tells of them; not every system can do that. */
    private static void settle(File dir) {
        try (FileChannel channel = FileChannel.open(dir.toPath(), StandardOpenOption.READ)) { channel.force(true); }
        catch (IOException unsupported) { }
    }

    private static void move(File from, File to) throws IOException {
        Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    static String sha(File file) throws IOException { return sha(Files.readAllBytes(file.toPath())); }

    static String sha(byte[] data) {
        try {
            StringBuilder hex = new StringBuilder();
            for (byte b : MessageDigest.getInstance("SHA-1").digest(data)) hex.append(String.format(Locale.ROOT, "%02x", b));
            return hex.toString();
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
