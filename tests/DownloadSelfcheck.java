package port.launcher;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import in.dragonbra.javasteam.enums.EDepotFileFlag;
import in.dragonbra.javasteam.steam.cdn.Server;
import in.dragonbra.javasteam.types.ChunkData;
import in.dragonbra.javasteam.types.DepotManifest;
import in.dragonbra.javasteam.types.FileData;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.json.JSONObject;
import org.tukaani.xz.LZMA2Options;
import org.tukaani.xz.LZMAOutputStream;

/** Download against content servers on this machine that break, stall and lie, and SteamDepot's choice of files. */
final class DownloadSelfcheck {
    private static int checks, failures, number;
    private static File root;

    private static void check(boolean condition, String what) {
        ++checks;
        if (!condition) { ++failures; System.out.println("FAIL " + what); }
    }

    /* ------------------------------------------------------ an invented game */

    /** The same for the same seed, also in another process. */
    private static final class Game {
        final Map<String, byte[]> files = new HashMap<>();
        final Map<String, byte[]> packed = new ConcurrentHashMap<>();
        final List<Download.Item> items = new ArrayList<>();
        final Download.Depot depot = new Download.Depot(481, bytes(new Random(1), 32)), other = new Download.Depot(482, bytes(new Random(2), 32));
        long size;
        int pieces;

        void add(String path, byte[] data, int piece, Download.Depot from) throws Exception {
            List<Download.Piece> list = new ArrayList<>();
            for (int at = 0; at < data.length; at += piece) {
                byte[] part = Arrays.copyOfRange(data, at, Math.min(data.length, at + piece));
                byte[] sent = pack(part, from.key, "zip");
                String sha = Download.hex(Download.sha().digest(part));
                packed.putIfAbsent(from.id + "/" + sha, sent);
                sent = packed.get(from.id + "/" + sha);
                list.add(new Download.Piece(from, sha, at, part.length, sent.length));
                ++pieces;
            }
            files.put(path, data);
            size += data.length;
            items.add(new Download.Item(path, data.length, list));
        }
    }

    private static Game game(int large) throws Exception {
        Game g = new Game();
        Random random = new Random(7);
        g.add("Data/Large.pak", bytes(random, large * 1000 + 123), 1000, g.depot);
        g.add("Data/Text/en.txt", "the same words ".getBytes(StandardCharsets.UTF_8), 1000, g.depot);
        g.add("Data/Text/copy.txt", "the same words ".getBytes(StandardCharsets.UTF_8), 1000, g.depot);
        g.add("Data/empty.txt", new byte[0], 1000, g.depot);
        g.add("Engine/other depot.bin", bytes(random, 5500), 1000, g.other);
        return g;
    }

    private static byte[] bytes(Random random, int n) { byte[] b = new byte[n]; random.nextBytes(b); return b; }

    /** words(), packed by the original Zstandard with its levels 1 and 19. */
    private static final String[] ZSTANDARD = {
        "KLUv/WC4Cl0bALYcRBiQJW0DAMiqFkEA2NDf7o5b2b1ps8zczWJEADsANwBHL5pyvbLtGZZtYUqherEqnbYZOYOc06sRkS0Kg5zBDPyn14oXgxwBwgBAEAQU"
            + "hoLCCCgMqWmPgQGBGOQIU8QYGAjClGQz+yaemWKKKVU2NE3vaolBDqKuGOTgXRZlZaHmGZGKQQ7ifXLo0nj3K01T7+4oF0356uHZupRlFIOcvix90vWbtps+"
            + "9BKS4n+jmt0xC+lXdbvc3bJzTU3Xbq2ymu7vUr+3urhGZb+JQc7TbLi/MGVtfysKI6AwCFP0LJPWXGhZm3iLmrh4PpseKtqWi66ahGl7FKYcqc+0rG4g0Fqq"
            + "kxR/62mriq5HSc55c+0OgVmoscpMZZBkmQMxBB1Jg6rqARHkRIbZ0CRJB6mIEm5HKaV5fxIA0kgKQMfQ7m8AxvsmeB4uMUOhCK4/FmV/XrU3QbUnS4bTS0y9"
            + "bWKZJhEKbcFwa03WZpbV0V+6+jFHTCWRvrhN4OPJNJKubATnE1BXP2sCH4g1nGSSR3YFRvpBLHTKeC2Ftap8zIh9fRmSdVszCHKhjRyV9RU6yQXfjNrVw0HG"
            + "ReQynIgmWv+hlCFgNIP8EWsKZQx8ThCyUVyvPtRyuWck2IqFdWMuA3t5JIO98ciLH2l81AZlnVngHclFeqMRe3F4VDtegvYY/msBjv/xSBjZq7GAiTabl2BN"
            + "0BToBuw3CAz9ifFEVLTg52BVydeR1HjGDF7+3IA3622BRMNVhYG1I4HxCGfSO4uAYvi9Ha9ZG1hKSAwCECs62TDXW4ANNtSL6yCv7eQLgNtCNvEvj549lGJB"
            + "8EN8Zl7wnsmA6Ab7ikcEPYxx/j4qrQLeVKGhXn0lO+uXpOOYNUIV0o1zLGTFRjq78cdgH3L6rhsGupkyYTWbDJmHKSCxbeG24RwG9vFXDg9eRBjZJl7bVkQp"
            + "jOfbkSVyywE/6dtCghqUEZQRDdFAr92hO2KR5pbirv0dgyL78aKD8rK74Rd45EvZmeAphg52PGUCYBmSJe2ZuaLlTIK6nMH9xdWpdgtwuozGQScB+OKybhiv"
            + "YAiA8DyB2ApxYKdwQxzn4i++OG5ICmqQ2kqECh2PytbkmgZy3sC5GTkH3QG2JdkHFJz4zE5f6lE6fozAWm2Jc4jwQOJvHIdnEm0V",
        "KLUv/WC4Cn0WABbYNRSgWxsA7XYXvx8AbqTklimTR/0TBjkALAAsAHbyYbl4ZaNhj1pDcsp4NXOyJbNVREiDY6EI0D6PVkYMAgJA48EoEBiL28lCItAAFAwO"
            + "QCGxGAAUh62zj7VH2Nb3F3WGrdp5Z+MquyL6yOdTdpKKWJVpudBZZM9rNyIi+ZXPqIgM5ovN97n7UPGkxMo2y1qy61NiGpd+d0P+Wqv5atoMzc5ENx+dXZ1V"
            + "5rXrlwFk1F+uxan5vOjKXkRib1TVmxHbpT49F4vEhlSajlzPi5ll5kdy4v1qsvQJgQOooYqMtTEhCAKRIJXeeTEIw4KEaGLJULCg6TIlc42dUsJvNDn8/58q"
            + "j8mUbxISHf06SruVS+AwuvVFx/IAxb+RumO4pO7ApIpUCZxj8R0iii3TIbIj1o7RCBNZRTAXaT6aZt3fGTFBPpbRFrP/E9F6XaIPhuaBUYnIZzmielKc1F0g"
            + "Q395M2Cr9yEYWAwgqR6c+unwOa8tWWR50v8wBVeQtNDXuHupJewSk1Qrt7VlHPbhpyzMCaLFmdpfpaDqaPQhqy5jZg1mMcSMSL/JLRKtaC/WJ3kPHGg+YCro"
            + "/6vrwCeYtDygCqFDJkqkGOVqy+Ge1zczMlRJVEqKHdRE6nZWIgyaG4UgquezwLWo/vj0zyJ+QswHGQm++YVqN7AVSac4tGfrbfyCHltlSTOr7E50uo6vQgJn"
            + "mXOwMXXyxOOryeaB78CO3Mznb34gLQLhtC9E7g4yZolMS4fPqN2m5lDzc+ssk9eSl2AGUX4/KBy3UQRZAOyasSxv3+zB/xPWi4NkHF6TPCyuKWr6OGFu2/QW"
            + "vDT7MxRa+bKQK9dpNMg6esTBFroqxLi1oay9k14laFeze8NO/oOyjEti0PkxShpeyzEUB7nZKGbsiDXMLUCY1S7CWA2qM/X0PIXhGwIeq3k5Tkoi3EgU6sm6"
            + "ytvgGYQqsFYB"};

    private static byte[] words() {
        Random random = new Random(11);
        String[] words = {"the ", "same ", "words ", "come ", "back ", "in ", "another ", "order "};
        StringBuilder text = new StringBuilder();
        while (text.length() < 3000) {
            text.append(words[random.nextInt(8)]);
            if (random.nextInt(6) == 0) text.append(random.nextInt(100000)).append(' ');
        }
        return text.substring(0, 3000).getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] pack(byte[] part, byte[] key, String form) throws Exception {
        ByteArrayOutputStream plain = new ByteArrayOutputStream();
        if ("lzma".equals(form)) {
            plain.write("VZa1234".getBytes(StandardCharsets.US_ASCII));
            LZMA2Options how = new LZMA2Options();
            how.setDictSize(1 << 16);
            plain.write((how.getPb() * 5 + how.getLp()) * 9 + how.getLc());
            plain.write(new byte[] {0, 0, 1, 0});
            LZMAOutputStream lzma = new LZMAOutputStream(plain, how, false);
            lzma.write(part);
            lzma.finish();
            plain.write("12341234zv".getBytes(StandardCharsets.US_ASCII));
        } else if (form.startsWith("zstandard")) {
            plain.write("VSZa1234".getBytes(StandardCharsets.US_ASCII));
            plain.write(Base64.getDecoder().decode(ZSTANDARD[form.endsWith("1") ? 0 : 1]));
            plain.write("123412341234zsv".getBytes(StandardCharsets.US_ASCII));
        } else
        if ("zip".equals(form)) {
            try (ZipOutputStream zip = new ZipOutputStream(plain)) {
                ZipEntry entry = new ZipEntry("z");
                entry.setTime(0);
                zip.putNextEntry(entry);
                zip.write(part);
            }
        } else { plain.write(form.getBytes(StandardCharsets.US_ASCII)); plain.write(part); }
        byte[] start = bytes(new Random(3), 16);
        SecretKeySpec aes = new SecretKeySpec(key, "AES");
        Cipher first = Cipher.getInstance("AES/ECB/NoPadding"), rest = Cipher.getInstance("AES/CBC/PKCS5Padding");
        first.init(Cipher.ENCRYPT_MODE, aes);
        rest.init(Cipher.ENCRYPT_MODE, aes, new IvParameterSpec(start));
        ByteArrayOutputStream sent = new ByteArrayOutputStream();
        sent.write(first.doFinal(start));
        sent.write(rest.doFinal(plain.toByteArray()));
        return sent.toByteArray();
    }

    /* ----------------------------------------------------- a content server */

    private interface Fault { /** true when it has answered, or not answered, in its own way. */ boolean answer(HttpExchange x, String name, byte[] right) throws Exception; }

    private static final class FakeServer implements AutoCloseable {
        final HttpServer http;
        final ExecutorService threads = Executors.newCachedThreadPool();
        final AtomicInteger asked = new AtomicInteger(), sent = new AtomicInteger();
        final Map<String, Integer> times = new ConcurrentHashMap<>();
        volatile Fault fault;
        volatile int delayMs;

        FakeServer(Game g) throws IOException {
            http = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 50);
            http.setExecutor(threads);
            http.createContext("/", x -> {
                try {
                    asked.incrementAndGet();
                    String[] path = x.getRequestURI().getPath().split("/");   /* "", depot, id, chunk, sha */
                    String name = path[2] + "/" + path[4];
                    times.merge(name, 1, Integer::sum);
                    byte[] right = g.packed.get(name);
                    if (delayMs > 0) Thread.sleep(delayMs);
                    Fault f = fault;
                    if (f != null && f.answer(x, name, right)) return;
                    if (right == null) { x.sendResponseHeaders(404, -1); return; }
                    send(x, right);
                    sent.incrementAndGet();
                } catch (InterruptedException ending) { /* the test is over */ }
                catch (IOException gone) { /* the client left */ }
                catch (Exception e) { throw new IOException(e); }
                finally { x.close(); }
            });
            http.start();
        }
        String address() { return "http://127.0.0.1:" + http.getAddress().getPort(); }
        @Override public void close() { http.stop(0); threads.shutdownNow(); }
    }

    private static void send(HttpExchange x, byte[] data) throws IOException {
        x.sendResponseHeaders(200, data.length);
        x.getResponseBody().write(data);
        x.getResponseBody().close();
    }

    private static class Quick extends Download {
        volatile long free = Long.MAX_VALUE, room = Long.MAX_VALUE;
        volatile int tearList = -1;     /* the append to the list that breaks off in a number */
        Quick(File target, List<Item> items, List<String> servers, Network network) throws Failure {
            super(target, items, servers, network);
            timeoutMs = 1000; pauseMs = 50; longestPauseMs = 200; checkpoint = 20_000;
        }
        @Override long free(File folder) { return free; }
        @Override void append(File file, StringBuilder text, boolean append) throws IOException {
            if (append && tearList >= 0 && tearList-- == 0) {
                super.append(file, new StringBuilder(text.substring(0, text.length() - 1)), true);
                throw new IOException("Input/output error");
            }
            super.append(file, text, append);
        }
        @Override void write(File file, long offset, byte[] data) throws IOException {
            synchronized (this) {
                if (room < data.length) throw new IOException("write failed: ENOSPC (No space left on device)");
                room -= data.length;
            }
            super.write(file, offset, data);
        }
    }

    private static File target() { return new File(new File(root, "" + ++number), "game"); }

    private static Quick download(File target, Game g, FakeServer... servers) throws Failure {
        List<String> names = new ArrayList<>();
        for (FakeServer s : servers) names.add(s.address());
        return new Quick(target, g.items, names, () -> true);
    }

    /** The failure's code, 0 without one. */
    private static int run(Download d) {
        try { d.run(); return 0; }
        catch (Failure f) { return f.code; }
        catch (IOException e) { System.out.println("unexpected: " + e); return -1; }
    }

    private static Thread start(Download d, int[] code) {
        Thread t = new Thread(() -> code[0] = run(d));
        code[0] = -2;
        t.start();
        return t;
    }

    private interface Condition { boolean holds(); }
    private static boolean soon(Condition c) throws InterruptedException {
        for (int i = 0; i < 1000; ++i) { if (c.holds()) return true; Thread.sleep(10); }
        return false;
    }

    private static boolean same(File target, Game g) throws IOException {
        int found = 0;
        for (Map.Entry<String, byte[]> f : g.files.entrySet()) {
            File file = new File(target, f.getKey());
            if (!file.isFile() || !Arrays.equals(Files.readAllBytes(file.toPath()), f.getValue())) return false;
        }
        try (java.util.stream.Stream<java.nio.file.Path> all = Files.walk(target.toPath())) {
            for (Object p : all.toArray()) if (((java.nio.file.Path) p).toFile().isFile() && !((java.nio.file.Path) p).endsWith(".nomedia")) ++found;
        }
        return found == g.files.size() && !Download.begun(target);
    }

    private static File work(File target, String name) { return new File(target.getPath() + Download.FOLDER, name); }

    /* --------------------------------------------------------------- tests */

    static int[] run(File folder) throws Exception {
        root = folder;
        whole();
        broken();
        nowhere();
        lost();
        notAllowed();
        stopped();
        killed();
        damaged();
        full();
        changed();
        packed();
        extras();
        refused();
        chosen();
        voices();
        added();
        servers();
        return new int[] {checks, failures};
    }

    private static void whole() throws Exception {
        Game g = game(200);
        try (FakeServer s = new FakeServer(g)) {
            File target = target();
            target.mkdirs();
            Files.write(new File(target, "old.txt").toPath(), new byte[] {1});
            Quick d = download(target, g, s);
            check(d.total == g.size && d.toFetch < 0, "the size is known before the start");
            check(run(d) == 0 && same(target, g), "a whole download replaces what was there");
            check(d.done == g.size && d.toFetch == 0 && d.checked == g.size, "the counters end at the whole");
            check(new File(target, ".nomedia").isFile(), "the gallery stays out");
            check(s.asked.get() == g.pieces, "every piece is asked for once");
        }
    }

    private static void broken() throws Exception {
        Game g = game(60);
        try (FakeServer bad = new FakeServer(g); FakeServer good = new FakeServer(g)) {
            AtomicInteger n = new AtomicInteger();
            bad.fault = (x, name, right) -> {
                byte[] wrong = right.clone();
                switch (n.getAndIncrement() % 7) {
                    case 0: wrong[wrong.length / 2] ^= 1; send(x, wrong); return true;
                    case 1: x.sendResponseHeaders(200, right.length); x.getResponseBody().write(right, 0, right.length / 2); return true;
                    case 2: x.sendResponseHeaders(503, -1); return true;
                    case 3: send(x, Arrays.copyOf(right, right.length + 16)); return true;
                    case 4: send(x, "<html>sign in to this network</html>".getBytes(StandardCharsets.UTF_8)); return true;
                    case 5: x.getResponseHeaders().add("Location", "http://127.0.0.1:1/"); x.sendResponseHeaders(302, -1); return true;
                    default: return false;
                }
            };
            File target = target();
            check(run(download(target, g, bad, good)) == 0 && same(target, g), "what one server breaks another one has");
            check(bad.asked.get() < good.asked.get(), "a server that fails is asked less");
            bad.fault = (x, name, right) -> {
                x.sendResponseHeaders(200, right.length);
                for (byte b : right) { x.getResponseBody().write(b); x.getResponseBody().flush(); Thread.sleep(20); }
                return true;
            };
            target = target();
            Quick slow = download(target, g, bad, good);
            slow.pieceMs = 200;
            check(run(slow) == 0 && same(target, g), "a server that trickles is passed over");
            bad.fault = (x, name, right) -> { Thread.sleep(5000); return true; };
            target = target();
            long start = System.nanoTime();
            check(run(download(target, g, bad, good)) == 0 && same(target, g), "a server that hangs is passed over");
            check(System.nanoTime() - start < 4_500_000_000L, "without waiting for it");
        }
    }

    private static void nowhere() throws Exception {
        Game g = game(60);
        try (FakeServer a = new FakeServer(g); FakeServer b = new FakeServer(g)) {
            String missing = "481/" + g.items.get(0).pieces.get(30).sha;
            byte[] piece = g.packed.remove(missing);
            File target = target();
            check(run(download(target, g, a, b)) == Failure.CORRUPT && !target.exists() && Download.begun(target), "a piece no server has ends it");
            g.packed.put(missing, piece);
            check(run(download(target, g, a, b)) == 0 && same(target, g), "what came before is used once the piece is there");
            a.fault = (x, name, right) -> { x.sendResponseHeaders(404, -1); return true; };
            b.fault = (x, name, right) -> { x.close(); return true; };
            target = target();
            Quick d = download(target, g, a, b);
            int[] code = {0};
            Thread t = start(d, code);
            Thread.sleep(1500);
            check(t.isAlive(), "one server without it is no proof while the other is silent");
            a.fault = b.fault = null;
            t.join(20000);
            check(code[0] == 0 && same(target, g), "so it is found later");
        }
    }

    private static void lost() throws Exception {
        Game g = game(300);
        try (FakeServer a = new FakeServer(g); FakeServer b = new FakeServer(g)) {
            Fault cut = (x, name, right) -> { x.close(); return true; };
            AtomicInteger n = new AtomicInteger();
            Fault later = (x, name, right) -> n.incrementAndGet() > 40 && cut.answer(x, name, right);
            a.fault = b.fault = later;
            File target = target();
            Quick d = download(target, g, a, b);
            int[] code = {0};
            Thread t = start(d, code);
            check(soon(() -> d.state == Download.State.NO_ANSWER), "a lost network is told");
            long before = d.done;
            boolean steady = true;
            for (int i = 0; i < 300; ++i) { steady &= d.state == Download.State.NO_ANSWER; Thread.sleep(1); }
            check(steady, "every further try alone does not look like progress");
            check(t.isAlive() && d.done == before && before > 0 && before < g.size, "and waited for");
            d.pauseMs = d.longestPauseMs = 60000;
            a.fault = b.fault = null;
            t.join(20000);
            check(code[0] == 0 && same(target, g), "it goes on by itself");

            a.fault = b.fault = cut;
            File second = target();
            Quick slow = download(second, g, a, b);
            slow.pauseMs = slow.longestPauseMs = 60000;
            t = start(slow, code);
            check(soon(() -> slow.state == Download.State.NO_ANSWER), "a long wait");
            a.fault = b.fault = null;
            slow.tryNow();
            t.join(20000);
            check(code[0] == 0 && same(second, g), "ends when the player asks");

            a.fault = b.fault = cut;
            File third = target();
            Quick given = download(third, g, a, b);
            given.pauseMs = given.longestPauseMs = 60000;
            t = start(given, code);
            check(soon(() -> given.state == Download.State.NO_ANSWER), "another long wait");
            given.stop();
            t.join(5000);
            check(!t.isAlive() && code[0] == Failure.CANCELLED, "can be stopped at once");
        }
    }

    private static void notAllowed() throws Exception {
        Game g = game(200);
        try (FakeServer s = new FakeServer(g)) {
            s.delayMs = 5;
            boolean[] wifi = {true};
            File target = target();
            Quick d = new Quick(target, g.items, Collections.singletonList(s.address()), () -> wifi[0]);
            int[] code = {0};
            Thread t = start(d, code);
            check(soon(() -> s.asked.get() > 20), "it runs");
            wifi[0] = false;
            check(soon(() -> d.state == Download.State.NOT_ALLOWED), "without Wi-Fi it waits");
            int asked = s.asked.get();
            Thread.sleep(300);
            check(s.asked.get() == asked && asked < g.pieces, "and asks for nothing");
            wifi[0] = true;
            d.tryNow();
            t.join(20000);
            check(code[0] == 0 && same(target, g), "with Wi-Fi it goes on");
        }
    }

    private static void stopped() throws Exception {
        Game g = game(300);
        try (FakeServer s = new FakeServer(g)) {
            s.delayMs = 5;
            File target = target();
            Quick d = download(target, g, s);
            int[] code = {0};
            Thread t = start(d, code);
            check(soon(() -> d.done > 100_000), "it runs");
            d.stop();
            t.join(5000);
            check(code[0] == Failure.CANCELLED && !target.exists() && Download.begun(target), "a stop leaves no game, but the pieces");
            long kept = d.done;
            int sent = s.asked.get();
            Quick again = download(target, g, s);
            check(run(again) == 0 && same(target, g), "the next run finishes it");
            check(kept > 0 && s.asked.get() - sent < g.pieces - 90, "and fetches only the rest");
            File gone = target();
            Quick first = download(gone, g, s);
            first.stop();
            check(run(first) == Failure.CANCELLED, "a stop before the start counts too");
            Download.discard(gone);
            check(!Download.begun(gone), "giving up removes everything");
        }
    }

    /** The other process of killed(): downloads until it is ended from outside. */
    public static void main(String[] args) throws Exception {
        Game g = game(Integer.parseInt(args[2]));
        new Quick(new File(args[0]), g.items, Collections.singletonList(args[1]), () -> true).run();
    }

    private static void killed() throws Exception {
        Game g = game(1500);
        try (FakeServer s = new FakeServer(g)) {
            s.delayMs = 5;
            File target = target();
            File log = new File(root, "killed.log");
            Process process = new ProcessBuilder(new File(System.getProperty("java.home"), "bin/java").getPath(), "-cp",
                System.getProperty("java.class.path"), "port.launcher.DownloadSelfcheck", target.getPath(), s.address(), "1500")
                .redirectErrorStream(true).redirectOutput(log).start();
            boolean ran = soon(() -> s.sent.get() > 400);
            process.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
            check(ran && !target.exists() && Download.begun(target), "a killed process leaves no game");
            Thread.sleep(200);
            int before = s.asked.get();
            check(before < g.pieces, "it was killed on the way");
            check(Files.readAllLines(work(target, "pieces.txt").toPath()).size() > 200, "pieces are noted during the run");
            s.delayMs = 0;
            Quick d = download(target, g, s);
            check(run(d) == 0 && same(target, g), "the next one finishes the download");
            check(s.asked.get() - before <= g.pieces - 380, "and uses what the first one had: " + (s.asked.get() - before) + " of " + g.pieces);
        }
    }

    private static void damaged() throws Exception {
        Game g = game(100);
        try (FakeServer s = new FakeServer(g)) {
            File target = target();
            Quick d = download(target, g, s);
            d.room = g.size - 10_000;
            check(run(d) == Failure.FULL, "a download that ends near its end");
            File large = work(target, "files/Data/Large.pak"), list = work(target, "pieces.txt");
            List<String> lines = Files.readAllLines(list.toPath());
            /* As after an empty battery: the list ends in half a number, one noted piece is not noted and damaged, a file is gone. */
            check(lines.remove("5") && lines.remove("6") && lines.size() > 50, "pieces are noted by number");
            Files.write(list.toPath(), (String.join("\n", lines) + "\n6").getBytes(StandardCharsets.US_ASCII));
            try (RandomAccessFile f = new RandomAccessFile(large, "rw")) { f.seek(6500); f.write(1); f.write(2); f.write(3); }
            Install.delete(work(target, "files/Data/Text"));
            check(run(download(target, g, s)) == 0 && same(target, g), "damage is found and mended");
            String sixth = "481/" + g.items.get(0).pieces.get(6).sha, fifth = "481/" + g.items.get(0).pieces.get(5).sha;
            check(s.times.get(sixth) == 2 && s.times.get(fifth) == 1, "with only the damaged piece fetched again");

            target = target();
            d = download(target, g, s);
            d.tearList = 1;
            check(run(d) == Failure.IO, "a list that cannot be written");
            check(!new String(Files.readAllBytes(work(target, "pieces.txt").toPath()), StandardCharsets.US_ASCII).endsWith("\n"), "is not written to again");
            check(run(download(target, g, s)) == 0 && same(target, g), "and half a number means nothing");

            target = target();
            new File(target.getPath() + Download.FOLDER).mkdirs();
            check(!Download.begun(target), "what is left after the files became the game is no download");

            target = target();
            d = download(target, g, s);
            d.room = g.size - 10_000;
            check(run(d) == Failure.FULL, "another one");
            Files.write(work(target, "pieces.txt").toPath(), new byte[] {0, 0, 0, 10, 0, 'x', 10}, StandardOpenOption.TRUNCATE_EXISTING);
            int asked = s.asked.get();
            check(run(download(target, g, s)) == 0 && same(target, g) && s.asked.get() - asked < 40, "a list of rubbish costs only a check");
        }
    }

    private static void full() throws Exception {
        Game g = game(100);
        try (FakeServer s = new FakeServer(g)) {
            File target = target();
            Quick d = download(target, g, s);
            d.free = 50_000;
            try { d.run(); check(false, "too little space must be refused"); }
            catch (Failure f) { check(f.code == Failure.FULL && f.available == 50_000 && f.required > g.size, "too little space, with both numbers"); }
            check(s.asked.get() == 0, "before anything is fetched");
            d = download(target, g, s);
            d.room = 40_000;
            try { d.run(); check(false, "a full device must end it"); }
            catch (Failure f) { check(f.code == Failure.FULL && f.required > 0 && f.required < g.size + (65L << 20), "a device that fills up"); }
            int asked = s.asked.get();
            d = download(target, g, s);
            d.free = (64L << 20) + g.size - 30_000;
            check(!target.exists() && run(d) == 0 && same(target, g), "goes on with the space for the rest");
            check(s.asked.get() - asked <= g.pieces - 39, "with what it had");
        }
    }

    private static void changed() throws Exception {
        Game old = game(100), now = new Game();
        for (Download.Item i : old.items) if (!i.path.endsWith("copy.txt")) {
            byte[] data = old.files.get(i.path).clone();
            if (i.path.endsWith("Large.pak")) { data = Arrays.copyOf(data, 80_000); data[20_500] ^= 1; }
            now.add(i.path, data, 1000, i.path.startsWith("Engine") ? now.other : now.depot);
        }
        now.add("Data/new.bin", bytes(new Random(9), 3000), 1000, now.depot);
        try (FakeServer first = new FakeServer(old); FakeServer second = new FakeServer(now)) {
            File target = target();
            Quick d = download(target, old, first);
            d.room = old.size - 3000;
            check(run(d) == Failure.FULL, "most of the old version");
            Quick next = download(target, now, second);
            check(run(next) == 0 && same(target, now), "a new version of the game leaves nothing of the old one");
            check(second.asked.get() < 30, "and keeps the pieces that did not change: " + second.asked.get());
        }
    }

    /** The ways in which Steam packs a piece. */
    private static void packed() throws Exception {
        byte[] data = words();
        Download.Depot depot = new Download.Depot(481, bytes(new Random(1), 32));
        for (String form : new String[] {"zip", "lzma", "zstandard 1", "zstandard 19"}) {
            byte[] sent = pack(data, depot.key, form);
            Download.Piece p = new Download.Piece(depot, Download.hex(Download.sha().digest(data)), 0, data.length, sent.length);
            check(sent.length < data.length && Arrays.equals(Download.unpack(p, sent), data), "a piece packed as " + form);
            int kept = 0;
            for (int i = 0; i < 200; ++i) {   /* whatever is in it, a damaged piece is only refused */
                byte[] damaged = form.startsWith("zstandard") ? Base64.getDecoder().decode(ZSTANDARD[form.endsWith("1") ? 0 : 1]) : sent.clone();
                damaged[i * 7 % damaged.length] ^= 1 << i % 8;
                try {
                    if (form.startsWith("zstandard")) Zstandard.unpack(damaged, 0, damaged.length, new byte[data.length]);
                    else if (!Arrays.equals(Download.unpack(p, damaged), data)) ++kept;   /* a time in it matters to nobody */
                } catch (IOException refused) { /* as it should */ }
            }
            check(kept == 0, "a damaged piece packed as " + form);
        }
        byte[] none = pack(new byte[200], depot.key, "VSZa"), other = pack(new byte[200], depot.key, "VZa"), unknown = pack(new byte[200], depot.key, "??");
        int refused = 0;
        for (byte[] sent : new byte[][] {none, other, unknown}) {
            try { Download.unpack(new Download.Piece(depot, Download.hex(Download.sha().digest(data)), 0, 200, sent.length), sent); }
            catch (IOException e) { ++refused; }
        }
        check(refused == 3, "pieces that only begin like packed ones");
    }

    private static void refused() throws Exception {
        Game g = game(1);
        Download.Piece p = g.items.get(0).pieces.get(0);
        Object[][] wrong = {
            {"../out.txt", p.size, p, Failure.UNSAFE}, {"/etc/x", p.size, p, Failure.UNSAFE}, {"a\\..\\..\\b", p.size, p, Failure.UNSAFE},
            {"a", p.size + 1, p, Failure.CORRUPT}, {"a", p.size, new Download.Piece(p.depot, p.sha, 5, p.size, p.packed), Failure.CORRUPT},
            {"a", p.size, new Download.Piece(p.depot, "../../x", 0, p.size, p.packed), Failure.CORRUPT},
            {"a", 1 << 30, new Download.Piece(p.depot, p.sha, 0, 1 << 30, p.packed), Failure.CORRUPT}};
        for (Object[] w : wrong) {
            int code = 0;
            try { new Quick(target(), Collections.singletonList(new Download.Item((String) w[0], (Integer) w[1], Collections.singletonList((Download.Piece) w[2]))),
                Collections.singletonList("http://127.0.0.1:1"), () -> true); }
            catch (Failure f) { code = f.code; }
            check(code == (Integer) w[3], "a list that cannot be right: " + w[0]);
        }
        int code = 0;
        try { new Quick(target(), Arrays.asList(new Download.Item("a/B", 0, Collections.<Download.Piece>emptyList()),
            new Download.Item("A/b", 0, Collections.<Download.Piece>emptyList())), Collections.singletonList("http://127.0.0.1:1"), () -> true); }
        catch (Failure f) { code = f.code; }
        check(code == Failure.CORRUPT, "two files that are one");
        check(new Download.Depot(5, new byte[] {42, 42}).toString().equals("depot 5"), "a key is in no text");
    }

    /* ---------------------------------------------------- Steam's own lists */

    private static FileData file(String name, int size, EDepotFileFlag... flags) {
        List<ChunkData> chunks = new ArrayList<>();
        /* Steam does not promise an order. */
        for (int at = size - 1 - (size - 1) % 10; size > 0 && at >= 0; at -= 10) chunks.add(new ChunkData(new byte[20], 0, at, 7, Math.min(10, size - at)));
        EnumSet<EDepotFileFlag> set = EnumSet.noneOf(EDepotFileFlag.class);
        set.addAll(Arrays.asList(flags));
        return new FileData(name, new byte[20], chunks, set, size, new byte[20], null);
    }

    private static DepotManifest manifest(FileData... files) {
        DepotManifest m = new DepotManifest();
        m.setFiles(new ArrayList<>(Arrays.asList(files)));
        return m;
    }

    private static Spec.Part part() {
        Spec.Part part = new Spec.Part();
        part.marker = "Data/Maps/";
        part.required.addAll(Arrays.asList("Data/Maps/", "Data/main.pak"));
        part.needed.add(new Glob("Data/"));
        return part;
    }

    private static void chosen() throws Exception {
        List<Download.Depot> keys = Arrays.asList(new Download.Depot(1, new byte[32]), new Download.Depot(2, new byte[32]));
        SteamDepot.Plan plan = new SteamDepot.Plan();
        SteamDepot.choose(plan, Arrays.asList(
            manifest(file("Game\\Data", 0, EDepotFileFlag.Directory), file("Game\\Data\\main.pak", 25), file("Game\\Data\\Maps\\one.map", 10),
                file("Game\\Bin\\game.exe", 50), file("readme.txt", 5), file("Game\\Data\\link", 0, EDepotFileFlag.Symlink)),
            manifest(file("game\\DATA\\maps\\Two.map", 3), file("Game\\data\\MAIN.pak", 12))), keys, Arrays.asList(null, null), part(), false);
        Map<String, Download.Item> items = new HashMap<>();
        for (Download.Item i : plan.items) items.put(i.path, i);
        check(items.keySet().equals(new java.util.HashSet<>(Arrays.asList("Data/main.pak", "Data/Maps/one.map", "Data/Maps/Two.map"))),
            "only what the part needs, from its folder, each folder spelled one way: " + items.keySet());
        check(items.get("Data/main.pak").size == 12 && items.get("Data/main.pak").pieces.get(0).depot.id == 2
            && items.get("Data/Maps/one.map").pieces.get(0).depot.id == 1, "a later depot's file wins, with its own key");
        SteamDepot.Plan named = new SteamDepot.Plan();
        SteamDepot.choose(named, Collections.singletonList(manifest(file("Data\\Maps\\one.map", 10), file("data\\main.pak", 5), file("DATA\\x", 5))),
            keys.subList(0, 1), Collections.singletonList(null), part(), false);
        SteamDepot.Plan less = new SteamDepot.Plan();
        Spec.Part few = part();
        few.needed.clear();
        few.needed.addAll(Arrays.asList(new Glob("Data/main.pak"), new Glob("Data/Maps/Two.map")));
        few.required.remove("Data/Maps/");
        SteamDepot.choose(less, Collections.singletonList(manifest(file("Data\\Maps\\one.map", 10), file("data\\main.pak", 5))),
            keys.subList(0, 1), Collections.singletonList(null), few, false);
        check(paths(named).contains("Data/main.pak") && paths(less).equals("[Data/main.pak]"), "a folder's spelling does not depend on the choice: " + paths(less));
        check(items.get("Data/main.pak").pieces.get(1).offset == 10 && plan.size == 25 && plan.packed == 28, "pieces in order, sizes of what is chosen");
        new Quick(target(), plan.items, Collections.singletonList("http://127.0.0.1:1"), () -> true);
        DepotManifest[] wrong = {manifest(file("Data\\main.pak", 5)), manifest(file("..\\x", 5)),
            manifest(file("Data\\main.pak", 5), file("Data\\Maps", 0, EDepotFileFlag.Directory))};
        for (int i = 0; i < wrong.length; ++i) {
            int code = 0;
            try { SteamDepot.choose(new SteamDepot.Plan(), Collections.singletonList(wrong[i]), keys, Collections.singletonList(null), part(), false); }
            catch (Failure f) { code = f.code; }
            check(code == (i == 1 ? Failure.UNSAFE : Failure.NOT_FOUND), "a depot without the game, or with a path out of it, or with an empty folder: " + i);
        }
        check(SteamDepot.depots(null, "first", "game").isEmpty(), "no download without app.steam.depots");
        SteamDepot.Plan steam = new SteamDepot.Plan();
        steam.manifests.put(481, "9578530142956710099");
        steam.manifests.put(482, "5");
        check(SteamDepot.tested(null).isEmpty() && SteamDepot.untested(Collections.emptyMap(), steam).isEmpty(), "no tested version, no warning");
        check(SteamDepot.untested(Collections.singletonMap(481, "9578530142956710099"), steam).isEmpty(), "the tested version, the other depot not compared");
        check("481:9578530142956710099,482:5".equals(SteamDepot.untested(Collections.singletonMap(482, "4"), steam)), "one depot has another version");
    }

    private static SteamVoices choice() {
        SteamVoices v = new SteamVoices("English", "", "language");
        v.packs.add(new SteamVoices.Pack("FR", "French", "Data/Voices/French(France)/", 10, 3));
        v.packs.add(new SteamVoices.Pack("ES", "Spanish", "Data/Voices/Spanish(Mexico)/", 10, 4));
        return v;
    }

    /** Which files the chosen voices bring. */
    private static void voices() throws Exception {
        SteamVoices v = choice();
        check(SteamVoices.ids(v.pick(Arrays.asList("ES", "XX", "FR"))).toString().equals("[FR, ES]"), "packs in their own order, unknown ones left out");
        check(SteamVoices.depots(Arrays.asList(1, 2), v.packs).toString()
            .equals("{1=null, 2=null, 3=[Data/Voices/French(France)/], 4=[Data/Voices/Spanish(Mexico)/]}"), "all of the game's depots, only a folder of the others");
        List<Download.Depot> keys = Arrays.asList(new Download.Depot(1, new byte[32]), new Download.Depot(4, new byte[32]));
        DepotManifest base = manifest(file("Game\\Data\\main.pak", 25), file("Game\\Data\\Maps\\one.map", 10)),
            spanish = manifest(file("Game\\DATA\\Voices\\Spanish(Mexico)\\a.bnk", 7), file("Game\\DATA\\Voices\\Spanish(Spain)\\a.bnk", 8),
                file("Game\\Online\\a.bnk", 9), file("Game\\Data\\main.pak", 3));
        List<String> only = Collections.singletonList("Data/Voices/Spanish(Mexico)/");
        SteamDepot.Plan whole = new SteamDepot.Plan(), alone = new SteamDepot.Plan();
        SteamDepot.choose(whole, Arrays.asList(base, spanish), keys, Arrays.asList(null, only), part(), false);
        check(paths(whole).equals("[Data/Maps/one.map, Data/Voices/Spanish(Mexico)/a.bnk, Data/main.pak]") && whole.size == 42,
            "the game with one pack, nothing else of its depot: " + paths(whole));
        SteamDepot.choose(alone, Collections.singletonList(spanish), keys.subList(1, 2), Collections.singletonList(only), part(), true);
        check(paths(alone).equals("[DATA/Voices/Spanish(Mexico)/a.bnk]") && alone.size == 7 && alone.items.get(0).pieces.get(0).depot.id == 4,
            "only the pack, for a game that is there: " + paths(alone));
        DepotManifest twice = manifest(file("Extra\\Old\\Data\\Voices\\Spanish(Mexico)\\a.bnk", 1), file("Game\\Data\\Voices\\Spanish(Mexico)\\a.bnk", 7));
        SteamDepot.Plan upper = new SteamDepot.Plan();
        SteamDepot.choose(upper, Collections.singletonList(twice), keys.subList(1, 2), Collections.singletonList(only), part(), true);
        check(paths(upper).equals("[Data/Voices/Spanish(Mexico)/a.bnk]") && upper.size == 7, "the uppermost of two folders of that name: " + upper.size);
        for (boolean adding : new boolean[] {false, true}) {
            int code = 0;
            try {
                SteamDepot.choose(new SteamDepot.Plan(), adding ? Collections.singletonList(base) : Arrays.asList(base, base), keys,
                    adding ? Collections.singletonList(only) : Arrays.asList(null, only), part(), adding);
            } catch (Failure f) { code = f.code; }
            check(code == Failure.NOT_FOUND, "a depot without the pack is refused, adding " + adding);
        }
    }

    private static String paths(SteamDepot.Plan plan) {
        java.util.TreeSet<String> paths = new java.util.TreeSet<>();
        for (Download.Item i : plan.items) paths.add(i.path);
        return paths.toString();
    }

    private static String tree(File folder) throws IOException {
        java.util.TreeSet<String> all = new java.util.TreeSet<>();
        try (java.util.stream.Stream<java.nio.file.Path> files = Files.walk(folder.toPath())) {
            for (Object p : files.toArray()) {
                File f = ((java.nio.file.Path) p).toFile();
                if (f.isFile()) all.add(folder.toPath().relativize(f.toPath()).toString().replace('\\', '/') + ":" + Download.hex(Download.sha().digest(Files.readAllBytes(f.toPath()))));
            }
        }
        return all.toString();
    }

    private static void write(File game, String path, String text) throws IOException {
        File file = new File(game, path);
        file.getParentFile().mkdirs();
        Files.write(file.toPath(), text.getBytes(StandardCharsets.UTF_8));
    }

    /** Packs that join a game which is there, and leave it. */
    private static void added() throws Exception {
        SteamVoices v = choice();
        Game g = new Game();
        Random random = new Random(9);
        g.add("Data/Voices/French(France)/a.bnk", bytes(random, 5500), 1000, g.depot);
        g.add("Data/Voices/French(France)/b.wad", bytes(random, 60_123), 1000, g.depot);
        g.add("Data/Voices/Spanish(Mexico)/a.bnk", bytes(random, 7700), 1000, g.other);
        File game = target();
        /* The player's folder spells a name in another way. */
        write(game, "DATA/main.pak", "the game");
        write(game, "DATA/voices/English/a.bnk", "English");
        final String before = tree(game);
        File real = SteamVoices.onDisk(game, "Data/Voices/ENGLISH/");
        check(real != null && real.getPath().endsWith("DATA" + File.separator + "voices" + File.separator + "English")
            && SteamVoices.onDisk(game, "Data/Voices/French(France)/") == null, "a folder is moved by its name on the disk: " + real);
        File other = new File(new File(game, "data"), "VOICES");
        check(SteamVoices.spelled(other).getPath().endsWith(game.getName() + File.separator + "DATA" + File.separator + "voices")
            && SteamVoices.spelled(new File(game, "none/Sub")).getPath().endsWith("none" + File.separator + "Sub"), "the path of the game itself too: " + SteamVoices.spelled(other));
        File beside = SteamVoices.target(game);
        check(SteamVoices.game(beside).equals(game) && !beside.equals(game) && v.there(game).isEmpty(), "no pack is there");
        final boolean[] dies = {true};
        class Packs extends Quick {
            Packs(FakeServer s, List<Download.Item> items) throws Failure { super(beside, items, Collections.singletonList(s.address()), () -> true); }
            @Override void commit(File files, File target) throws IOException {
                if (dies[0]) {   /* the app ends after the first of two */
                    SteamVoices.place(files, game, v.packs.subList(0, 1));
                    throw new Failure(Failure.IO, "ended");
                }
                SteamVoices.place(files, game, v.packs.subList(1, 2));
            }
        }
        try (FakeServer s = new FakeServer(g)) {
            Quick stopped = new Packs(s, g.items);
            s.delayMs = 20;
            int[] code = new int[1];
            Thread t = start(stopped, code);
            check(soon(() -> s.sent.get() > 5), "packs are on their way");
            stopped.stop();
            t.join();
            s.delayMs = 0;
            check(code[0] == Failure.CANCELLED && tree(game).equals(before) && Download.begun(beside), "a stop leaves the game as it was");
            check(Download.occupied(beside, g.items) == Download.occupied(beside) && Download.occupied(beside, g.items.subList(2, 3)) <= 7700,
                "what is there of one choice is not of use for another");
            check(run(new Packs(s, g.items)) == Failure.IO && SteamVoices.ids(v.there(game)).toString().equals("[FR]"), "one pack is whole, the other is not there");
            dies[0] = false;
            int asked = s.asked.get();
            check(run(new Packs(s, g.items.subList(2, 3))) == 0 && s.asked.get() == asked, "the other follows without fetching it again");
        }
        check(SteamVoices.ids(v.there(game)).toString().equals("[FR, ES]") && !Download.begun(beside) && !beside.exists(), "both are there, nothing is left beside the game");
        for (Map.Entry<String, byte[]> f : g.files.entrySet())
            check(Arrays.equals(Files.readAllBytes(Install.child(game, f.getKey()).toPath()), f.getValue()), "right: " + f.getKey());
        check(new File(game, "DATA/voices").list().length == 3 && game.list().length == 1, "in the folders the game has, whatever their spelling");
        check(SteamVoices.size(game, v.packs) == g.size && SteamVoices.size(game, v.packs.subList(1, 2)) == 7700, "the size of packs");

        /* A pack that came in another way meanwhile stays; an empty folder is no pack. */
        File files = new File(game.getPath() + "-other");
        write(files, "Data/Voices/French(France)/a.bnk", "other");
        SteamVoices.place(files, game, v.packs.subList(0, 1));
        check(new File(files, "Data/Voices/French(France)/a.bnk").isFile(), "a pack that is there is not replaced");
        SteamVoices.remove(game, v.packs.subList(0, 1));
        check(SteamVoices.ids(v.there(game)).toString().equals("[ES]") && !SteamVoices.untidy(game), "one pack is deleted, and nothing waits beside the game");
        check(new File(game, "DATA/voices/French(France)").mkdir() && v.there(game).size() == 1, "an empty folder is no pack");
        SteamVoices.place(files, game, v.packs.subList(0, 1));
        check(v.there(game).size() == 2, "and makes way for one");
        SteamVoices.remove(game, v.packs);
        SteamVoices.remove(game, v.packs);
        check(tree(game).equals(before), "without packs the game is as it was");

        write(files, "Data/Voices/French(France)/a.bnk", "other");
        int code = 0;
        try { SteamVoices.place(files, new File(game.getPath() + "-gone"), v.packs.subList(0, 1)); } catch (Failure f) { code = f.code; }
        check(code == Failure.READ_ONLY && !new File(game.getPath() + "-gone").exists(), "a game that is gone does not begin anew with a pack");
        write(game, "DATA/voices/French(France)", "a file of the player");
        code = 0;
        try { SteamVoices.place(files, game, v.packs.subList(0, 1)); } catch (Failure f) { code = f.code; }
        SteamVoices.remove(game, v.packs);
        File own = new File(game, "DATA/voices/French(France)");
        check(code == Failure.READ_ONLY && own.isFile() && own.length() == 20, "a file with the name of a pack is neither replaced nor deleted");
        check(own.delete(), "the file is gone again");
        File old = new File(game.getPath() + ".voices.old/0");
        check(old.mkdirs() && SteamVoices.untidy(game), "what an ended app left of deleted packs");
        SteamVoices.tidy(game, v.packs);
        check(!SteamVoices.untidy(game) && tree(game).equals(before), "is tidied up");
    }

    /** An add-on with its own licence and the player's saved games, and a language that lies beside the game's files. */
    private static void extras() throws Exception {
        JSONObject steam = new JSONObject(("{'appId': 480, 'licences': {'490': [3, 4, 6]}, 'extras': {'part': 'game', 'base': 'English', 'button': 'More', 'size': 9, 'own': {'file': 'Bin/Version.ini', 'key': 'Country', 'values': {'GER': 'de'}}, 'packs': ["
            + "{'id': 'island', 'title': 'Island', 'addon': true, 'depots': [3, 4], 'path': 'Island/', 'required': ['Island/Bin/main.u', 'Island/Maps/'],"
            + " 'keep': ['Island/Saves/', 'Island/Bin/User.ini'], 'size': 5},"
            + "{'id': 'de', 'title': 'Deutsch', 'depots': [5, 6], 'path': 'languages/de/', 'moved': true, 'size': 6}]}}").replace('\'', '"'));
        SteamVoices v = SteamVoices.of(steam, "main", "game");
        SteamVoices.Pack island = v.packs.get(0), german = v.packs.get(1);
        check(v.extras && v.size == 9 && island.addon && !german.addon && german.moved && SteamVoices.of(steam, "main", "other") == null, "add-ons and languages of a part");
        check(SteamVoices.depots(Arrays.asList(1), v.packs).toString().equals("{1=null, 3=[Island/], 4=[Island/], 5=[], 6=[]}")
            && SteamVoices.moved(v.packs).toString().equals("{5=languages/de/, 6=languages/de/}")
            && SteamVoices.musts(v.packs).toString().equals("[Island/Bin/main.u, Island/Maps/, languages/de/]"), "what is asked for");

        /* licences */
        Map<Integer, Boolean> has = new HashMap<>();
        has.put(480, true);
        check(SteamVoices.licences(steam).toString().equals("[480, 490]") && SteamVoices.licence(steam, 4) == 490 && SteamVoices.licence(steam, 5) == 480, "whose licence covers a depot");
        check(SteamVoices.licensed(steam, island, has) == null && SteamVoices.licensed(steam, german, has), "an answer that says nothing of an app");
        has.put(490, false);
        check(!SteamVoices.licensed(steam, island, has) && SteamVoices.licensed(steam, german, has), "an account without the add-on");
        SteamDownload.Goal goal = new SteamDownload.Goal(null, null, v.packs.subList(1, 2), true, Collections.<SteamVoices.Pack>emptyList());
        Map<Integer, List<String>> depots = goal.depots(steam);
        goal.licensed(steam, has, depots);
        check(depots.keySet().toString().equals("[5]"), "a language comes without what belongs to the add-on: " + depots);
        String told = "";
        try { new SteamDownload.Goal(null, null, v.packs, true, Collections.<SteamVoices.Pack>emptyList()).licensed(steam, has, depots); }
        catch (SteamDownload.NoAccess no) { told = no.code + no.detail; }
        check(told.equals(SteamDownload.Record.NOT_OWNED + "island"), "an add-on the account lacks is named: " + told);

        /* which files */
        Spec.Part part = part();
        part.needed.addAll(Arrays.asList(new Glob("Island/Maps/"), new Glob("Island/Bin/*.u"), new Glob("Bin/*.int")));
        List<Download.Depot> keys = new ArrayList<>();
        for (int id : new int[] {1, 3, 5, 6}) keys.add(new Download.Depot(id, new byte[32]));
        DepotManifest base = manifest(file("Data\\main.pak", 25), file("Data\\Maps\\one.map", 10)),
            addon = manifest(file("Island\\Maps\\two.map", 7), file("Island\\Bin\\main.u", 5), file("Island\\Bin\\game.exe", 50)),
            words = manifest(file("Bin\\Text.int", 3), file("DATA\\sounds.pak", 4), file("Bin\\game.exe", 9)), more = manifest(file("Island\\Bin\\X.u", 1), file("bin\\text.int", 2));
        List<String> below = Collections.singletonList("Island/"), none = Collections.<String>emptyList(), to = Arrays.asList(null, null, "languages/de/", "languages/de/");
        SteamDepot.Plan plan = new SteamDepot.Plan(), language = new SteamDepot.Plan(), both = new SteamDepot.Plan();
        SteamDepot.choose(plan, Arrays.asList(base, addon, words, more), keys, Arrays.asList(null, below, none, none), to, SteamVoices.musts(v.packs), part, false);
        check(paths(plan).equals("[Data/Maps/one.map, Data/main.pak, Island/Bin/main.u, Island/Maps/two.map, languages/de/Bin/Text.int, languages/de/DATA/sounds.pak, languages/de/Island/Bin/X.u]")
            && plan.size == 25 + 10 + 7 + 5 + 2 + 4 + 1, "the game, its add-on and a language in its own folder, no programs: " + paths(plan) + plan.size);
        SteamDepot.choose(language, Arrays.asList(words, more), keys.subList(2, 4), Arrays.asList(none, none), to.subList(2, 4), SteamVoices.musts(v.packs.subList(1, 2)), part, true);
        check(paths(language).equals("[languages/de/Bin/Text.int, languages/de/DATA/sounds.pak, languages/de/Island/Bin/X.u]"), "only a language: " + paths(language));
        SteamDepot.choose(both, Arrays.asList(addon, words), keys.subList(1, 3), Arrays.asList(below, none), to.subList(1, 3), SteamVoices.musts(v.packs), part, true);
        check(both.items.size() == 4, "an add-on and a language for a game that is there: " + paths(both));
        int code = 0;
        try { SteamDepot.choose(new SteamDepot.Plan(), Arrays.asList(manifest(file("Island\\Bin\\main.u", 5))), keys.subList(1, 2), Arrays.asList(below), to.subList(1, 2), SteamVoices.musts(v.packs.subList(0, 1)), part, true); }
        catch (Failure f) { code = f.code; }
        check(code == Failure.NOT_FOUND, "an add-on without what it requires is refused");

        /* the language of the game's own files */
        File copy = target();
        check(v.own(null) == null && v.own(copy) == null && SteamVoices.of(new JSONObject("{\"voices\": {\"part\": \"game\"}}"), "main", "game").own(copy) == null, "no word of a language");
        write(copy, "bin/version.ini", "[Game]\r\nTitle=X\r\ncountry=GER\r\nMore=\r\n");
        check("de".equals(v.own(copy)), "a German copy of a PC game");
        Files.write(new File(copy, "bin/version.ini").toPath(), "\uFEFF[Game]\nCountry=GER \n".getBytes(StandardCharsets.UTF_16LE));
        check("de".equals(v.own(copy)), "the same in UTF-16");
        write(copy, "bin/version.ini", "Country=USA\nOldCountry=GER\n");
        check(v.own(copy) == null, "the base, or a country that nobody knows");

        /* on the device */
        File game = target(), files = target();
        write(game, "Data/main.pak", "the game");
        String before = tree(game);
        String[][] sent = {{"Island/Maps/two.map", "map"}, {"Island/Maps/Deep/three.map", "map"}, {"Island/Bin/main.u", "code"}, {"Island/Bin/Default.ini", "default"},
            {"Island/Bin/User.ini", "Steam's"}, {"Island/Music/a.ogg", "music"}, {"languages/de/Bin/Text.int", "Wort"}};
        for (String[] f : sent) write(files, f[0], f[1]);
        SteamVoices.place(files, game, v.packs);
        check(SteamVoices.ids(v.there(game)).toString().equals("[island, de]") && !new File(files, "Island/Maps").exists(), "an add-on and a language are there");
        write(game, "ISLAND/Saves/1.sav", "saved");
        write(game, "Island/Bin/User.ini", "the player's");
        write(game, "Island/Bin/Log.txt", "the game's");
        check(SteamVoices.size(game, v.packs) == 3 + 3 + 4 + 7 + 5 + 4 + 10, "the player's files do not count: " + SteamVoices.size(game, v.packs));
        SteamVoices.remove(game, v.packs);
        File saved = new File(game, "Island/Saves/1.sav"), user = new File(game, "Island/Bin/User.ini");
        check(v.there(game).isEmpty() && saved.isFile() && user.isFile() && !new File(game, "languages").exists() && !new File(game, "Island/Music").exists()
            && new File(game, "Island/Bin").list().length == 1 && new File(game, "Island").list().length == 2 && !SteamVoices.untidy(game),
            "an add-on goes, the player's files in it stay: " + tree(game));
        final String kept = tree(game);
        for (String[] f : sent) write(files, f[0], f[1]);
        write(game, "island/maps/two.map", "an old one");   /* half an add-on, from the player's folder */
        SteamVoices.place(files, game, v.packs.subList(0, 1));
        check(v.there(game).size() == 1 && new String(Files.readAllBytes(user.toPath()), StandardCharsets.UTF_8).equals("the player's") && saved.isFile()
            && new String(Files.readAllBytes(new File(game, "Island/Maps/two.map").toPath()), StandardCharsets.UTF_8).equals("map"), "it comes back around them: " + tree(game));

        /* the app ends while it is deleted */
        File old = new File(game.getPath() + ".voices.old");
        check(old.mkdirs() && new File(old, "island.leaves").createNewFile() && new File(game, "Island/Maps").renameTo(new File(old, "0")), "half of it has left");
        check(v.there(game).isEmpty() && SteamVoices.untidy(game), "then it is not there any more");
        SteamVoices.tidy(game, v.packs);
        check(tree(game).equals(kept) && !old.exists(), "and the next start ends it: " + tree(game));
        SteamVoices.remove(game, v.packs);
        check(tree(game).equals(kept), "deleting what is not there changes nothing");
        check(saved.delete() && user.delete(), "without anything of the player's");
        SteamVoices.remove(game, v.packs);
        check(tree(game).equals(before) && !new File(game, "Island").exists(), "nothing is left of it");
    }

    private static Server server(String type, String host, Server.ConnectionProtocol protocol, int port, int... apps) {
        Server s = new Server();
        s.setType$javasteam(type);
        s.setHost$javasteam(host);
        s.setVHost$javasteam(host);
        s.setProtocol$javasteam(protocol);
        s.setPort$javasteam(port);
        s.setAllowedAppIds$javasteam(apps);
        return s;
    }

    private static void servers() {
        Server.ConnectionProtocol https = Server.ConnectionProtocol.HTTPS;
        List<Server> usable = SteamDepot.usable(Arrays.asList(server("CDN", "plain", Server.ConnectionProtocol.HTTP, 80), server("SteamCache", "a", https, 443),
            server("CDN", "b", https, 8443), server("OpenCache", "c", https, 443), server("CDN", "d", https, 443, 7), server("CDN", "e", https, 443, 7, 480)), 480);
        List<String> names = new ArrayList<>();
        for (Server s : usable) names.add(SteamDepot.address(s));
        check(names.equals(Arrays.asList("https://a", "https://b:8443", "https://e")), "only HTTPS servers that may be used: " + names);
    }
}
