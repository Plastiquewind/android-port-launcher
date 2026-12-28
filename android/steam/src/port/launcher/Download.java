package port.launcher;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipInputStream;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.tukaani.xz.LZMAInputStream;

/** Fetches a game's files in pieces of about a megabyte from Steam's content servers. Everything goes into
 *  "&lt;target&gt;.download" beside the target, which replaces the target only when every piece is there, so an unfinished
 *  download never looks like a game. A piece is written only after its SHA-1 matched, and noted in a list only after it
 *  reached the storage: a run after a pause, a crash or an empty battery keeps what is there and fetches the rest. The
 *  servers are told nothing about the player, and the keys are never written or logged. One object is one run. */
class Download {
    static final String FOLDER = ".download";

    enum State { CHECKING, FETCHING, NOT_ALLOWED, NO_ANSWER, FINISHING }

    /** Whether the network may be used now: false without Wi-Fi unless the player allowed mobile data. */
    interface Network { boolean allowed(); }

    /** Where pieces come from: a depot has one key for all of them. */
    static final class Depot {
        final int id;
        final byte[] key;
        Depot(int id, byte[] key) { this.id = id; this.key = key; }
        @Override public String toString() { return "depot " + id; }
    }

    static final class Piece {
        final Depot depot;
        final String sha;       /* of the unpacked piece, lower-case hex; also its name on the servers */
        final long offset;
        final int size, packed;
        Piece(Depot depot, String sha, long offset, int size, int packed) {
            this.depot = depot; this.sha = sha; this.offset = offset; this.size = size; this.packed = packed;
        }
    }

    static final class Item {
        final String path;
        final long size;
        final List<Piece> pieces;
        Item(String path, long size, List<Piece> pieces) { this.path = path; this.size = size; this.pieces = pieces; }
    }

    private static final int THREADS = 8, MAX_PIECE = 16 << 20, SPREAD = 4, MIN_REFUSALS = 4;
    private static final long SPARE = 64L << 20, ALLOWED_POLL_MS = 1000L;
    private static final String HEADER = "pieces 1 ";

    private final List<Item> items;
    private final List<String> servers;
    private final Network network;
    private final File target, work, files, list;
    private final Piece[] pieces;
    private final Item[] owners;
    private final int[] faults;
    private final Object lock = new Object(), listLock = new Object();
    private final Set<HttpURLConnection> open = ConcurrentHashMap.newKeySet();

    /* Guarded by lock. */
    private int[] todo = new int[0];
    private int next, turn, working, waiting, wakes;
    private boolean silent;   /* no server has answered since a wait: another try alone does not change what is told */
    private List<Integer> fresh = new ArrayList<>();
    private long freshBytes;
    private Failure failure;

    /** After a failed write the list may end in half a number: nothing more is added to it. Guarded by listLock. */
    private boolean listEnded;

    volatile State state = State.CHECKING;
    /** Bytes of the finished game: those on the device and checked, and all. While CHECKING, checked counts what has been
     *  looked at instead. */
    volatile long done, total, checked;
    /** Bytes still to come over the network; -1 until the check has ended. */
    volatile long toFetch = -1;
    private volatile boolean stopped;

    /* Shorter in the tests. */
    int timeoutMs = 15000;
    long pauseMs = 2000, longestPauseMs = 60000, pieceMs = 300000, checkpoint = 128L << 20;

    /** servers: addresses such as "https://host", the preferred first. */
    Download(File target, List<Item> items, List<String> servers, Network network) throws Failure {
        if (servers.isEmpty()) throw new Failure(Failure.IO, "no content server");
        this.target = target;
        this.items = items;
        this.servers = servers;
        this.network = network;
        work = new File(target.getPath() + FOLDER);
        files = new File(work, "files");
        list = new File(work, "pieces.txt");
        faults = new int[servers.size()];
        List<Piece> all = new ArrayList<>();
        List<Item> of = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (Item item : items) {
            if (item.path.isEmpty() || !item.path.equals(Install.relative(item.path))) throw new Failure(Failure.UNSAFE, item.path);
            if (!names.add(lower(item.path))) throw new Failure(Failure.CORRUPT, item.path);
            long at = 0;
            for (Piece p : item.pieces) {
                if (p.offset != at || p.size <= 0 || p.size > MAX_PIECE || p.packed <= 0 || p.packed > MAX_PIECE
                    || !p.sha.matches("[0-9a-f]{40}")) throw new Failure(Failure.CORRUPT, item.path);
                at += p.size;
                all.add(p);
                of.add(item);
            }
            if (at != item.size) throw new Failure(Failure.CORRUPT, item.path);
            total += item.size;
        }
        pieces = all.toArray(new Piece[0]);
        owners = of.toArray(new Item[0]);
    }

    /** Whether an earlier download of this target can be continued. A folder without the files is what was left when the
     *  process ended just after they became the game. */
    static boolean begun(File target) { return new File(target.getPath() + FOLDER, "files").isDirectory(); }

    /** Bytes that the files of an earlier download take, whatever is right of them. */
    static long occupied(File target) { return size(new File(target.getPath() + FOLDER, "files")); }

    static long size(File file) {
        File[] children = file.listFiles();
        if (children == null) return file.length();
        long sum = 0;
        for (File child : children) sum += size(child);
        return sum;
    }

    /** The same, but only of these files: what is of use when another choice of files is wanted now. */
    static long occupied(File target, List<Item> items) {
        File files = new File(target.getPath() + FOLDER, "files");
        long sum = 0;
        for (Item item : items) sum += Math.min(item.size, new File(files, item.path).length());
        return sum;
    }

    /** Gives up what an earlier download left. */
    static void discard(File target) {
        File work = new File(target.getPath() + FOLDER);
        if (work.exists()) Install.delete(work);
    }

    /** Ends the run soon, from any thread; what has arrived stays. */
    void stop() {
        stopped = true;
        synchronized (lock) { lock.notifyAll(); }
        for (HttpURLConnection connection : open) connection.disconnect();
    }

    /** Ends a wait for the servers or the network at once: the player asked, or the network came back. */
    void tryNow() { synchronized (lock) { ++wakes; silent = false; lock.notifyAll(); } }

    /** Blocks until the game is in place. Failure CANCELLED after stop(); FULL, READ_ONLY and IO are the device's; CORRUPT
     *  and METHOD mean that Steam's data cannot be used. While servers do not answer it waits and tries again. */
    void run() throws IOException {
        prepare();
        fetch();
        state = State.FINISHING;
        check();
        synchronized (lock) { if (done != total) throw new Failure(Failure.IO, "pieces are missing"); }
        for (Item item : items) {
            File file = new File(files, item.path);
            if (file.length() != item.size || !file.isFile()) throw new Failure(Failure.IO, item.path);
        }
        place();
        commit(files, target);
        discard(target);
    }

    /* For whoever runs it. */

    /** Everything is there and takes the target's place next; a Failure leaves both as they are. */
    void place() throws IOException { }
    void commit(File files, File target) throws IOException { Install.commit(files, target); }
    /** More pieces are on the storage and noted; called on the threads that fetch, at most every checkpoint. */
    void noted() { }

    private void check() throws Failure { if (stopped) throw new Failure(Failure.CANCELLED, null); }

    /* ------------------------------------------------ what is there already */

    private void prepare() throws IOException {
        if (!files.isDirectory() && !files.mkdirs()) throw new Failure(Failure.READ_ONLY, files.getPath());
        Install.hideMedia(files);
        Set<String> names = new HashSet<>(), folders = new HashSet<>();
        for (Item item : items) {
            names.add(item.path);
            for (int at = item.path.indexOf('/'); at >= 0; at = item.path.indexOf('/', at + 1)) folders.add(item.path.substring(0, at));
        }
        clean(files, "", names, folders);
        String mark = HEADER + fingerprint();
        BitSet noted = read(mark), have = new BitSet();
        MessageDigest sha = sha();
        byte[] buffer = new byte[0];
        long kept = 0, occupied = 0;
        int at = 0;
        for (Item item : items) {
            check();
            File file = new File(files, item.path);
            int first = at;
            at += item.pieces.size();
            if (!file.isFile()) {
                if (item.size == 0) create(file);
                checked += item.size;
                continue;
            }
            try (RandomAccessFile in = new RandomAccessFile(file, "rw")) {
                if (in.length() > item.size) in.setLength(item.size);
                long length = in.length();
                occupied += length;
                boolean found = false;
                for (int i = first; i < at; ++i) {
                    check();
                    Piece p = pieces[i];
                    if (length >= p.offset + p.size) {
                        boolean good = noted.get(i);
                        if (!good) {
                            if (buffer.length < p.size) buffer = new byte[p.size];
                            in.seek(p.offset);
                            in.readFully(buffer, 0, p.size);
                            sha.update(buffer, 0, p.size);
                            good = hex(sha.digest()).equals(p.sha);
                            found |= good;
                        }
                        if (good) { have.set(i); kept += p.size; }
                    }
                    checked += p.size;
                }
                /* What was only found by its checksum may not have reached the storage yet. */
                if (found) in.getFD().sync();
            } catch (IOException e) { throw Failure.of(e); }
        }
        long fetch = 0;
        int count = 0;
        int[] open = new int[pieces.length];
        for (int i = 0; i < pieces.length; ++i) if (!have.get(i)) { open[count++] = i; fetch += pieces[i].packed; }
        note(mark, have);
        long required = total - occupied + SPARE, free = free(work);
        if (count > 0 && free < required) throw new Failure(Failure.FULL, null, required, free);
        synchronized (lock) { todo = Arrays.copyOf(open, count); done = kept; toFetch = fetch; }
    }

    /** Removes what another version of the game, or another choice of its files, left here. */
    private static void clean(File folder, String prefix, Set<String> names, Set<String> folders) throws IOException {
        File[] children = folder.listFiles();
        if (children == null) throw new Failure(Failure.IO, folder.getPath());
        for (File child : children) {
            String path = prefix + child.getName();
            if (path.equals(Install.NO_MEDIA)) continue;
            if (!Install.isLink(child) && child.isDirectory() && folders.contains(path)) clean(child, path + "/", names, folders);
            else if (Install.isLink(child) || !child.isFile() || !names.contains(path)) Install.delete(child);
        }
    }

    private void create(File file) throws IOException {
        parent(file);
        try { file.createNewFile(); } catch (IOException e) { throw Failure.of(e); }
    }

    private static void parent(File file) throws Failure {
        File folder = file.getParentFile();
        if (!folder.isDirectory() && !folder.mkdirs() && !folder.isDirectory()) throw new Failure(Failure.READ_ONLY, folder.getPath());
    }

    /** Tells whether the numbers of a list mean the pieces of this download. */
    private String fingerprint() {
        MessageDigest sha = sha();
        for (Item item : items) {
            sha.update((item.path + "\n" + item.size + "\n").getBytes(StandardCharsets.UTF_8));
            for (Piece p : item.pieces) sha.update((p.sha + " " + p.size + "\n").getBytes(StandardCharsets.UTF_8));
        }
        return hex(sha.digest());
    }

    /** The noted pieces. A line counts only with its end: "12" may be what is left of "1234". */
    private BitSet read(String mark) {
        BitSet noted = new BitSet();
        if (!list.isFile()) return noted;
        try {
            String text = new String(Files.readAllBytes(list.toPath()), StandardCharsets.US_ASCII);
            BufferedReader lines = new BufferedReader(new java.io.StringReader(text.substring(0, text.lastIndexOf('\n') + 1)));
            if (!mark.equals(lines.readLine())) return noted;
            for (String line; (line = lines.readLine()) != null; ) {
                int i = Integer.parseInt(line);
                if (i < 0 || i >= pieces.length) break;
                noted.set(i);
            }
        } catch (IOException | NumberFormatException damaged) { /* what it does not say is found by checksum */ }
        return noted;
    }

    private void note(String mark, BitSet have) throws IOException {
        StringBuilder text = new StringBuilder(mark).append('\n');
        for (int i = have.nextSetBit(0); i >= 0; i = have.nextSetBit(i + 1)) text.append(i).append('\n');
        File fresh = new File(work, "pieces.new");
        try {
            append(fresh, text, false);
            Files.move(fresh.toPath(), list.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) { throw Failure.of(e); }
    }

    void append(File file, StringBuilder text, boolean append) throws IOException {
        try (FileOutputStream out = new FileOutputStream(file, append)) {
            out.write(text.toString().getBytes(StandardCharsets.US_ASCII));
            out.getFD().sync();
        }
    }

    /* ------------------------------------------------------------ fetching */

    private void fetch() throws IOException {
        List<Thread> workers = new ArrayList<>();
        state = State.FETCHING;
        synchronized (lock) { working = Math.min(THREADS, todo.length); }
        for (int n = working; n > 0; --n) {
            Thread worker = new Thread(this::worker, "steam-download");
            workers.add(worker);
            worker.start();
        }
        boolean interrupted = false;
        for (Thread worker : workers) {
            while (true) {
                try { worker.join(); break; }
                catch (InterruptedException e) { interrupted = true; stop(); }
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
        Failure ended;
        synchronized (lock) { ended = failure; }
        try { checkpoint(true); }
        catch (IOException e) { if (ended == null) ended = Failure.of(e); }
        /* A connection ended by stop() may fail in any way; a full device stays worth telling. */
        if (ended != null && !(stopped && ended.code == Failure.IO)) throw ended;
        check();
    }

    private void worker() {
        try {
            while (true) {
                int i;
                synchronized (lock) {
                    if (stopped || failure != null || next == todo.length) break;
                    i = todo[next++];
                }
                byte[] data = piece(pieces[i], owners[i].path);
                File file = new File(files, owners[i].path);
                try {
                    parent(file);
                    write(file, pieces[i].offset, data);
                } catch (IOException e) { throw full(Failure.of(e)); }
                synchronized (lock) {
                    done += data.length;
                    if (silent) { silent = false; show(); }
                    toFetch -= pieces[i].packed;
                    fresh.add(i);
                    freshBytes += data.length;
                }
                checkpoint(false);
            }
        } catch (Throwable e) {
            synchronized (lock) { if (failure == null) failure = Failure.of(e); lock.notifyAll(); }
            for (HttpURLConnection connection : open) connection.disconnect();
        } finally {
            synchronized (lock) { --working; show(); }
        }
    }

    private Failure full(Failure f) {
        long free = free(work);
        /* Some storage says only at the end that it is full, and Android then without the reason. */
        return f.code == Failure.FULL || (f.code == Failure.IO && free < SPARE) ? new Failure(Failure.FULL, null, total - done + SPARE, free) : f;
    }

    /** Notes the pieces that arrived since the last time, once they are on the storage. */
    private void checkpoint(boolean last) throws IOException {
        synchronized (lock) { if (fresh.isEmpty() || (!last && freshBytes < checkpoint)) return; }
        synchronized (listLock) {
            if (listEnded) return;
            List<Integer> arrived;
            synchronized (lock) {
                if (fresh.isEmpty() || (!last && freshBytes < checkpoint)) return;
                arrived = fresh;
                fresh = new ArrayList<>();
                freshBytes = 0;
            }
            Set<String> paths = new HashSet<>();
            StringBuilder text = new StringBuilder();
            for (int i : arrived) { paths.add(owners[i].path); text.append(i).append('\n'); }
            try {
                for (String path : paths)
                    try (RandomAccessFile file = new RandomAccessFile(new File(files, path), "rw")) { file.getFD().sync(); }
                append(list, text, true);
            } catch (IOException e) { listEnded = true; throw full(Failure.of(e)); }
            noted();
        }
    }

    /** One piece, unpacked and checked. Goes on to another server when one fails, and waits longer each time all have. */
    private byte[] piece(Piece p, String path) throws IOException {
        Set<Integer> tried = new HashSet<>(), refusing = new HashSet<>();
        int refusals = 0, some = Math.min(SPREAD, servers.size()), seen = 0;
        long pause = pauseMs;
        while (true) {
            /* A wish to try again counts from here on, not only once this thread waits. */
            if (tried.isEmpty()) synchronized (lock) { seen = wakes; }
            allowed();
            int server = choose(tried);
            boolean refused = false;
            try {
                byte[] data = unpack(p, load(servers.get(server), p));
                synchronized (lock) { if (faults[server] > 0) --faults[server]; }
                return data;
            } catch (Failure unusable) { throw unusable; }
            catch (BadPiece wrong) { refused = true; }
            catch (IOException silent) { /* the next one */ }
            finish();
            /* Several servers answer, more than once, and none has the piece: waiting does not help. */
            if (refused) {
                refusing.add(server);
                if (++refusals >= Math.max(MIN_REFUSALS, 2 * some) && refusing.size() >= some) throw new Failure(Failure.CORRUPT, path);
            }
            tried.add(server);
            synchronized (lock) { ++faults[server]; }
            if (tried.size() < some) continue;
            tried.clear();
            pause = rest(pause, seen) ? pauseMs : Math.min(longestPauseMs, 2 * pause);
        }
    }

    /** The server with the fewest failures; equal ones take turns, among the first few of Steam's order. */
    private int choose(Set<Integer> tried) {
        synchronized (lock) {
            int least = Integer.MAX_VALUE;
            for (int i = 0; i < faults.length; ++i) if (!tried.contains(i)) least = Math.min(least, faults[i]);
            List<Integer> best = new ArrayList<>();
            for (int i = 0; i < faults.length && best.size() < SPREAD; ++i) if (!tried.contains(i) && faults[i] == least) best.add(i);
            return best.get((turn++ & 0x7FFFFFFF) % best.size());
        }
    }

    /** Throws when the run ends. */
    private void finish() throws Failure {
        check();
        synchronized (lock) { if (failure != null) throw failure; }
    }

    private void allowed() throws IOException {
        finish();
        if (network.allowed()) return;
        synchronized (lock) { ++waiting; show(); }
        try {
            while (true) {
                int seen;
                synchronized (lock) { seen = wakes; }
                if (network.allowed()) return;
                sleep(ALLOWED_POLL_MS, seen);
                finish();
            }
        }
        finally { synchronized (lock) { --waiting; show(); } }
    }

    /** true when tryNow() ended the wait. */
    private boolean rest(long ms, int seen) throws IOException {
        boolean asked;
        synchronized (lock) { ++waiting; show(); }
        try { asked = sleep(ms, seen); }
        finally { synchronized (lock) { --waiting; show(); } }
        finish();
        return asked;
    }

    private boolean sleep(long ms, int seen) {
        long end = System.nanoTime() + ms * 1000000L;
        synchronized (lock) {
            for (long left; !stopped && failure == null && wakes == seen && (left = (end - System.nanoTime()) / 1000000L) > 0; ) {
                try { lock.wait(left); } catch (InterruptedException e) { stopped = true; }
            }
            return wakes != seen;
        }
    }

    /** What the player is told: a wait only when nothing moves. With the lock held. */
    private void show() {
        if (waiting == 0 || waiting < working) { state = silent ? State.NO_ANSWER : State.FETCHING; return; }
        silent = network.allowed();
        state = silent ? State.NO_ANSWER : State.NOT_ALLOWED;
    }

    /** The server answered, but not with the piece. */
    private static final class BadPiece extends IOException { BadPiece(String what) { super(what); } }

    private byte[] load(String server, Piece p) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(server + "/depot/" + p.depot.id + "/chunk/" + p.sha).openConnection();
        connection.setConnectTimeout(timeoutMs);
        connection.setReadTimeout(timeoutMs);
        connection.setUseCaches(false);
        connection.setInstanceFollowRedirects(false);
        open.add(connection);
        boolean whole = false;
        try {
            finish();
            int code = connection.getResponseCode();
            if (code >= 500 || code == 408 || code == 429) throw new IOException("a server is busy: " + code);
            if (code != 200) throw new BadPiece("a server has no such piece: " + code);
            byte[] data = new byte[p.packed];
            try (InputStream in = connection.getInputStream()) {
                int at = 0;
                long end = System.nanoTime() + pieceMs * 1000000L;
                for (int n; at < data.length && (n = in.read(data, at, data.length - at)) > 0; ) {
                    at += n;
                    if (at < data.length && System.nanoTime() - end > 0) throw new IOException("a server is too slow");
                }
                if (at < data.length) throw new IOException("a piece was cut off");
                if (in.read() >= 0) throw new BadPiece("a piece is too long");
            }
            whole = true;
            return data;
        } finally {
            open.remove(connection);
            if (!whole) connection.disconnect();   /* a whole answer leaves the connection for the next piece */
        }
    }

    /** Decrypts and unpacks a piece and compares it with its checksum. */
    static byte[] unpack(Piece p, byte[] raw) throws IOException {
        byte[] plain;
        try {
            SecretKeySpec key = new SecretKeySpec(p.depot.key, "AES");
            Cipher first = Cipher.getInstance("AES/ECB/NoPadding"), rest = Cipher.getInstance("AES/CBC/PKCS5Padding");
            first.init(Cipher.DECRYPT_MODE, key);
            if (raw.length < 32) throw new BadPiece("a piece is too short");
            rest.init(Cipher.DECRYPT_MODE, key, new IvParameterSpec(first.doFinal(raw, 0, 16)));
            plain = rest.doFinal(raw, 16, raw.length - 16);
        } catch (GeneralSecurityException e) { throw new BadPiece("a piece cannot be decrypted"); }
        byte[] data = new byte[p.size];
        int at = 0;
        try {
            if (starts(plain, "VSZa")) {   /* and a checksum; behind it that again, the size and "zsv" */
                if (plain.length < 23) throw new BadPiece("a piece is too short");
                at = Zstandard.unpack(plain, 8, plain.length - 15, data);
            } else if (starts(plain, "VZa")) {   /* a checksum or a time, then LZMA's own properties; behind it a checksum, the size and "zv" */
                if (plain.length < 22) throw new BadPiece("a piece is too short");
                int window = 0;
                for (int i = 0; i < 4; ++i) window |= (plain[8 + i] & 255) << 8 * i;
                try (LZMAInputStream lzma = new LZMAInputStream(new ByteArrayInputStream(plain, 12, plain.length - 22), p.size, plain[7], window)) {
                    for (int n; at < data.length && (n = lzma.read(data, at, data.length - at)) > 0; ) at += n;
                }
            } else if (starts(plain, "PK\3\4")) {
                try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(plain))) {
                    if (zip.getNextEntry() == null) throw new BadPiece("a piece in an unknown form");
                    for (int n; at < data.length && (n = zip.read(data, at, data.length - at)) > 0; ) at += n;
                }
            } else throw new BadPiece("a piece in an unknown form");
        } catch (BadPiece known) { throw known; }
        catch (IOException | IllegalArgumentException e) { throw new BadPiece("a piece cannot be unpacked"); }
        if (at != data.length || !hex(sha().digest(data)).equals(p.sha)) throw new BadPiece("a piece does not match its checksum");
        return data;
    }

    private static boolean starts(byte[] data, String with) {
        if (data.length < with.length()) return false;
        for (int i = 0; i < with.length(); ++i) if (data[i] != with.charAt(i)) return false;
        return true;
    }

    /* ---------------------------------------------- the device; tests replace these */

    long free(File folder) { return Storage.free(folder); }

    void write(File file, long offset, byte[] data) throws IOException {
        try (RandomAccessFile out = new RandomAccessFile(file, "rw")) {
            out.seek(offset);
            out.write(data);
        }
    }

    /* -------------------------------------------------------------- helpers */

    static MessageDigest sha() {
        try { return MessageDigest.getInstance("SHA-1"); }
        catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    static String hex(byte[] bytes) {
        char[] out = new char[2 * bytes.length];
        for (int i = 0; i < bytes.length; ++i) {
            out[2 * i] = Character.forDigit(bytes[i] >> 4 & 15, 16);
            out[2 * i + 1] = Character.forDigit(bytes[i] & 15, 16);
        }
        return new String(out);
    }

    static String lower(String path) { return path.toLowerCase(Locale.ROOT); }
}
