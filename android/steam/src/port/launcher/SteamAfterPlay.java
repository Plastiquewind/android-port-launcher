package port.launcher;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import org.json.JSONObject;

/** Sends the saves after the game without the launcher on the screen. The game's process binds to Watch, a small process
 *  of its own that outlives it; the end of the binding is the end of the game, however it came. Then a job sends the
 *  saves: Android lets a job run in the background and holds it back until there is a network. */
final class SteamAfterPlay {
    private static final int AT_ONCE = 57310, LATER = 57311, OFFLINE = 57312;   /* job ids of the app */
    private static final int SENDING = 5, RESULT = 4;          /* notification ids; 3 is KeepAlive's */
    private static final long LATER_MS = 15 * 60_000L, RETRY_MS = 30_000L, OFFLINE_MS = 2000L;
    /** What the notifications said since the game was played: that the saves are not sent yet, or that they are on their way. */
    private static final String TOLD = "told", NOT_YET = "1", ON_THEIR_WAY = "2";
    /** The launcher is opened to ask the question about different saves. */
    static final String EXTRA_ASK = "launcher.steam.ask";

    private static ServiceConnection connection;   /* in the game's process, until it ends */

    private SteamAfterPlay() { }

    private static JSONObject settings(Context context) {
        JSONObject app = Spec.get(context).json.optJSONObject("app"), steam = app == null ? null : app.optJSONObject("steam");
        return steam == null ? new JSONObject() : steam;
    }
    static int app(JSONObject steam) { return steam.optInt("appId"); }
    /** Whether the saves go to Steam Cloud: not with "saves": false, for a game whose saves Steam keeps in another way. */
    static boolean syncs(JSONObject steam) { return !Boolean.FALSE.equals(steam.opt("saves")); }
    static String saves(JSONObject steam) { return steam.optString("saves", "userdata/SteamCloud"); }
    private static CloudSync record(Context context) { return SteamSync.record(context, saves(settings(context))); }

    private static boolean signedIn(Context context) {
        SteamAccount.Status status = new SteamAccount(context).status();
        return status.signedIn && !Boolean.FALSE.equals(status.owns);
    }

    /** In the game's process (ExtraCard.gameStarted). Without a sign-in no process is started. */
    static void watch(Context context) {
        if (connection != null || !syncs(settings(context)) || !signedIn(context)) return;
        connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder service) { }
            @Override public void onServiceDisconnected(ComponentName name) { }
        };
        /* Also for a start without the launcher: this play counts, and what the notifications said is old. */
        clear(context);
        record(context).starting(System.currentTimeMillis());
        context.bindService(new Intent(context, Watch.class), connection, Context.BIND_AUTO_CREATE | Context.BIND_NOT_FOREGROUND);
    }

    public static final class Watch extends Service {
        @Override public IBinder onBind(Intent intent) {
            /* In case this process ends together with the game, as when the player swipes it away. */
            schedule(this, false);
            return new Binder();
        }

        @Override public boolean onUnbind(Intent intent) {
            if (!record(this).played()) return false;
            schedule(this, true);
            if (!online(this)) tellOffline(this);
            return false;
        }
    }

    /** The job that sends waits for a network, so another one tells that; not at once, as the launcher may be opening. */
    private static void tellOffline(Context context) {
        try {
            context.getSystemService(JobScheduler.class).schedule(new JobInfo.Builder(OFFLINE, new ComponentName(context, Send.class))
                .setMinimumLatency(OFFLINE_MS).setOverrideDeadline(OFFLINE_MS).build());
        } catch (RuntimeException e) { Work.warn("steam job: " + e.getClass().getSimpleName(), null); }
    }

    /** Both jobs outlive a restart of the device. */
    static void schedule(Context context, boolean atOnce) {
        JobScheduler jobs = context.getSystemService(JobScheduler.class);
        JobInfo.Builder job = new JobInfo.Builder(atOnce ? AT_ONCE : LATER, new ComponentName(context, Send.class))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true);
        if (atOnce) {
            job.setBackoffCriteria(RETRY_MS, JobInfo.BACKOFF_POLICY_EXPONENTIAL);
            if (Build.VERSION.SDK_INT >= 31) job.setExpedited(true);
        } else job.setMinimumLatency(LATER_MS).setBackoffCriteria(LATER_MS, JobInfo.BACKOFF_POLICY_LINEAR);
        try {
            if (jobs.schedule(job.build()) == JobScheduler.RESULT_SUCCESS) {
                if (atOnce) jobs.cancel(LATER);
                return;
            }
        } catch (RuntimeException e) { Work.warn("steam job: " + e.getClass().getSimpleName(), null); }
        if (!atOnce || Build.VERSION.SDK_INT < 31) return;
        /* The day's share of expedited jobs is used up: an ordinary one comes a little later. */
        try { jobs.schedule(job.setExpedited(false).build()); }
        catch (RuntimeException e) { Work.warn("steam job: " + e.getClass().getSimpleName(), null); }
    }

    private static boolean online(Context context) {
        ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
        Network network = manager.getActiveNetwork();
        NetworkCapabilities can = network == null ? null : manager.getNetworkCapabilities(network);
        return can != null && can.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
    }

    /** In the launcher's process, where every sync runs. */
    public static final class Send extends JobService {
        private final Handler handler = new Handler(Looper.getMainLooper());
        private SteamSync.Run run;
        private int owner;   /* the job that run belongs to */

        @Override public boolean onStartJob(JobParameters job) {
            CloudSync record = record(this);
            boolean unsent = signedIn(this) && record.status().unsent;
            if (job.getJobId() == OFFLINE) {
                if (unsent && !LauncherActivity.visible && !SteamSync.gameRuns(this) && !online(this)) notSent(this);
                return false;
            }
            SteamSync.Run other = SteamSync.current();
            boolean busy = other != null && !other.finished;
            if (!busy) manager(this).cancel(SENDING);   /* of a process that was ended while it sent */
            if (!unsent) return false;
            if (SteamSync.gameRuns(this)) {
                /* Its end schedules a job; until then the reserve starts anew, else its waits would grow while the game runs. */
                handler.post(() -> { jobFinished(job, false); schedule(getApplicationContext(), false); });
                return true;
            }
            if (busy || record.justStarted(System.currentTimeMillis())) {
                handler.post(() -> jobFinished(job, true));
                return true;
            }
            owner = job.getJobId();
            JSONObject steam = settings(this);
            run = SteamSync.background(this, app(steam), saves(steam), again -> jobFinished(job, again));
            return true;
        }

        @Override public boolean onStopJob(JobParameters job) {
            if (job.getJobId() == OFFLINE) return false;
            if (run != null && !run.finished && owner == job.getJobId()) {
                run.stop();
                tellOffline(this);   /* when it was the network that went away */
            }
            return true;
        }
    }

    /* ----------------------------------------------------- notifications */

    /** Saves are on their way while nobody looks at the launcher. */
    static void sending(Context context) {
        if (LauncherActivity.visible || SteamSync.gameRuns(context)) return;
        clear(context);
        State.put(context, SteamSync.RECORD, TOLD, ON_THEIR_WAY);
        manager(context).notify(SENDING, base(context, SteamTexts.SENDING, false).setOngoing(true).setProgress(0, 0, true).build());
    }

    /** A run that sends has ended, in the background or after the player left the launcher. True: try again later. */
    static boolean ended(Context context, SteamSync.Run run) {
        if (run.job()) manager(context).cancel(SENDING);
        if (run.stopped() || run.failed && SteamSync.gameRuns(context)) return false;   /* the end of that game sends */
        if (run.failed && !run.job() && signedIn(context) && record(context).status().unsent) schedule(context, true);
        boolean different = run.result != null && run.result.outcome != CloudSync.Outcome.SAME;
        if (LauncherActivity.visible) clear(context);   /* the card tells it */
        else if (different) {
            Notification.Builder n = base(context, SteamTexts.CONFLICT, true).setContentText(SteamTexts.t(context, SteamTexts.NOTHING_CHANGED));
            n.addAction(new Notification.Action.Builder(null, SteamTexts.t(context, SteamTexts.CHOOSE), open(context, true)).build());
            manager(context).notify(RESULT, n.build());
        } else if (run.failed) notSent(context);
        else if (new SteamAccount(context).status().ended) notSent(context);
        else if (run.sent || run.result != null && !told(context).isEmpty()) {   /* or an earlier run was cut off after it had sent all */
            State.update(context, SteamSync.RECORD, values -> values.remove(TOLD));
            manager(context).notify(RESULT, base(context, SteamTexts.SENT, false).setContentText(SteamTexts.t(context, SteamTexts.SENT_WHY)).build());
        } else clear(context);   /* an earlier "not yet" no longer holds */
        return run.failed;
    }

    private static String told(Context context) { return State.get(context, SteamSync.RECORD, TOLD, ""); }

    /** Once for each time the game was played, and only when it did save something. */
    private static void notSent(Context context) {
        if (told(context).equals(NOT_YET)) return;
        try { if (!record(context).changed()) return; }
        catch (java.io.IOException e) { return; }
        State.put(context, SteamSync.RECORD, TOLD, NOT_YET);
        boolean ended = new SteamAccount(context).status().ended;
        String why = SteamTexts.t(context, ended ? SteamTexts.ENDED_WHY : SteamTexts.NOT_SENT_WHY);
        manager(context).notify(RESULT, base(context, SteamTexts.NOT_SENT, false).setContentText(why)
            .setStyle(new Notification.BigTextStyle().bigText(why)).build());
    }

    /** The launcher is in front, the game starts or saves are on their way: what the notification said is old. */
    static void clear(Context context) {
        manager(context).cancel(RESULT);
        State.update(context, SteamSync.RECORD, values -> values.remove(TOLD));
    }

    private static NotificationManager manager(Context context) { return context.getSystemService(NotificationManager.class); }

    private static Notification.Builder base(Context context, int title, boolean ask) {
        Work.WorkService.channel(context);
        return new Notification.Builder(context, Work.WorkService.CHANNEL).setSmallIcon(Work.WorkService.icon(context, title == SteamTexts.SENDING))
            .setContentTitle(SteamTexts.t(context, title)).setContentIntent(open(context, ask)).setAutoCancel(true).setOnlyAlertOnce(true);
    }

    /** Opens the launcher over whatever its task shows: a game in there must not be closed. The action keeps Android from only
     *  bringing the task to the front, which would lose the question. */
    private static PendingIntent open(Context context, boolean ask) {
        Intent launcher = new Intent(context, LauncherActivity.class).setAction(EXTRA_ASK).putExtra(LauncherActivity.EXTRA_SHOW, true)
            .putExtra(EXTRA_ASK, ask).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(context, ask ? RESULT : SENDING, launcher, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }
}
