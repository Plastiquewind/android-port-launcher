package port.launcher;

import in.dragonbra.javasteam.enums.EResult;
import in.dragonbra.javasteam.steam.discovery.ServerRecord;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.security.KeyStoreException;
import java.security.Provider;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import org.bouncycastle.jce.provider.BouncyCastleProvider;

/** The Steam card's logic that runs without a device: how a sign-in is kept, and the texts. */
public final class SteamSelfcheck {
    private static int checks, failures;

    private static void check(boolean condition, String what) {
        ++checks;
        if (!condition) { ++failures; System.out.println("FAIL " + what); }
    }

    /** Stands in for the Android Keystore. */
    private static final class MemoryKeys implements SteamAccount.Keys {
        SecretKey key;
        boolean broken;

        @Override public SecretKey get(boolean create) throws GeneralSecurityException {
            if (broken) throw new KeyStoreException("not now");
            if (key == null && create) {
                KeyGenerator generator = KeyGenerator.getInstance("AES");
                generator.init(256);
                key = generator.generateKey();
            }
            return key;
        }

        int deleted;

        @Override public void delete() { key = null; ++deleted; }
    }

    public static void main(String[] args) throws Exception {
        File folder = new File(args[0]);
        names(folder);
        account(folder);
        servers();
        File clouds = new File(folder, "cloud");
        clouds.mkdirs();
        int[] sync = CloudSyncSelfcheck.run(clouds);
        checks += sync[0];
        failures += sync[1];
        File downloads = new File(folder, "download");
        downloads.mkdirs();
        int[] download = DownloadSelfcheck.run(downloads);
        checks += download[0];
        failures += download[1];
        crypto();
        password();
        texts();
        record(folder);
        System.out.println("Steam: " + checks + " checks, " + failures + " failed");
        System.exit(failures == 0 ? 0 : 1);
    }

    private static String file(File folder) throws IOException {
        return new String(Files.readAllBytes(new File(folder, "steam.properties").toPath()), StandardCharsets.ISO_8859_1);
    }

    /** A server that takes connections and either drops them at once or never answers; counts them. Each has an address of
     *  its own (127.0.0.x), since the library judges servers by address, not by port. */
    private static ServerRecord server(int number, boolean drops, AtomicInteger seen) throws IOException {
        ServerSocket server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0." + number));
        Thread thread = new Thread(() -> {
            List<Socket> open = new ArrayList<>();
            while (true) {
                try {
                    Socket socket = server.accept();
                    seen.incrementAndGet();
                    if (drops) socket.close(); else open.add(socket);
                } catch (IOException closed) { return; }
            }
        });
        thread.setDaemon(true);
        thread.start();
        return ServerRecord.createWebSocketServer("server" + number + ":" + server.getLocalPort());
    }

    /** Names for those servers: looking up the name of a bare address can take many seconds on a PC. */
    private static void names(File folder) throws IOException {
        StringBuilder hosts = new StringBuilder();
        for (int i = 2; i < 20; ++i) hosts.append("127.0.0.").append(i).append(" server").append(i).append('\n');
        File file = new File(folder, "hosts.txt");
        Files.write(file.toPath(), hosts.toString().getBytes(StandardCharsets.US_ASCII));
        System.setProperty("jdk.net.hosts.file", file.getPath());   /* read once, when the first name is looked up */
    }

    /** Which servers a log-on tries when the first ones named are no good. */
    private static void servers() throws Exception {
        AtomicInteger[] dropped = new AtomicInteger[8];
        List<ServerRecord> dropping = new ArrayList<>();
        for (int i = 0; i < dropped.length; ++i) dropping.add(server(i + 2, true, dropped[i] = new AtomicInteger()));
        AtomicInteger silent = new AtomicInteger(), next = new AtomicInteger();
        List<ServerRecord> hanging = Arrays.asList(server(12, false, silent), server(13, true, next));

        SteamSession second = new SteamSession();
        second.client().getServers().replaceList(hanging);
        Thread other = new Thread(() -> { try { second.logOnAnonymous(); } catch (IOException | InterruptedException ended) { } });
        other.start();

        try (SteamSession session = new SteamSession()) {
            session.client().getServers().replaceList(dropping);
            try { session.logOnAnonymous(); check(false, "no server, no log-on"); }
            catch (IOException expected) { check("Steam cannot be reached".equals(expected.getMessage()), "all servers drop: " + expected.getMessage()); }
        }
        int tried = 0;
        for (AtomicInteger one : dropped) if (one.get() > 0) ++tried;
        check(tried == dropped.length, "every server that drops the connection is followed by the next: " + tried);

        for (int i = 0; i < 150 && next.get() == 0; ++i) Thread.sleep(100L);
        check(silent.get() == 1 && next.get() > 0, "a server that never answers is passed over: " + silent + ", " + next);
        second.close();
        other.join(5000L);
        check(!other.isAlive(), "closing the session ends the search");
    }

    private static String told(File folder) { return new TreeMap<>(SteamAccount.environment(folder)).toString(); }

    private static void account(File folder) throws IOException {
        MemoryKeys keys = new MemoryKeys();
        SteamAccount account = new SteamAccount(folder, keys);
        SteamSession.Login login = new SteamSession.Login("login_name", "eyJ0.secret-token");
        check(!account.status().signedIn && !account.status().ended && account.login() == null, "signed out at first");
        check(!account.status().ended, "asking for a sign-in that never was ends nothing");

        account.save(login, "Публичное имя", true);
        SteamAccount.Status status = account.status();
        check(status.signedIn && "Публичное имя".equals(status.name) && Boolean.TRUE.equals(status.owns), "the card's view of the account");
        String first = file(folder);
        check(!first.contains("login_name") && !first.contains("secret-token"), "neither the login name nor the token is readable in the file");
        SteamSession.Login read = new SteamAccount(folder, keys).login();
        check(read != null && "login_name".equals(read.account) && "eyJ0.secret-token".equals(read.token), "the sign-in comes back");
        check(!String.valueOf(read).contains("login_name") && !String.valueOf(read).contains("token"), "a logged sign-in shows nothing");
        account.save(login, "", null);
        check(!first.equals(file(folder)), "every encryption has its own nonce");
        check(account.status().name.isEmpty() && account.status().owns == null, "a new sign-in takes nothing over from the one before");

        account.answered("Name", false);
        check("Name".equals(account.status().name) && Boolean.FALSE.equals(account.status().owns), "a later answer is kept");
        account.answered("", true);
        check("Name".equals(account.status().name), "an unknown name keeps the known one");

        check("{PORT_STEAM_ID=, PORT_STEAM_NAME=Name}".equals(told(folder)), "the game is told the name, the number not before a log-on: " + told(folder));
        account.id("76561190000000001");
        account.id("");
        check("{PORT_STEAM_ID=76561190000000001, PORT_STEAM_NAME=Name}".equals(told(folder)), "the game is told the name and the number only");
        check(account.region() == 0, "no region before a log-on");
        account.region(172);
        account.region(0);
        check(new SteamAccount(folder, keys).region() == 172 && account.login() != null, "the region of a log-on is kept beside the sign-in");

        keys.broken = true;
        try { account.login(); check(false, "a Keystore that does not answer is an error"); }
        catch (IOException expected) { check(!expected.getMessage().contains("login_name"), "without the account in it"); }
        try { account.save(login, "Other", true); check(false, "a sign-in that cannot be encrypted is refused"); }
        catch (IOException expected) { check("Name".equals(account.status().name), "and leaves the one before"); }
        keys.broken = false;
        check(account.login() != null, "a Keystore that did not answer cost nothing");

        final String[] sealed = new String[1];
        State.update(folder, SteamAccount.FILE, values -> {
            sealed[0] = values.getProperty("login");
            char at = sealed[0].charAt(30);
            values.setProperty("login", sealed[0].substring(0, 30) + (at == 'A' ? 'B' : 'A') + sealed[0].substring(31));
        });
        check(account.login() == null, "a changed file gives no sign-in");
        check(account.status().ended && !account.status().signedIn && keys.key == null, "and ends it with its key");
        for (String bad : new String[] {"", "AAAA", "not base64!"}) {
            account.save(login, "Name", true);
            State.update(folder, SteamAccount.FILE, values -> values.setProperty("login", bad));
            check(account.login() == null && account.status().ended, "unusable sign-in: '" + bad + "'");
        }

        account.save(login, "Name", true);
        keys.key = null;
        account.region(172);
        account.id("76561190000000001");
        check(account.login() == null && account.status().ended && account.region() == 0, "without its key the sign-in is over");
        check("{PORT_STEAM_ID=, PORT_STEAM_NAME=}".equals(told(folder)), "signed out, the game is told nobody");

        account.save(login, "Name", true);
        check(!account.status().ended, "signing in again clears that");
        account.signOut();
        status = account.status();
        check(!status.signedIn && !status.ended && status.name.isEmpty() && status.owns == null && keys.key == null, "signing out leaves nothing");
        int deleted = keys.deleted;
        account.end();
        check(!account.status().ended && keys.deleted == deleted, "a sign-in that is gone cannot end");
        account.answered("Late", true);
        check(account.status().name.isEmpty(), "an answer after signing out is dropped");
    }

    /** Android's provider keeps what its TLS needs, and gives up only its ciphers and digests. */
    private static final class Platform extends Provider {
        Platform() {
            super("BC", 1.0, "stands in for Android's");
            for (String[] s : new String[][] {{"KeyStore", "BKS"}, {"CertPathValidator", "PKIX"}, {"Cipher", "AES"}})
                putService(new Service(this, s[0], s[1], "platform." + s[1], Collections.<String>emptyList(), null));
        }
    }

    private static void crypto() throws GeneralSecurityException {
        Provider merged = new SteamCrypto(new Platform(), new BouncyCastleProvider());
        check("platform.BKS".equals(merged.getService("KeyStore", "BKS").getClassName()), "the platform's key store stays");
        check("platform.PKIX".equals(merged.getService("CertPathValidator", "PKIX").getClassName()), "and its certificate checks");
        check(!"platform.AES".equals(merged.getService("Cipher", "AES").getClassName()), "ciphers come from the packaged provider");
        check(merged.getServices().stream().anyMatch(s -> "BKS".equals(s.getAlgorithm())), "the list names them too");
        check(merged.getService("Cipher", "RSA") != null && merged.getService("MessageDigest", "SHA-1") != null, "all that the protocol uses");
        java.security.KeyPairGenerator pairs = java.security.KeyPairGenerator.getInstance("RSA");
        pairs.initialize(2048);
        java.security.KeyPair pair = pairs.generateKeyPair();
        byte[] secret = "p\u00e4ssword".getBytes(StandardCharsets.UTF_8);
        javax.crypto.Cipher rsa = javax.crypto.Cipher.getInstance("RSA/None/PKCS1Padding", new BouncyCastleProvider());   /* the library's name for it */
        rsa.init(javax.crypto.Cipher.ENCRYPT_MODE, pair.getPublic());
        byte[] sent = rsa.doFinal(secret);
        rsa.init(javax.crypto.Cipher.DECRYPT_MODE, pair.getPrivate());
        check(Arrays.equals(secret, rsa.doFinal(sent)), "the encryption of a password");
    }

    private static final List<String> NONE = Collections.emptyList();

    /** What the launcher remembers of a download of the game. */
    private static void record(File folder) {
        final File target = new File(folder, "Games/One");
        SteamDownload.Record none = SteamDownload.Record.read(folder);
        check(none.mode == SteamDownload.Record.Mode.NONE && !none.open(), "nothing is on its way at first");
        SteamDownload.Record.start(folder, "main/game", target, NONE, NONE, "", "", null);
        SteamDownload.Record.progress(folder, 70, 100, 25);
        SteamDownload.Record run = SteamDownload.Record.read(folder);
        check(run.mode == SteamDownload.Record.Mode.RUNNING && run.open() && run.part.equals("main/game") && run.target.equals(target)
            && run.done == 70 && run.total == 100 && run.toFetch == 25, "a download that runs");
        SteamDownload.Record.failed(folder, Failure.FULL, new Failure(Failure.FULL, null, 30, 7));
        SteamDownload.Record full = SteamDownload.Record.read(folder);
        check(full.mode == SteamDownload.Record.Mode.FAILED && full.open() && full.code == Failure.FULL && full.required == 30
            && full.available == 7 && full.failure().code == Failure.FULL && full.done == 70, "a full device");
        SteamDownload.Record.set(folder, SteamDownload.Record.Mode.KEPT);
        SteamDownload.Record kept = SteamDownload.Record.read(folder);
        check(kept.mode == SteamDownload.Record.Mode.KEPT && !kept.open() && kept.code == 0 && kept.required == -1 && kept.done == 70,
            "given up, but kept: the failure is forgotten, the bytes are not");
        SteamDownload.Record.start(folder, "main/game", target, NONE, NONE, "", "", null);
        check(SteamDownload.Record.read(folder).done == 70, "the same download goes on from there");
        SteamDownload.Record.start(folder, "main/game", new File(folder, "Games/Two"), NONE, NONE, "1-ab", "", null);
        check(SteamDownload.Record.read(folder).done == 0, "another folder starts from nothing");
        check("1-ab".equals(SteamDownload.Record.read(folder).replace) && SteamDownload.Record.read(folder).leftover == null, "agreed to replace; what runs is not a leftover");
        SteamDownload.Record.set(folder, SteamDownload.Record.Mode.KEPT);
        SteamDownload.Record.start(folder, "main/game", target, NONE, NONE, "", "", new File(folder, "Games/Two"));
        check(new File(folder, "Games/Two").equals(SteamDownload.Record.read(folder).leftover) && SteamDownload.Record.read(folder).replace.isEmpty(),
            "files that were kept elsewhere are remembered until they are deleted");
        SteamDownload.Record.start(folder, "main/game", target, NONE, NONE, "", "", null);
        check(SteamDownload.Record.read(folder).leftover != null, "also over a restart");
        SteamDownload.Record.clear(folder);
        check(SteamDownload.Record.read(folder).leftover != null && !SteamDownload.Record.read(folder).open(), "and after the download, as with a memory card that is out");
        File other = new File(folder, "Games/Other");
        check(SteamDownload.content(other).isEmpty() && other.mkdirs() && SteamDownload.content(other).isEmpty(), "no folder and an empty one hold nothing");
        check(new File(other, "one").mkdir(), "something is put there");
        String one = SteamDownload.content(other);
        check(!one.isEmpty() && one.equals(SteamDownload.content(other)), "the same content is known again");
        check(new File(other, "two").mkdir() && !one.equals(SteamDownload.content(other)), "a yes does not count for other content");
        check(new File(other, "two").delete() && new File(other, "one").delete() && other.delete(), "cleaned up");
        SteamDownload.Record.start(folder, "main/game", target, NONE, NONE, "", "481:7", null);
        SteamDownload.Record.set(folder, SteamDownload.Record.Mode.PAUSED);
        check("481:7".equals(SteamDownload.Record.read(folder).version), "a yes to an untested version holds over a pause");
        SteamDownload.Record.failed(folder, SteamDownload.Record.OTHER_VERSION, new Failure(Failure.IO, "481:8"));
        check("481:8".equals(SteamDownload.Record.read(folder).detail) && "481:7".equals(SteamDownload.Record.read(folder).version), "another one is asked about");
        SteamDownload.Record.start(folder, "main/game", target, NONE, NONE, "", "", null);
        check(SteamDownload.Record.read(folder).version.isEmpty(), "no yes, none kept");
        SteamDownload.Record.clear(folder);
        SteamDownload.Silence silence = new SteamDownload.Silence();
        check(!silence.lasts(5, 1000) && !silence.lasts(5, 1000 + 15 * 60_000L), "a server may be silent for a while");
        check(silence.lasts(5, 1001 + 15 * 60_000L) && !silence.lasts(6, 1002 + 15 * 60_000L), "the device sleeps until something arrives");
        SteamDownload.Record.tidied(folder);
        check(SteamDownload.Record.read(folder).leftover == null, "and then forgotten");
        SteamDownload.Record.start(folder, "main/game", target, NONE, NONE, "1-ab", "", null);
        SteamDownload.Record.start(folder, "main/game", target, NONE, NONE, "", "", null);
        check(SteamDownload.Record.read(folder).replace.isEmpty(), "a yes to replacing is not kept for the next time");
        SteamDownload.Record.set(folder, SteamDownload.Record.Mode.KEPT);
        SteamDownload.Record.start(folder, "main/game", new File(folder, "Games/Three"), NONE, NONE, "", "", null);
        check(SteamDownload.Record.read(folder).leftover == null, "kept files are not deleted without a yes");
        SteamDownload.Record.start(folder, "main/game", target, NONE, NONE, "", "", null);
        State.update(folder, SteamDownload.Record.FILE, values -> values.setProperty("mode", "SOMETHING"));
        check(!SteamDownload.Record.read(folder).open(), "an unknown state is none");
        SteamDownload.Record.start(folder, "main/game", target, NONE, NONE, "", "", null);
        File work = new File(target.getPath() + Download.FOLDER, "files");
        check(work.mkdirs() && Download.begun(target), "files of a download");
        SteamDownload.delete(folder, target);
        check(!Download.begun(target) && SteamDownload.Record.read(folder).mode == SteamDownload.Record.Mode.NONE, "deleted with its record");

        SteamDownload.Record.start(folder, "main/game", target, NONE, NONE, "", "", null);
        File blocked = new File(folder, "steam-download.tmp");
        check(blocked.mkdir(), "nothing can be written, as on a full device");
        SteamDownload.Record.failed(folder, Failure.FULL, new Failure(Failure.FULL, null, 30, 0));
        check(SteamDownload.Record.read(folder).code == Failure.FULL && "RUNNING".equals(State.read(folder, SteamDownload.Record.FILE).getProperty("mode")),
            "the player is told all the same");
        check(blocked.delete(), "there is space again");
        SteamDownload.Record.progress(folder, 5, 100, 90);
        SteamDownload.Record written = SteamDownload.Record.read(folder);
        check(written.code == Failure.FULL && written.done == 5 && "FAILED".equals(State.read(folder, SteamDownload.Record.FILE).getProperty("mode")),
            "and it is written later");
        SteamDownload.Record.clear(folder);

        SteamDownload.Record.start(folder, "main/game:voices", SteamVoices.target(target), Arrays.asList("FR", "DE"), Arrays.asList("ES"), "", "", null);
        SteamDownload.Record.set(folder, SteamDownload.Record.Mode.PAUSED);
        SteamDownload.Record voices = SteamDownload.Record.read(folder);
        check(voices.voices.equals(Arrays.asList("FR", "DE")) && voices.adding() && voices.game().equals(target) && !voices.target.equals(target),
            "the chosen voices hold over a pause, and wait beside the game");
        check(voices.unwanted.equals(Arrays.asList("ES")), "and so do those that are still to be deleted");
        SteamDownload.Record.deleted(folder);
        check(SteamDownload.Record.read(folder).unwanted.isEmpty(), "until they are");
        Spec.Distribution d = new Spec.Distribution();
        d.id = "main";
        Spec.Part p = new Spec.Part();
        p.id = "game";
        SteamVoices.Pack fr = new SteamVoices.Pack("FR", "French", "a/", 1, 2), de = new SteamVoices.Pack("DE", "German", "b/", 1, 3);
        SteamDownload.Record now = SteamDownload.Record.read(folder);
        check(new SteamDownload.Goal(d, p, Arrays.asList(de, fr), true, Collections.emptyList()).same(now, now.target)
            && !new SteamDownload.Goal(d, p, Arrays.asList(de), true, Collections.emptyList()).same(now, now.target)
            && !new SteamDownload.Goal(d, p, Arrays.asList(de, fr), false, Collections.emptyList()).same(now, now.target),
            "another choice is another download");
        SteamDownload.Record.start(folder, "main/game", target, NONE, NONE, "", "", null);
        check(SteamDownload.Record.read(folder).voices.isEmpty() && !SteamDownload.Record.read(folder).adding()
            && SteamDownload.Record.read(folder).game().equals(target), "no choice, none kept");
        SteamDownload.Record.clear(folder);

        SteamDepot.Plan plan = new SteamDepot.Plan();
        plan.size = 200;
        plan.packed = 180;
        check(SteamDownload.toFetch(plan, 0) == 180 && SteamDownload.toFetch(plan, 100) == 90 && SteamDownload.toFetch(plan, 200) == 0
            && SteamDownload.toFetch(null, 0) == 0, "what is still to come over the network");
    }

    /** Steam's side of a sign-in by password: each answer in turn, null for "still waiting". */
    private static final class Script implements SteamPassword.Steam, SteamPassword.Listener {
        final java.util.ArrayDeque<Object> polls = new java.util.ArrayDeque<>(), sends = new java.util.ArrayDeque<>();
        final java.util.concurrent.LinkedBlockingQueue<String> codes = new java.util.concurrent.LinkedBlockingQueue<>();
        final List<String> seen = new java.util.ArrayList<>();
        String typed;   /* the next code, entered when one is asked for */
        static final Object WAITING = new Object();

        private static SteamSession.Login next(java.util.ArrayDeque<Object> answers) throws SteamPassword.AnswerException {
            Object answer = answers.isEmpty() ? WAITING : answers.poll();
            if (answer instanceof SteamSession.Login) return (SteamSession.Login) answer;
            if (answer == WAITING) return null;
            throw new SteamPassword.AnswerException(answer == LOST ? null : (EResult) answer);
        }
        static final Object LOST = new Object();

        @Override public SteamSession.Login poll() throws SteamPassword.AnswerException { seen.add("poll"); return next(polls); }
        @Override public void send(String code, boolean email) throws SteamPassword.AnswerException {
            seen.add((email ? "email " : "app ") + code);
            next(sends);
        }
        int away;   /* how often there is no way to Steam */
        @Override public boolean again() throws InterruptedException {
            seen.add("again");
            Thread.sleep(1L);
            return --away < 0;
        }
        @Override public void onApproval(boolean code) { seen.add("approve" + (code ? " or code" : "")); }
        @Override public void onCode(boolean email, boolean wrong) {
            seen.add("ask " + (email ? "email" : "app") + (wrong ? " again" : ""));
            if (typed != null) codes.add(wrong ? "RIGHT" : typed);
        }

        /** What came of it: the account, or the kind of the failure. */
        String run(boolean nothing, boolean approval, boolean app, boolean email) throws InterruptedException {
            try { return SteamPassword.wait(this, new SteamPassword.Allowed(nothing, approval, app, email), this, codes, 1L, 200L, 60L).account; }
            catch (SteamPassword.RefusedException e) { return e.why.toString(); }
            catch (java.util.concurrent.TimeoutException e) { return "late"; }
            catch (IOException e) { return "unreachable"; }
        }
    }

    private static void password() throws InterruptedException {
        SteamSession.Login login = new SteamSession.Login("player", "token");
        Script s = new Script();
        s.polls.add(login);
        check(s.run(true, false, false, false).equals("player") && s.seen.toString().equals("[poll]"), "password: no Steam Guard " + s.seen);
        s = new Script();
        Collections.addAll(s.polls, Script.WAITING, Script.WAITING, login);
        check(s.run(false, true, true, false).equals("player") && s.seen.toString().equals("[approve or code, poll, poll, poll]"), "password: approval " + s.seen);
        s = new Script();
        s.typed = "WRONG";
        Collections.addAll(s.sends, EResult.TwoFactorCodeMismatch, Script.WAITING);
        s.polls.add(login);
        check(s.run(false, false, true, false).equals("player") && s.seen.toString().equals("[ask app, app WRONG, ask app again, app RIGHT, poll]"), "password: wrong code " + s.seen);
        s = new Script();
        s.typed = "RIGHT";
        s.polls.add(login);
        check(s.run(false, false, false, true).equals("player") && s.seen.toString().equals("[ask email, email RIGHT, poll]"), "password: email code " + s.seen);
        s = new Script();
        s.typed = "RIGHT";
        Collections.addAll(s.sends, Script.LOST, Script.WAITING);
        s.polls.add(login);
        check(s.run(false, false, true, false).equals("player") && s.seen.toString().equals("[ask app, app RIGHT, again, app RIGHT, poll]"), "password: a code survives a lost connection " + s.seen);
        s = new Script();
        s.typed = "RIGHT";
        s.sends.add(EResult.DuplicateRequest);
        s.polls.add(login);
        check(s.run(false, true, true, false).equals("player"), "password: approved while a code was typed " + s.seen);
        s = new Script();
        Collections.addAll(s.polls, Script.LOST, Script.LOST, Script.LOST, Script.WAITING, Script.LOST, login);
        check(s.run(false, true, false, false).equals("player"), "password: connections lost now and then " + s.seen);
        s = new Script();
        Collections.addAll(s.polls, Script.LOST, Script.LOST, Script.LOST, Script.LOST);
        check(s.run(false, true, false, false).equals("unreachable"), "password: no connection " + s.seen);
        s = new Script();
        s.away = 10;
        Collections.addAll(s.polls, Script.LOST, login);
        check(s.run(false, true, false, false).equals("player") && Collections.frequency(s.seen, "again") == 11, "password: the network gone for a while " + s.seen);
        s = new Script();
        s.away = 1000000;
        s.polls.add(Script.LOST);
        check(s.run(false, true, false, false).equals("unreachable"), "password: the network gone for good");
        s = new Script();
        s.typed = "WRONG";
        Collections.addAll(s.sends, EResult.InvalidParam, Script.WAITING);
        s.polls.add(login);
        check(s.run(false, false, true, false).equals("player") && s.seen.toString().equals("[ask app, app WRONG, ask app again, app RIGHT, poll]"), "password: a code refused in another way is sent once " + s.seen);
        s = new Script();
        check(s.run(false, true, false, false).equals("late"), "password: nobody approves");
        s = new Script();
        s.polls.add(EResult.FileNotFound);
        check(s.run(false, true, false, false).equals("late"), "password: refused in the app");
        s = new Script();
        s.typed = "WRONG";
        s.sends.add(EResult.RateLimitExceeded);
        check(s.run(false, false, true, false).equals("TOO_MANY"), "password: too many codes");
        check(new Script().run(false, false, false, false).equals("UNSUPPORTED"), "password: an unknown confirmation");
        check(SteamPassword.refusal(EResult.InvalidPassword) == SteamPassword.Refusal.WRONG
            && SteamPassword.refusal(EResult.AccountLoginDeniedThrottle) == SteamPassword.Refusal.TOO_MANY
            && SteamPassword.refusal(EResult.ServiceUnavailable) == null && SteamPassword.refusal(null) == null
            && SteamPassword.refusal(EResult.AccountDisabled) == SteamPassword.Refusal.OTHER, "password: Steam's refusals");
    }

    private static void texts() {
        check(SteamTexts.TEXTS.length == SteamTexts.LAST + 1, "one row per text id");
        for (int i = 0; i < SteamTexts.TEXTS.length; ++i) {
            String[] row = SteamTexts.TEXTS[i];
            check(row.length == Texts.LANGUAGES.length, "row " + i + " has every language");
            for (String text : row)
                check(!text.isEmpty() && text.split("%", -1).length == row[0].split("%", -1).length, "row " + i + ": " + text);
        }
    }
}
