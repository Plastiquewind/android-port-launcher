package port.launcher;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/** One sync at a time in the launcher's process, on its own thread. It outlives the launcher's window when it sends
 *  saves: a foreground service then keeps the process alive. */
final class SteamSync {
    /** The property file of CloudSync's record. */
    static final String RECORD = "steam-sync";
    /** A run that was stopped may still be on its way out: the next one waits for it, for they share a folder. */
    private static final Object TURN = new Object();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static Run current;        /* UI thread */
    private static Run sender;         /* UI thread: what the service stays for */
    private static Runnable watcher;   /* UI thread: the card on the screen */

    private SteamSync() { }

    static CloudSync record(Context context, JSONObject steam) {
        return new CloudSync(files(context, steam), State.folder(context), RECORD);
    }

    /** The saves "saves" names: a folder of the app, or files in the folder of a part of the game (an object). */
    private static SaveFiles files(Context context, JSONObject steam) {
        JSONObject saves = steam.optJSONObject("saves");
        File own = context.getExternalFilesDir(null);
        if (saves == null) return SaveFiles.flat(new File(own, steam.optString("saves", "userdata/SteamCloud")));
        List<String> patterns = new ArrayList<>();
        JSONArray files = saves.optJSONArray("files");
        for (int i = 0; files != null && i < files.length(); ++i) patterns.add(files.optString(i));
        Spec spec = Spec.get(context);
        Spec.Distribution d = distribution(spec, saves);
        return SaveFiles.inGame(Install.folder(context, spec, d, part(d, saves)), new File(own, "userdata/SteamCloud"), saves.optString("prefix"), patterns);
    }

    private static Spec.Part part(Spec.Distribution d, JSONObject saves) {
        String id = saves.optString("part");
        for (Spec.Part p : d.parts) if (id.equals(p.id) || id.equals(d.id + "/" + p.id)) return p;
        return null;
    }

    private static Spec.Distribution distribution(Spec spec, JSONObject saves) {
        for (Spec.Distribution d : spec.distributions) if (part(d, saves) != null) return d;
        throw new IllegalStateException("app.steam.saves names no part");   /* launcher.py has checked it */
    }

    /** Whether the saves have a place: those in the game's folder only while the game is there, and not for a game played
     *  from a stored ZIP, where some saves may be in the archive and are not seen here. */
    static boolean ready(Context context, JSONObject steam) {
        JSONObject saves = steam.optJSONObject("saves");
        if (saves == null) return true;
        Spec spec = Spec.get(context);
        Spec.Distribution d = distribution(spec, saves);
        return Install.mount(context, d, part(d, saves)).isEmpty() && Install.ready(context, spec, d);
    }

    static boolean gameRuns(Context context) {
        for (Spec.Distribution d : Spec.get(context).distributions) if (Launch.running(context, d)) return true;
        return false;
    }

    static Run current() { return current; }
    static void watch(Runnable changed) { watcher = changed; }
    static void unwatch(Runnable changed) { if (watcher == changed) watcher = null; }

    /** Starts a run; the caller has made sure that none is active and that the game does not run. */
    static Run start(Context context, int app, JSONObject steam, boolean send, CloudSync.Choice choice) {
        Run run = begin(context, app, steam, send, choice, null);
        if (send) {
            sender = run;
            try { context.startForegroundService(new Intent(context, KeepAlive.class)); }
            catch (RuntimeException e) { Work.warn("steam service: " + e.getClass().getSimpleName(), null); }   /* it runs without */
        }
        return run;
    }

    interface Ended { void ended(boolean again); }

    /** A run of SteamAfterPlay's job, which keeps the process alive itself. */
    static Run background(Context context, int app, JSONObject steam, Ended ended) { return begin(context, app, steam, true, null, ended); }

    private static Run begin(Context context, int app, JSONObject steam, boolean send, CloudSync.Choice choice, Ended ended) {
        Run run = current = new Run(context.getApplicationContext(), app, steam, send, choice, ended);
        new Thread(run::work, "steam-sync").start();
        return run;
    }

    static final class Run {
        final boolean send;
        final CloudSync.Choice choice;
        final CloudSync.Fetching fetching = new CloudSync.Fetching();
        /** After the end: null when Steam could not be asked, the sign-in is over or the account does not own the game. */
        CloudSync.Result result;
        boolean failed, finished;   /* UI thread */
        /** Both sides were compared and this device is settled: what failed after that is only the sending. */
        volatile boolean settled;
        /** Files are being changed: stopping would have to wait for that, too long for the UI thread with large saves. */
        volatile boolean changing;
        /** Where the saves of this run are. */
        final File place;
        /** Something was sent, and all of it arrived. */
        volatile boolean sent;

        private final Context context;
        private final int app;
        private final JSONObject steam;
        private final Ended ended;
        private SteamSession session;
        private SteamFiles files;
        private boolean stopped;

        private Run(Context context, int app, JSONObject steam, boolean send, CloudSync.Choice choice, Ended ended) {
            this.context = context;
            this.app = app;
            this.steam = steam;
            place = files(context, steam).base;
            this.send = send;
            this.choice = choice;
            this.ended = ended;
        }

        synchronized boolean stopped() { return stopped; }
        /** Whether a job started it. */
        boolean job() { return ended != null; }

        /** The cloud, with a notification while saves are on their way in the background. */
        private CloudSync.Cloud told(CloudSync.Cloud cloud) {
            return new CloudSync.Cloud() {
                @Override public List<CloudSync.Entry> list() throws IOException, InterruptedException { return cloud.list(); }
                @Override public void fetching(long total) { cloud.fetching(total); }
                @Override public void download(CloudSync.Entry entry, File to) throws IOException, InterruptedException { cloud.download(entry, to); }
                @Override public void send(Map<String, File> files, List<String> deleted, CloudSync.Sent done) throws IOException, InterruptedException {
                    if (ended != null) MAIN.post(() -> { if (!finished) SteamAfterPlay.sending(context); });
                    cloud.send(files, deleted, done);
                    sent = true;
                }
            };
        }

        private void work() {
            CloudSync.Result found = null;
            boolean bad = false;
            try {
                SteamSession.enter(this::stopped);
                try {
                    pass(() -> { });
                    SteamSession opened = new SteamSession(new SteamAccount(context).region());
                    try {
                        synchronized (this) { session = opened; }
                        found = talk(opened);
                    }
                    finally { opened.close(); }
                } finally { SteamSession.leave(); }
            } catch (Throwable e) {   /* errors of the library too: the launcher goes on without Steam */
                bad = true;
                /* Only the kind: a message of the library could name the account. */
                Work.warn("steam sync: " + (e.getClass() == IOException.class || e instanceof SteamSession.RefusedException
                    ? e.getMessage() : e.getClass().getSimpleName()), null);
            }
            final CloudSync.Result answer = found;
            final boolean error = bad;
            MAIN.post(() -> {
                finished = true;
                failed = error;
                result = answer;
                boolean again = send && SteamAfterPlay.ended(context, this);
                if (ended != null) ended.ended(again);
                if (current == this && watcher != null) watcher.run();
            });
        }

        private CloudSync.Result talk(SteamSession session) throws IOException, InterruptedException {
            SteamAccount account = new SteamAccount(context);
            SteamSession.Login login = account.login();
            if (login == null) return null;
            pass(() -> { });
            try { session.logOn(login); }
            catch (SteamSession.RefusedException refused) {
                if (!refused.signInAgain()) throw refused;
                Work.warn("steam sync: " + refused.getMessage(), null);
                pass(account::end);
                return null;
            }
            pass(() -> { account.region(session.region()); account.id(session.accountId()); });
            String name = session.displayName();
            /* Before the game starts time is short, so a licence seen earlier counts. */
            boolean owns = !send && Boolean.TRUE.equals(account.status().owns) || session.owns(app);
            pass(() -> account.answered(name, owns));
            if (!owns) return null;
            SteamFiles cloud = new SteamFiles(session, app, steam.optJSONObject("saves") != null, Build.MODEL, fetching);
            synchronized (this) { files = cloud; }
            if (context.getExternalFilesDir(null) == null) throw new IOException("the device's storage is not there");
            if (!ready(context, steam)) throw new IOException("the game is not there");
            synchronized (TURN) {
                pass(() -> { });
                return record(context, steam).run(told(cloud), this::change, session.accountId(), name, send, choice);
            }
        }

        /** What changes files happens here or not at all: stop() waits for a step under way, and none follows it. */
        private synchronized void pass(CloudSync.Step step) throws IOException {
            if (stopped) throw new IOException("the sync was stopped");
            step.run();
        }

        /** A step on the save folder, never while the game runs, however it was started. */
        private void change(CloudSync.Step step) throws IOException {
            changing = true;
            try {
                pass(() -> {
                    if (gameRuns(context)) throw new IOException("the game runs");
                    step.run();
                    settled = true;
                });
            } finally { changing = false; }
        }

        /** Whether this run is about the saves that the game would play with now. */
        boolean here() { return place.equals(files(context, steam).base); }

        /** The game starts: nothing changes on this device any more, but saves already on their way arrive. They are
         *  copies, so the game does not disturb them. */
        void leave() {
            synchronized (this) {
                if (files != null && files.sending()) {
                    stopped = true;
                    if (current == this) current = null;
                    return;
                }
            }
            stop();
        }

        void stop() {
            final SteamSession open;
            final SteamFiles transfer;
            synchronized (this) { stopped = true; open = session; transfer = files; }
            new Thread(() -> {   /* closing uses the network */
                if (transfer != null) transfer.stop();
                if (open != null) open.close();
            }, "steam-close").start();
            if (current == this) current = null;
        }
    }

    /** Keeps the process while saves are sent and the player has left the launcher. */
    public static final class KeepAlive extends Service {
        private static final int ID = 3;

        @Override public IBinder onBind(Intent intent) { return null; }

        @Override public int onStartCommand(Intent intent, int flags, int id) {
            Work.WorkService.channel(this);
            PendingIntent tap = PendingIntent.getActivity(this, 0, new Intent(this, LauncherActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            Notification n = new Notification.Builder(this, Work.WorkService.CHANNEL).setContentIntent(tap).setOngoing(true)
                .setSmallIcon(Work.WorkService.icon(this, true)).setContentTitle(SteamTexts.t(this, SteamTexts.SENDING))
                .setProgress(0, 0, true).build();
            try {
                if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
                else startForeground(ID, n);
            } catch (IllegalStateException e) {   /* the day's time for such services is used up; the run goes on without */
                Work.warn("steam service: " + e.getClass().getSimpleName(), null);
                stopSelf();
                return START_NOT_STICKY;
            }
            MAIN.removeCallbacks(tick);
            MAIN.post(tick);
            return START_NOT_STICKY;
        }

        private final Runnable tick = new Runnable() {
            @Override public void run() {
                Run run = sender;
                if (run != null && !run.finished) { MAIN.postDelayed(this, 500); return; }
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
            }
        };

        /** Android 15 limits the time of such services and calls this; the platform the launcher is compiled against may be
         *  older, so there is no @Override. The run itself may still end on its own. */
        public void onTimeout(int id, int type) { stopSelf(); }

        @Override public void onDestroy() {
            MAIN.removeCallbacks(tick);
            super.onDestroy();
        }
    }
}
