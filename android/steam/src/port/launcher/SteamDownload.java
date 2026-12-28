package port.launcher;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.SystemClock;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.zip.CRC32;
import org.json.JSONObject;

/** Brings one part of the game from Steam as the launcher's long work: asks Steam what it consists of, when that is not
 *  known yet, and lets a Download fetch it. The Record tells the next start of the launcher how it stands. Neither Steam's
 *  answer nor a key is kept: after a restart Steam is asked again. */
final class SteamDownload extends Work.Job {
    /** How it stands with the files, in files/launcher/steam-download.properties. */
    static final class Record {
        /** At the end of the part's name: voices for a game that is there already. */
        private static final String ADDING = ":voices";
        static final String FILE = "steam-download";
        /** RUNNING goes on by itself when the launcher opens, the others wait for the player. KEPT was given up, but what
         *  has arrived is still there; DELETING is on its way out. */
        enum Mode { NONE, RUNNING, PAUSED, FAILED, KEPT, DELETING }
        /** Failures beside the codes of Failure. */
        static final int SIGNED_OUT = 101, NOT_OWNED = 102, REPLACES = 103, OTHER_VERSION = 104;

        final Mode mode;
        final String part;      /* SteamDownload.name() */
        final File target;
        final List<String> voices, unwanted;   /* the ids of the packs the player chose, and of those still to be deleted first */
        final long done, total, toFetch;
        final int code;
        final String detail;
        final long required, available;
        /** What was in the folder (content()) when the player agreed that it is replaced; empty: no such yes. */
        final String replace;
        /** The untested version (SteamDepot.untested) that the player wants all the same; empty: none. */
        final String version;
        /** Files of an earlier download that the player gave up for this one; null: none. */
        final File leftover;

        private Record(Properties values) {
            Mode found = Mode.NONE;
            try { found = Mode.valueOf(values.getProperty("mode", "NONE")); }
            catch (IllegalArgumentException unknown) { /* a newer launcher's */ }
            String path = values.getProperty("target", "");
            part = values.getProperty("part", "");
            mode = path.isEmpty() || part.isEmpty() ? Mode.NONE : found;
            target = new File(path);
            voices = ids(values, "voices");
            unwanted = ids(values, "unwanted");
            done = State.getLong(values, "done", 0);
            total = State.getLong(values, "total", 0);
            toFetch = State.getLong(values, "toFetch", 0);
            code = (int) State.getLong(values, "code", 0);
            detail = values.getProperty("detail", "");
            required = State.getLong(values, "required", -1);
            available = State.getLong(values, "available", -1);
            replace = values.getProperty("replace", "");
            version = values.getProperty("version", "");
            String left = values.getProperty("leftover", "");
            leftover = left.isEmpty() ? null : new File(left);
        }

        private static List<String> ids(Properties values, String key) {
            String ids = values.getProperty(key, "");
            return Arrays.asList(ids.isEmpty() ? new String[0] : ids.split(","));
        }

        private static void put(Properties values, String key, Collection<String> ids) {
            if (ids.isEmpty()) values.remove(key);
            else values.setProperty(key, String.join(",", ids));
        }

        /** What could not be written, as on a full device, which is just what the player has to be told. It holds until the
         *  process ends; the next one finds the device full by itself. */
        private static Properties unsaved;
        private static File unsavedIn;

        static synchronized Record read(File folder) {
            return new Record(unsaved != null && folder.equals(unsavedIn) ? unsaved : State.read(folder, FILE));
        }

        private static synchronized void change(File folder, State.Change change) {
            final Properties kept = folder.equals(unsavedIn) ? unsaved : null;
            Properties now = new Properties();
            if (State.update(folder, FILE, values -> {
                if (kept != null) { values.clear(); values.putAll(kept); }
                change.apply(values);
            })) {
                unsaved = null;
                return;
            }
            now.putAll(kept != null ? kept : State.read(folder, FILE));
            change.apply(now);
            unsaved = now;
            unsavedIn = folder;
        }

        /** Nothing is on its way any more; files that are still to be deleted elsewhere stay known. */
        static void clear(File folder) {
            change(folder, values -> {
                String left = values.getProperty("leftover");
                values.clear();
                if (left != null) values.setProperty("leftover", left);
            });
        }

        /** Whether the card is about it: something is on its way, however it stands. */
        boolean open() { return mode != Mode.NONE && mode != Mode.KEPT; }
        boolean adding() { return part.endsWith(ADDING); }
        /** The game's folder, whatever is on its way to it. */
        File game() { return adding() ? SteamVoices.game(target) : target; }
        Failure failure() { return new Failure(code, detail, required, available); }

        /** givenUp: files of an earlier download that the player agreed to delete for this one, or null. */
        static void start(File folder, String part, File target, Collection<String> voices, Collection<String> unwanted, String replace,
                          String version, File givenUp) {
            Record before = read(folder);
            boolean same = before.part.equals(part) && before.target.equals(target);
            change(folder, values -> {
                if (!same) {
                    values.clear();
                    File left = givenUp != null ? givenUp : before.leftover;
                    if (left != null && !left.equals(target)) values.setProperty("leftover", left.getPath());
                }
                forget(values);
                put(values, "voices", voices);
                put(values, "unwanted", unwanted);
                if (replace.isEmpty()) values.remove("replace");
                else values.setProperty("replace", replace);
                if (version.isEmpty()) values.remove("version");
                else values.setProperty("version", version);
                values.setProperty("mode", Mode.RUNNING.name());
                values.setProperty("part", part);
                values.setProperty("target", target.getPath());
            });
        }

        static void deleted(File folder) { change(folder, values -> values.remove("unwanted")); }
        static void tidied(File folder) { change(folder, values -> values.remove("leftover")); }

        static void progress(File folder, long done, long total, long toFetch) {
            change(folder, values -> {
                values.setProperty("done", Long.toString(done));
                values.setProperty("total", Long.toString(total));
                values.setProperty("toFetch", Long.toString(toFetch));
            });
        }

        static void set(File folder, Mode mode) {
            change(folder, values -> { forget(values); values.setProperty("mode", mode.name()); });
        }

        static void failed(File folder, int code, Failure why) {
            change(folder, values -> {
                forget(values);
                values.setProperty("mode", Mode.FAILED.name());
                values.setProperty("code", Integer.toString(code));
                if (why.detail != null) values.setProperty("detail", why.detail);
                values.setProperty("required", Long.toString(why.required));
                values.setProperty("available", Long.toString(why.available));
            });
        }

        private static void forget(Properties values) {
            for (String key : new String[] {"code", "detail", "required", "available"}) values.remove(key);
        }
    }

    /** It cannot go on without the player: the account cannot have the game, the folder is no longer empty, or Steam has a
     *  version that the port was not tested with. */
    static final class NoAccess extends IOException {
        final int code;
        final String detail;
        NoAccess(int code) { this(code, null); }
        NoAccess(int code, String detail) { super("the player is needed: " + code); this.code = code; this.detail = detail; }
    }

    /** What is to come: a part of the game with the chosen voices, or only these for a game that is there. */
    static final class Goal {
        final Spec.Distribution distribution;
        final Spec.Part part;
        final List<SteamVoices.Pack> voices, unwanted;   /* unwanted: to be deleted from the game first */
        final boolean adding;

        Goal(Spec.Distribution distribution, Spec.Part part, List<SteamVoices.Pack> voices, boolean adding, List<SteamVoices.Pack> unwanted) {
            this.distribution = distribution;
            this.part = part;
            this.voices = voices;
            this.adding = adding;
            this.unwanted = unwanted;
        }

        /** Whether an earlier download, as the record has it, is the same one, with the same voices. */
        boolean same(Record before, File target) {
            return before.part.equals(name()) && before.target.equals(target)
                && new HashSet<>(before.voices).equals(SteamVoices.ids(voices));
        }

        String name() { return SteamDownload.name(distribution, part, adding); }
        Map<Integer, List<String>> depots(JSONObject steam) {
            return SteamVoices.depots(adding ? Collections.<Integer>emptyList() : SteamDepot.depots(steam, distribution.id, part.id), voices);
        }

        /** Takes out the depots that the account has no licence for, where the pack is of use without them. */
        void licensed(JSONObject steam, Map<Integer, Boolean> has, Map<Integer, List<String>> depots) throws IOException {
            for (SteamVoices.Pack pack : voices) {
                Boolean licensed = SteamVoices.licensed(steam, pack, has);
                if (Boolean.FALSE.equals(licensed)) throw new NoAccess(Record.NOT_OWNED, pack.id);
                for (int depot : pack.depots) {
                    Boolean one = has.get(SteamVoices.licence(steam, depot));
                    if (one == null) throw new IOException("Steam's licence answer is incomplete");
                    if (!one) depots.remove(depot);
                }
            }
        }
    }

    /** One question to Steam about the game: signs in with the kept sign-in, looks for the licences and asks for the files. */
    static final class Question {
        private final Context context;
        private final int app;
        private final Map<Integer, List<String>> depots;
        private final Goal goal;
        private final JSONObject steam;
        private SteamSession session;
        private boolean stopped;

        /** Without a goal only the licences are asked for. */
        Question(Context context, int app, JSONObject steam, Goal goal) {
            this.context = context.getApplicationContext();
            this.app = app;
            this.goal = goal;
            this.steam = steam;
            depots = goal == null ? null : goal.depots(steam);
        }

        /** Blocks. Failure and NoAccess are final, any other IOException means that Steam did not answer. */
        SteamDepot.Plan ask() throws IOException, InterruptedException {
            /* Two connections of this launcher would end each other. */
            SteamSession.enter(() -> { synchronized (this) { return stopped; } });
            try {
                SteamAccount account = new SteamAccount(context);
                SteamSession.Login login = account.login();
                if (login == null) throw new NoAccess(Record.SIGNED_OUT);
                SteamSession opened = new SteamSession(account.region());
                try {
                    synchronized (this) {
                        if (stopped) throw new IOException("the question was stopped");
                        session = opened;
                    }
                    try { opened.logOn(login); }
                    catch (SteamSession.RefusedException refused) {
                        if (!refused.signInAgain()) throw refused;
                        account.end();
                        throw new NoAccess(Record.SIGNED_OUT);
                    }
                    account.region(opened.region());
                    account.id(opened.accountId());
                    String name = opened.displayName();
                    Map<Integer, Boolean> has = opened.licences(SteamVoices.licences(steam));
                    Boolean owns = has.get(app);
                    if (owns == null) throw new IOException("Steam's licence answer is incomplete");
                    account.answered(name, owns);
                    account.licences(has);
                    if (!owns) throw new NoAccess(Record.NOT_OWNED);
                    if (goal == null) return null;
                    goal.licensed(steam, has, depots);
                    return SteamDepot.ask(opened, app, depots, SteamVoices.moved(goal.voices), SteamVoices.musts(goal.voices), goal.part, goal.adding);
                } finally { opened.close(); }
            } finally { SteamSession.leave(); }
        }

        void stop() {
            final SteamSession open;
            synchronized (this) { stopped = true; open = session; }
            if (open != null) new Thread(open::close, "steam-close").start();   /* it uses the network */
        }
    }

    /** What the card and the notification tell. */
    enum Stage { ASKING, CHECKING, FETCHING, NO_WIFI, NO_ANSWER, ENDING }

    private static final long FIRST_PAUSE_MS = 2000L, LONGEST_PAUSE_MS = 60_000L, WIFI_POLL_MS = 1000L, AWAKE_MS = 15 * 60_000L;

    private final Context context;
    private final File folder;
    private final Goal goal;
    private final Question question;
    private final JSONObject steam;
    private final Object lock = new Object();
    private volatile SteamDepot.Plan plan;
    private volatile Download download;   /* set with the lock, which also guards end and wakes */
    private Record.Mode end;              /* what the player, or Android, ended it for */
    private int wakes;
    private volatile Stage asking = Stage.ASKING;
    private volatile boolean mobile;
    private volatile long doneBefore;
    private final long totalBefore, toFetchBefore;
    private final String replace, version;
    private final File givenUp;
    private Silence silence = new Silence();   /* UI thread */
    private Stage metered;                /* UI thread */
    private WorkProgress progress = new WorkProgress();

    /** plan: Steam's answer when the player was just asked with it, else null. mobile: also without Wi-Fi, for this run.
     *  replace, version, givenUp: as Record.start has it. */
    SteamDownload(Context context, int app, JSONObject steam, Goal goal, File target, SteamDepot.Plan plan, boolean mobile,
                  String replace, String version, File givenUp) {
        super(SteamTexts.t(context, SteamTexts.RUNNING), target);
        this.context = context.getApplicationContext();
        this.goal = goal;
        this.plan = plan;
        this.mobile = mobile;
        this.steam = steam;
        this.replace = replace;
        this.version = version;
        this.givenUp = givenUp;
        folder = State.folder(context);
        question = new Question(context, app, steam, goal);
        Record before = Record.read(folder);
        boolean same = goal.same(before, target);
        doneBefore = same ? before.done : plan != null ? Math.min(plan.size, Download.occupied(target, plan.items)) : 0;
        totalBefore = plan != null ? plan.size : same ? before.total : 0;
        toFetchBefore = plan != null ? toFetch(plan, doneBefore) : same ? before.toFetch : 0;
    }

    /** "distribution/part", and whether only voices are added to it. */
    static String name(Spec.Distribution d, Spec.Part p, boolean adding) { return d.id + "/" + p.id + (adding ? Record.ADDING : ""); }

    /** The current one, null when none runs. */
    static SteamDownload current() {
        Work.Job job = Work.current;
        return job instanceof SteamDownload && !job.finished ? (SteamDownload) job : null;
    }

    boolean of(Spec.Distribution d) { return d == goal.distribution; }
    /** The game's folder, whatever is on its way to it. */
    File game() { return goal.adding ? SteamVoices.game(target) : target; }

    /* -------------------------------------------------------------- the work */

    @Override void work() throws Exception {
        synchronized (SteamDownload.class) { Record.start(folder, goal.name(), target, SteamVoices.ids(goal.voices), SteamVoices.ids(goal.unwanted), replace, version, givenUp); }   /* tidy() */
        if (!goal.unwanted.isEmpty()) {
            try { SteamVoices.remove(game(), goal.unwanted); }
            catch (IOException e) { ended(e); throw e; }
            Record.deleted(folder);
        }
        /* Files of which the record knows nothing, as after the app's data was cleared. */
        if (doneBefore == 0 && Download.begun(target)) doneBefore = Download.occupied(target);
        Record.progress(folder, doneBefore, totalBefore, toFetchBefore);
        File leftover = Record.read(folder).leftover;
        if (leftover != null) {
            tidy(folder, leftover);
        }
        ConnectivityManager networks = context.getSystemService(ConnectivityManager.class);
        ConnectivityManager.NetworkCallback changed = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network network) { tryNow(); }
        };
        boolean watching = false;
        try {
            try { networks.registerDefaultNetworkCallback(changed); watching = true; }
            catch (RuntimeException e) { Work.warn("network: " + e.getClass().getSimpleName(), null); }
            if (plan == null) plan = ask();
            /* Steam may have got another one since the player was asked. */
            String untested = SteamDepot.untested(SteamDepot.tested(steam), plan);
            if (!untested.isEmpty() && !untested.equals(version)) throw new NoAccess(Record.OTHER_VERSION, untested);
            Download run = new Download(target, plan.items, plan.servers, () -> mobile || wifi(context)) {
                @Override void place() throws IOException { if (!goal.adding) makeWay(); }
                @Override void commit(File files, File target) throws IOException {
                    if (goal.adding) SteamVoices.place(files, game(), goal.voices);
                    else super.commit(files, target);
                }
                @Override void noted() { Record.progress(folder, done, total, toFetch); }
            };
            synchronized (lock) {
                if (end != null) throw new Failure(Failure.CANCELLED, null);
                download = run;
            }
            run.run();
            place(context, goal, target);
        } catch (Throwable e) {
            ended(e);
            throw e;
        } finally {
            if (watching) networks.unregisterNetworkCallback(changed);
            State.put(context, State.CHOICES, "importing", null);
        }
    }

    /** Just before the files take their place. What the player put into the folder since the question is not replaced without
     *  a word, and if the process ends in the next moment, the launcher finds what was there before (Install.recover). */
    private void makeWay() throws IOException {
        String inside = content(target);
        if (!inside.isEmpty() && !inside.equals(replace)) throw new NoAccess(Record.REPLACES);
        /* Not a leftover of the launcher, which would have been cleared at its start: it is the player's. */
        File old = new File(target.getPath() + Install.OLD);
        for (int n = 2; old.exists(); ++n) {
            File other = new File(old.getPath() + "-" + n);
            if (!other.exists() && !old.renameTo(other)) throw new Failure(Failure.READ_ONLY, old.getPath());
        }
        State.put(context, State.CHOICES, "importing", target.getPath());
    }

    /** The files are there: the launcher plays from them. */
    static void place(Context context, Goal goal, File target) {
        if (!goal.adding && !goal.part.fixed) Install.choose(context, goal.distribution, goal.part, target);
        Record.clear(State.folder(context));
    }

    private void ended(Throwable e) {
        Record.Mode why;
        Download run;
        synchronized (lock) { why = end; run = download; }
        if (why == Record.Mode.DELETING) { delete(folder, target); return; }
        if (run != null && run.state != Download.State.CHECKING) Record.progress(folder, run.done, run.total, run.toFetch);
        Failure failure = Failure.of(e);
        if (e instanceof NoAccess) Record.failed(folder, ((NoAccess) e).code, new Failure(failure.code, ((NoAccess) e).detail));
        else if (why != null && (failure.code == Failure.CANCELLED || failure.code == Failure.IO)) Record.set(folder, why);
        else Record.failed(folder, failure.code, failure);
    }

    /** Deletes the files that the player gave up elsewhere. On a memory card that is out they are kept in mind. Blocks. */
    static synchronized void tidy(File folder, File leftover) {
        if (!leftover.equals(Record.read(folder).leftover)) return;   /* a new download goes on with them after all */
        Download.discard(leftover);
        File parent = leftover.getParentFile();
        if (parent != null && parent.isDirectory() && !Download.begun(leftover)) Record.tidied(folder);
    }

    /** What a folder holds, as far as a player would notice a change: names, sizes and dates of its own entries. Empty when
     *  there is nothing; what cannot be listed, such as a file, counts as something. */
    static String content(File folder) {
        if (!folder.exists()) return "";
        File[] inside = folder.listFiles();
        if (inside == null) return "?";
        Arrays.sort(inside);
        CRC32 sum = new CRC32();
        int count = 0;
        for (File f : inside) if (!f.getName().equals(".nomedia")) {   /* the launcher's own */
            ++count;
            sum.update((f.getName() + "/" + (f.isDirectory() ? "" : f.length()) + "/" + f.lastModified() + "\n").getBytes(StandardCharsets.UTF_8));
        }
        return count == 0 ? "" : count + "-" + Long.toHexString(sum.getValue());
    }

    /** Gives up what has arrived. Blocks; a process that ends meanwhile does it again at the next start. */
    static void delete(File folder, File target) {
        Record.set(folder, Record.Mode.DELETING);
        Download.discard(target);
        File parent = target.getParentFile();
        /* With the memory card out there is nothing to see: the files are remembered in case it comes back. */
        if (parent != null && !parent.isDirectory()) Record.set(folder, Record.Mode.KEPT);
        else Record.clear(folder);
    }

    /** Asks until Steam answers; the pauses grow to a minute. */
    private SteamDepot.Plan ask() throws IOException, InterruptedException {
        long pause = FIRST_PAUSE_MS;
        while (true) {
            int seen;
            synchronized (lock) { seen = wakes; }
            if (!mobile && !wifi(context)) {
                asking = Stage.NO_WIFI;
                rest(WIFI_POLL_MS, seen);
                continue;
            }
            if (asking == Stage.NO_WIFI) asking = Stage.ASKING;
            try { return question.ask(); }
            catch (Failure | NoAccess answer) { throw answer; }
            catch (IOException | RuntimeException silent) {
                /* Only the kind: a message of the library could name the account. */
                Work.warn("steam download: " + silent.getClass().getSimpleName(), null);
            }
            asking = Stage.NO_ANSWER;
            pause = rest(pause, seen) ? FIRST_PAUSE_MS : Math.min(LONGEST_PAUSE_MS, 2 * pause);
        }
    }

    /** true when tryNow() ended the wait. */
    private boolean rest(long ms, int seen) throws IOException, InterruptedException {
        long until = System.nanoTime() + ms * 1000000L;
        synchronized (lock) {
            for (long left; end == null && wakes == seen && (left = (until - System.nanoTime()) / 1000000L) > 0; ) lock.wait(left);
            if (end != null) throw new Failure(Failure.CANCELLED, null);
            return wakes != seen;
        }
    }

    /** Wi-Fi or a cable, as opposed to mobile data or nothing. */
    static boolean wifi(Context context) {
        ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
        Network network = manager.getActiveNetwork();
        NetworkCapabilities can = network == null ? null : manager.getNetworkCapabilities(network);
        return can != null && (can.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || can.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET));
    }

    /* --------------------------------------------------------- the player's hand */

    void useMobile() { mobile = true; tryNow(); }

    void tryNow() {
        Download run;
        synchronized (lock) { ++wakes; run = download; lock.notifyAll(); }
        if (run != null) run.tryNow();
    }

    /** PAUSED, KEPT or DELETING by the player's word, RUNNING when it is to go on by itself later. The last word counts,
     *  except that Android's never replaces the player's. */
    void end(Record.Mode how) {
        Download run;
        synchronized (lock) {
            if (how != Record.Mode.RUNNING || end == null) end = how;
            cancelled = true;
            run = download;
            lock.notifyAll();
        }
        /* At once: the app may end before the threads do. */
        if (how != Record.Mode.RUNNING) Record.set(folder, how);
        question.stop();
        if (run != null) run.stop();
    }

    boolean deleting() { synchronized (lock) { return end == Record.Mode.DELETING; } }

    /* ------------------------------------------------------ what it looks like */

    Stage stage() {
        Download run = download;
        if (run == null) return asking;
        switch (run.state) {
        case CHECKING: return Stage.CHECKING;
        case NOT_ALLOWED: return Stage.NO_WIFI;
        case NO_ANSWER: return Stage.NO_ANSWER;
        case FINISHING: return Stage.ENDING;
        default: return Stage.FETCHING;
        }
    }

    /** Bytes that are on this device, as far as it is known. */
    long there() {
        Download run = download;
        return run == null || run.state == Download.State.CHECKING ? doneBefore : run.done;
    }

    long all() {
        Download run = download;
        return run == null ? totalBefore : run.total;
    }

    /** Bytes still to come over the network; an estimate until the check has ended. */
    long toFetch() {
        Download run = download;
        if (run != null && run.toFetch >= 0) return run.toFetch;
        return plan == null ? toFetchBefore : toFetch(plan, there());
    }

    static long toFetch(SteamDepot.Plan plan, long there) {
        return plan == null || plan.size <= 0 ? 0 : (long) (plan.packed * (double) Math.max(0, plan.size - there) / plan.size);
    }

    /** On the UI thread, as everything below: brings the numbers up to date. */
    void look() {
        Stage now = stage();
        Download run = download;
        total = all();
        done = now == Stage.CHECKING && run != null ? run.checked : there();
        if (now != metered) {   /* checking is faster than fetching, and nothing moves while it waits */
            metered = now;
            progress = new WorkProgress();
        }
    }

    /** The first line has the bytes, the second the times. */
    @Override String progressText(Context context) {
        look();
        return progress.describe(Texts.language(context), false, done, total, 0, 0);
    }

    @Override boolean ownCard() { return true; }
    /** Whether nothing has arrived for so long that the device need not stay awake for it. */
    static final class Silence {
        private long bytes = -1, since;

        boolean lasts(long there, long now) {
            if (there != bytes) { bytes = there; since = now; }
            return now - since > AWAKE_MS;
        }
    }

    /** A server that is silent for a while is waited for with the screen off. Without Wi-Fi or any network, or when the
     *  silence lasts, the device may sleep until something wakes it. */
    @Override boolean sleeps() {
        Stage now = stage();
        if (now == Stage.CHECKING || now == Stage.ENDING) { silence = new Silence(); return false; }   /* busy without a network */
        boolean lasts = silence.lasts(there(), SystemClock.elapsedRealtime());
        return now == Stage.NO_WIFI || lasts
            || now == Stage.NO_ANSWER && context.getSystemService(ConnectivityManager.class).getActiveNetwork() == null;
    }
    @Override boolean waiting() { Stage now = stage(); return now == Stage.NO_WIFI || now == Stage.NO_ANSWER; }

    static int title(Stage stage) {
        switch (stage) {
        case CHECKING: return SteamTexts.CHECKING_FILES;
        case NO_WIFI: return SteamTexts.WAITING_WIFI;
        case NO_ANSWER: return SteamTexts.UNANSWERED;
        default: return SteamTexts.RUNNING;
        }
    }

    @Override String heading(Context context) { return SteamTexts.t(context, title(stage())); }

    @Override String line(Context context) {
        String[] lines = progressText(context).split("\n");
        if (waiting()) return (total > 0 ? Texts.size(context, done) + " / " + Texts.size(context, total) + ". " : "")
            + SteamTexts.t(context, stage() == Stage.NO_WIFI ? SteamTexts.GOES_ON : SteamTexts.TRIES_AGAIN);
        if (total <= 0) return "";
        /* The time that has passed matters least in a line that short. */
        int at = lines[1].indexOf(" · ");
        return stage() != Stage.FETCHING || at < 0 ? lines[0] : lines[0] + lines[1].substring(at);
    }

    @Override String action(Context context) { return waiting() || cancelled ? null : SteamTexts.t(context, SteamTexts.PAUSE); }
    @Override void act() { end(Record.Mode.PAUSED); }
    @Override void timeUp() { end(Record.Mode.RUNNING); }
    @Override String[] ended(Context context) {
        return new String[] {SteamTexts.t(context, goal.adding ? steam.has("extras") ? SteamTexts.EXTRAS_READY : SteamTexts.VOICES_READY : SteamTexts.GAME_READY), SteamTexts.t(context, SteamTexts.TAP_TO_OPEN)};
    }
}
