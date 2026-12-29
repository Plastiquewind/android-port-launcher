package port.launcher;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.text.format.DateFormat;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.concurrent.TimeoutException;
import org.json.JSONObject;

/** The Steam card on the Game page, its dialogs, and the sync around playing. Without a sign-in nothing here touches
 *  the network, and whatever Steam answers, the game can be played. */
final class SteamCard extends ExtraCard {
    private static final long APPROVAL_MS = 5 * 60_000L, PLAY_WAIT_MS = 10_000L, MOMENT_MS = 400L, FETCH_POLL_MS = 200L, GAME_POLL_MS = 2000L;
    private static final int NOTIFICATIONS = 57;   /* request code; the launcher does nothing more on the answer */
    private static final String STEAM_APP = "com.valvesoftware.android.steam.community";

    private final Activity activity;
    private final Ui ui;
    private final int app;
    private final JSONObject steam;
    private final boolean cloud;   /* else only the download needs the account */
    private final SteamAccount account;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private LinearLayout holder;
    private final Runnable watcher = this::changed;
    private Task task;             /* the sign-in under way */
    private SteamSync.Run asked;   /* a sync the player waits for */
    private Starting starting;     /* from Play to the game's start */
    private boolean unreachable;   /* the last sync got no answer: not kept, the next one may */
    private SignInDialog dialog;
    private AlertDialog question;
    private final SteamDownloadCard download;

    SteamCard(Activity activity, Ui ui, JSONObject steam) {
        this.activity = activity;
        this.ui = ui;
        app = SteamAfterPlay.app(steam);
        this.steam = steam;
        cloud = SteamAfterPlay.syncs(steam);
        account = new SteamAccount(activity);
        download = new SteamDownloadCard((LauncherActivity) activity, ui, app, steam, this);
    }

    /** Made anew each time: the player may have chosen another folder for the game. */
    private CloudSync record() { return SteamSync.record(activity, steam); }
    /** Whether there is something to sync now: saves in the game's folder wait until the game is there. */
    private boolean syncs() { return cloud && SteamSync.ready(activity, steam); }

    @Override void attach(LinearLayout holder) {
        this.holder = holder;
        SteamSync.watch(watcher);
        show();
    }

    @Override void resume() {
        if (!syncs()) { show(); return; }
        SteamAfterPlay.clear(activity);
        show();
        if (activity.getIntent().getBooleanExtra(SteamAfterPlay.EXTRA_ASK, false)) {   /* its notification was tapped */
            activity.getIntent().removeExtra(SteamAfterPlay.EXTRA_ASK);
            SteamSync.Run run = SteamSync.current();
            if (run != null && !run.finished) asked = run;   /* its question is the same one */
            else syncNow();
        }
        handler.removeCallbacks(afterPlay);
        handler.post(afterPlay);
    }

    @Override void newIntent(Intent intent) {
        if (intent.getBooleanExtra(SteamAfterPlay.EXTRA_ASK, false)) activity.getIntent().putExtra(SteamAfterPlay.EXTRA_ASK, true);
    }

    @Override void destroy() {
        SteamSync.unwatch(watcher);
        if (starting != null) starting.abandon();
        if (dialog != null) dialog.close();
        if (question != null) question.dismiss();
        download.close();
        stop();
        handler.removeCallbacksAndMessages(null);
    }

    @Override boolean filesInstead(LinearLayout card, Spec.Distribution d) { return download.instead(card, d); }
    @Override View[] filesOffer(Spec.Distribution d, List<Spec.Part> missing, boolean idle) { return download.offer(d, missing, idle); }
    @Override View filesMore(Spec.Distribution d, boolean idle) { return download.more(d, idle); }
    @Override String missing(Spec.Distribution d, Spec.Option o, String value) { return download.missing(d, o, value); }
    @Override String instead(Spec.Distribution d, Spec.Option o) { return download.instead(d, o); }
    @Override String reads(Spec.Distribution d, Spec.Part p) { return download.reads(d, p); }
    @Override void tick() { download.tick(); }
    @Override void ready() { download.ready(); }
    @Override void picked(File folder) { download.picked(folder); }

    /* --------------------------------------------------------------- card */

    SteamAccount.Status status() { return account.status(); }
    java.util.Map<Integer, Boolean> licences() { return account.licences(); }

    void show() {
        View focused = holder.findFocus();
        Object tag = focused != null ? focused.getTag() : null;
        holder.removeAllViews();
        LinearLayout card = ui.card(holder);
        card.addView(ui.heading(t(cloud ? SteamTexts.TITLE : SteamTexts.STEAM)));
        SteamAccount.Status status = account.status();
        if (!status.signedIn) {
            card.addView(ui.label(t(status.ended ? SteamTexts.ENDED : cloud ? SteamTexts.PITCH : SteamTexts.STEAM_PITCH), 15, ui.text));
            card.addView(ui.label(t(!status.ended ? SteamTexts.WHY : cloud ? SteamTexts.ENDED_WHY : SteamTexts.STEAM_ENDED_WHY), 13, ui.muted));
            card.addView(ui.buttons(ui.button(t(SteamTexts.SIGN_IN), Ui.SECONDARY, this::signIn)));
            card.addView(ui.label(t(SteamTexts.UNOFFICIAL), 12, ui.muted));
        } else {
            card.addView(ui.label(status.name.isEmpty() ? t(SteamTexts.SIGNED_IN_UNNAMED)
                : SteamTexts.fmt(activity, SteamTexts.SIGNED_IN, status.name), 15, ui.text));
            if (syncs()) sync(card, status);
            else {
                TextView out = ui.button(t(SteamTexts.SIGN_OUT), Ui.SECONDARY, this::askSignOut);
                boolean owns = !Boolean.FALSE.equals(status.owns);
                if (!owns) card.addView(ui.label(t(SteamTexts.STEAM_NOT_OWNED), 13, ui.error));
                card.addView(owns ? ui.buttons(out) : ui.buttons(ui.button(t(SteamTexts.OTHER_ACCOUNT), Ui.SECONDARY, this::signIn), out));
            }
        }
        if (tag == null) return;
        View next = holder.findViewWithTag(tag);
        if (next == null) next = LauncherActivity.firstButton(holder);
        if (next != null) next.requestFocus();
    }

    /** How it stands with the saves. */
    private void sync(LinearLayout card, SteamAccount.Status status) {
        SteamSync.Run run = SteamSync.current();
        CloudSync.Status sync = record().status();
        String last = sync.time > 0 ? when(sync.time) : "";
        TextView button = null;
        int line;
        if (run != null && !run.finished) {
            line = SteamTexts.COMPARING;
            button = ui.button(Texts.t(activity, Texts.STOP), Ui.SECONDARY, this::stopSync);
        } else if (Boolean.FALSE.equals(status.owns)) {
            line = SteamTexts.NOT_OWNED;
            button = ui.button(t(SteamTexts.OTHER_ACCOUNT), Ui.SECONDARY, this::signIn);
        } else if (unreachable) {
            line = last.isEmpty() ? SteamTexts.UNREACHABLE : SteamTexts.UNREACHABLE_SINCE;
            button = ui.button(Texts.t(activity, Texts.TEX_RESCAN), Ui.SECONDARY, this::syncNow);
        } else if (sync.undecided) {
            line = SteamTexts.UNDECIDED;
            button = ui.button(t(SteamTexts.CHOOSE), Ui.SECONDARY, this::syncNow);
        } else if (sync.unsent) {
            line = SteamTexts.UNSENT;
            button = ui.button(Texts.t(activity, Texts.TEX_RESCAN), Ui.SECONDARY, this::syncNow);
        } else {
            line = last.isEmpty() ? SteamTexts.NEVER : SteamTexts.IN_SYNC;
            button = ui.button(t(SteamTexts.SYNC_NOW), Ui.SECONDARY, this::syncNow);
        }
        int colour = line == SteamTexts.COMPARING || line == SteamTexts.NEVER ? ui.muted : line == SteamTexts.NOT_OWNED ? ui.error
            : line == SteamTexts.IN_SYNC ? ui.good : Ui.WARNING;
        card.addView(ui.label(line == SteamTexts.IN_SYNC || line == SteamTexts.UNREACHABLE_SINCE
            ? SteamTexts.fmt(activity, line, last) : t(line), 13, colour));
        card.addView(line == SteamTexts.COMPARING ? ui.buttons(button)
            : ui.buttons(button, ui.button(t(SteamTexts.SIGN_OUT), Ui.QUIET, this::askSignOut)));
    }

    private String t(int id) { return SteamTexts.t(activity, id); }

    /* -------------------------------------------------------------- tasks */

    private interface Job { void run(SteamSession session) throws IOException, InterruptedException, TimeoutException; }
    private interface Keep { void run() throws IOException; }
    private interface Failed { void accept(Throwable error); }

    /** One conversation with Steam on its own thread. Its results reach the UI thread only while it is the card's
     *  current task, so one that was stopped changes nothing on the screen. */
    private final class Task {
        private SteamSession session;
        private boolean stopped;

        void start(Job job, Failed failed) {
            new Thread(() -> {
                try {
                    SteamSession opened = new SteamSession();
                    synchronized (this) {
                        session = opened;
                        if (stopped) { opened.close(); return; }
                    }
                    try { job.run(opened); }
                    finally { opened.close(); }
                } catch (Throwable e) {   /* errors of the library too: the launcher goes on without Steam */
                    synchronized (this) { if (stopped) return; }
                    /* Only the kind: a message of the library could name the account. */
                    Work.warn("steam: " + (e instanceof IOException ? e.getMessage() : e.getClass().getSimpleName()), null);
                    post(() -> failed.accept(e));
                }
            }, "steam").start();
        }

        void post(Runnable action) { handler.post(() -> { if (task == this) action.run(); }); }

        /** Keeps a result, unless the player has stopped this task: a cancelled sign-in must not be kept. */
        synchronized boolean keep(Keep result) throws IOException {
            if (stopped) return false;
            result.run();
            return true;
        }

        void enterCode(String code) {
            SteamSession open;
            synchronized (this) { open = session; }
            if (open != null) open.enterCode(code);
        }

        void stop() {
            final SteamSession open;
            synchronized (this) { stopped = true; open = session; }
            if (open != null) new Thread(open::close, "steam-close").start();   /* it uses the network */
        }
    }

    private void stop() {
        Task running = task;
        task = null;
        if (running != null) running.stop();
    }

    private void stopSync() {
        SteamSync.Run run = SteamSync.current();
        if (starting != null) starting.abandon();
        if (run != null) run.stop();
        show();
    }

    /* --------------------------------------------------------------- sync */

    /** By the player's hand: a question that comes up is asked at once. */
    private void syncNow() { sync(null); }

    private void sync(CloudSync.Choice choice) {
        if (!syncs() || task != null || SteamSync.current() != null && !SteamSync.current().finished) return;
        if (gameRuns()) { Toast.makeText(activity, t(SteamTexts.GAME_RUNS), Toast.LENGTH_LONG).show(); return; }
        unreachable = false;
        asked = SteamSync.start(activity, app, steam, true, choice);
        show();
    }

    /** After the game: what it saved goes to Steam, also when the player leaves the launcher at once. */
    private final Runnable afterPlay = new Runnable() {
        @Override public void run() {
            askNotifications();
            SteamSync.Run run = SteamSync.current();
            SteamAccount.Status status = account.status();
            if (!syncs() || !LauncherActivity.visible || starting != null || task != null || run != null && !run.finished
                || !status.signedIn || Boolean.FALSE.equals(status.owns) || !record().played()) return;
            /* The game opens the launcher just before its process ends. */
            if (gameRuns()) { handler.postDelayed(this, GAME_POLL_MS); return; }
            unreachable = false;
            SteamSync.start(activity, app, steam, true, null);
            show();
        }
    };

    private boolean gameRuns() { return SteamSync.gameRuns(activity); }

    private void changed() {
        SteamSync.Run run = SteamSync.current();
        if (run == null || !run.finished) return;
        unreachable = run.failed && !run.settled;   /* else the card tells what is not sent yet */
        boolean mine = run == asked;
        asked = null;
        show();
        if (starting != null) starting.finished(run);
        else if (mine) {
            question(run.result, false);
            askNotifications();
        }
    }

    /** Once, after the first sync: saves sent after the game are only told of by notifications. */
    private void askNotifications() {
        if (!LauncherActivity.visible || starting != null || question != null && question.isShowing()
            || !account.status().signedIn || record().status().time == 0) return;
        if (Build.VERSION.SDK_INT < 33 || Storage.granted(activity, Storage.NOTIFICATIONS)
            || "1".equals(State.get(activity, State.CHOICES, "asked.notifications", "0"))) return;
        State.put(activity, State.CHOICES, "asked.notifications", "1");
        activity.requestPermissions(new String[] {Storage.NOTIFICATIONS}, NOTIFICATIONS);
    }

    private void question(CloudSync.Result result, boolean play) {
        if (result == null || result.outcome == CloudSync.Outcome.SAME) return;
        if (question != null) question.dismiss();
        question = result.outcome == CloudSync.Outcome.CONFLICT ? new ConflictDialog(result, play).window : otherAccount(result, play);
    }

    /** What the player chose; from the card also sends, before the game only settles this device. */
    private void chosen(CloudSync.Choice choice, boolean play) {
        if (!play) sync(choice);
        else if (starting != null) starting.begin(choice);
    }

    private AlertDialog otherAccount(CloudSync.Result result, boolean play) {
        String name = account.status().name, now = name.isEmpty() ? t(SteamTexts.OTHER_UNNAMED) : name;
        AlertDialog.Builder builder = ui.dialog().setTitle(t(SteamTexts.OTHER_TITLE))
            .setMessage(SteamTexts.fmt(activity, SteamTexts.OTHER_WHY, result.before.isEmpty() ? t(SteamTexts.OTHER_UNNAMED) : result.before, now))
            .setNeutralButton(t(play ? SteamTexts.PLAY_WITHOUT : SteamTexts.NOT_NOW), (d, w) -> { if (play && starting != null) starting.go(); })
            .setPositiveButton(t(SteamTexts.THIS_DEVICE), (d, w) -> chosen(CloudSync.Choice.DEVICE, play))
            .setOnCancelListener(d -> { if (play) starting = null; });
        if (!result.steamEmpty) builder.setNegativeButton(SteamTexts.fmt(activity, SteamTexts.THOSE_OF, now), (d, w) -> chosen(CloudSync.Choice.STEAM, play));
        AlertDialog shown = ui.show(builder);
        focus(shown.getButton(AlertDialog.BUTTON_NEUTRAL));
        return shown;
    }

    /** One choice for all files that differ, the newer side chosen first. */
    private final class ConflictDialog {
        final AlertDialog window;
        private CloudSync.Choice choice;
        private final View device, steam;

        ConflictDialog(CloudSync.Result result, boolean play) {
            boolean newer = result.device.time >= result.steam.time, same = result.device.time == result.steam.time;
            Configuration screen = activity.getResources().getConfiguration();
            boolean beside = screen.screenWidthDp > screen.screenHeightDp && screen.screenWidthDp >= 560;
            LinearLayout box = new LinearLayout(activity), options = new LinearLayout(activity);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(ui.dp(24), ui.dp(12), ui.dp(24), 0);
            box.addView(ui.label(t(SteamTexts.CONFLICT_WHY), 15, 0xDDFFFFFF));
            options.setOrientation(beside ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
            device = option(SteamTexts.THIS_DEVICE, result.device, newer && !same, CloudSync.Choice.DEVICE);
            steam = option(SteamTexts.TITLE, result.steam, !newer, CloudSync.Choice.STEAM);
            LinearLayout.LayoutParams first = beside ? new LinearLayout.LayoutParams(0, -1, 1) : new LinearLayout.LayoutParams(-1, -2),
                second = beside ? new LinearLayout.LayoutParams(0, -1, 1) : new LinearLayout.LayoutParams(-1, -2);
            first.topMargin = second.topMargin = ui.dp(10);
            if (beside) second.leftMargin = ui.dp(12);
            options.addView(device, first);
            options.addView(steam, second);
            box.addView(options);
            TextView note = ui.label(t(SteamTexts.CONFLICT_NOTE), 13, 0x99FFFFFF);
            note.setPadding(0, ui.dp(10), 0, 0);
            box.addView(note);
            ScrollView scroll = new ScrollView(activity);
            scroll.setFocusable(false);
            scroll.addView(box);
            window = ui.show(ui.dialog().setTitle(t(SteamTexts.CONFLICT)).setView(scroll)
                .setNeutralButton(t(play ? SteamTexts.PLAY_WITHOUT : SteamTexts.LATER), (d, w) -> { if (play && starting != null) starting.go(); })
                .setPositiveButton(t(play ? SteamTexts.USE_AND_PLAY : SteamTexts.USE), (d, w) -> chosen(choice, play))
                .setOnCancelListener(d -> { if (play) starting = null; }));
            window.setCanceledOnTouchOutside(false);
            choose(newer ? CloudSync.Choice.DEVICE : CloudSync.Choice.STEAM);
            focus(newer ? device : steam);
        }

        private View option(int title, CloudSync.Side side, boolean newer, CloudSync.Choice value) {
            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(10));
            RadioButton head = new RadioButton(activity);
            head.setText(t(title));
            head.setTextSize(16);
            head.setTextColor(Color.WHITE);
            head.setButtonTintList(ColorStateList.valueOf(ui.accent));
            head.setClickable(false);
            head.setFocusable(false);
            row.addView(head);
            row.addView(ui.label(SteamTexts.fmt(activity, SteamTexts.SAVED_AT, when(side.time)), 14, 0xCCFFFFFF));
            List<String> names = new ArrayList<>(side.names);
            String list = String.join(", ", names.subList(0, Math.min(3, names.size()))) + (names.size() > 3 ? "…" : "");
            row.addView(ui.label(SteamTexts.fmt(activity, SteamTexts.CHANGED_FILES, names.size(), list), 14, 0xCCFFFFFF));
            if (newer) row.addView(ui.label(t(SteamTexts.NEWER), 13, ui.good));
            row.setFocusable(true);
            row.setTag(head);
            row.setOnClickListener(v -> choose(value));
            row.setOnFocusChangeListener((v, on) -> look(v));
            return row;
        }

        private void choose(CloudSync.Choice value) {
            choice = value;
            ((RadioButton) device.getTag()).setChecked(value == CloudSync.Choice.DEVICE);
            ((RadioButton) steam.getTag()).setChecked(value == CloudSync.Choice.STEAM);
            look(device);
            look(steam);
        }

        private void look(View option) {
            GradientDrawable back = new GradientDrawable();
            boolean on = ((RadioButton) option.getTag()).isChecked();
            back.setColor(on ? 0xFF36404B : 0xFF383838);
            back.setCornerRadius(ui.dp(10));
            back.setStroke(ui.dp(option.isFocused() ? 3 : 1), option.isFocused() ? Color.WHITE : on ? ui.accent : 0xFF6B6B6B);
            option.setBackground(back);
        }
    }

    /* A new window can start in touch mode although the launcher is steered with a gamepad. */
    void focus(View view) {
        if (!holder.isInTouchMode()) view.setFocusableInTouchMode(true);
        view.post(view::requestFocus);
    }

    private String when(long time) {
        Calendar then = Calendar.getInstance(), day = Calendar.getInstance();
        then.setTimeInMillis(time);
        String clock = DateFormat.getTimeFormat(activity).format(new Date(time));
        for (int text : new int[] {SteamTexts.TODAY, SteamTexts.YESTERDAY}) {
            if (then.get(Calendar.YEAR) == day.get(Calendar.YEAR) && then.get(Calendar.DAY_OF_YEAR) == day.get(Calendar.DAY_OF_YEAR))
                return SteamTexts.fmt(activity, text, clock);
            day.add(Calendar.DAY_OF_YEAR, -1);
        }
        return DateFormat.getDateFormat(activity).format(new Date(time)) + " " + clock;
    }

    /* --------------------------------------------------------------- play */

    @Override boolean beforePlay(Runnable go) {
        SteamAccount.Status status = account.status();
        if (!syncs() || !status.signedIn || Boolean.FALSE.equals(status.owns)) return false;
        if (starting != null) return true;
        if (gameRuns()) {   /* another edition, or one on its way out: no sync beside it, but this start counts too */
            SteamSync.Run run = SteamSync.current();
            if (run != null) run.leave();
            record().starting(System.currentTimeMillis());
            return false;
        }
        starting = new Starting(go);
        starting.begin(null);
        return true;
    }

    /** From Play to the game: newer saves come first, but the game starts whatever Steam does. Saves in the game's folder
     *  can be many megabytes: once their download has begun, the game waits for as long as something arrives. */
    private final class Starting {
        private final Runnable game;
        private SteamSync.Run run;
        private CloudSync.Choice choice;
        private AlertDialog window;
        private final boolean large = steam.optJSONObject("saves") != null;
        private Runnable fetched;   /* shows how far the download is, while the window is there */

        private final Runnable announce = () -> {
            ProgressBar bar = ui.progress();
            bar.setIndeterminate(true);
            LinearLayout box = new LinearLayout(activity);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(ui.dp(24), ui.dp(12), ui.dp(24), 0);
            TextView text = ui.label(t(SteamTexts.COMPARING), 15, 0xDDFFFFFF);
            box.addView(text);
            box.addView(bar, new LinearLayout.LayoutParams(-1, ui.dp(12)));
            fetched = () -> fetched(text, bar);
            if (large) handler.post(fetched);
            window = ui.show(ui.dialog().setTitle(t(SteamTexts.STARTING)).setView(box)
                .setPositiveButton(t(SteamTexts.PLAY_WITHOUT), (d, w) -> go()).setOnCancelListener(d -> abandon()));
            window.setCanceledOnTouchOutside(false);
            if (large) window.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            focus(window.getButton(AlertDialog.BUTTON_POSITIVE));
        };
        private final Runnable late = this::late, soon = this::go;

        private void late() {
            if (large && (run.changing || run.fetching.advanced())) { handler.postDelayed(late, PLAY_WAIT_MS); return; }
            unsynced();
            go();
        }

        private void fetched(TextView text, ProgressBar bar) {
            /* A sync that was under way has compared both sides and only sends now, which goes on beside the game. */
            if (run.send && run.settled && !run.changing) { go(); return; }
            long total = run.fetching.total(), done = run.fetching.done();
            if (total > 0) {
                text.setText(SteamTexts.fetching(activity, done, total));
                bar.setIndeterminate(false);
                bar.setProgress((int) (done * bar.getMax() / total));
            }
            handler.postDelayed(fetched, FETCH_POLL_MS);
        }

        Starting(Runnable game) { this.game = game; }

        void begin(CloudSync.Choice choice) {
            this.choice = choice;
            SteamSync.Run before = SteamSync.current();
            /* A sync that is under way does all this one would. */
            boolean join = choice == null && before != null && !before.finished;
            if (join && !before.here()) {   /* of another folder: what it sends still arrives, and the new run waits for it */
                before.leave();
                join = false;
            }
            run = join ? before : SteamSync.start(activity, app, steam, false, choice);
            show();
            handler.postDelayed(announce, choice == null ? MOMENT_MS : 0);
            /* After a choice the game waits: starting with the other saves is not what the player asked for. */
            if (choice == null) handler.postDelayed(late, PLAY_WAIT_MS);
        }

        private void quiet() {
            handler.removeCallbacks(announce);
            handler.removeCallbacks(late);
            if (fetched != null) handler.removeCallbacks(fetched);
            handler.removeCallbacks(soon);
            if (window != null) window.dismiss();
            window = null;
        }

        void finished(SteamSync.Run ended) {
            if (ended != run) return;
            quiet();
            if (!LauncherActivity.visible) { starting = null; return; }   /* the player went elsewhere */
            if (ended.result != null && ended.result.outcome != CloudSync.Outcome.SAME) { question(ended.result, true); return; }
            if (ended.failed && !ended.settled) unsynced();
            if (ended.failed && !ended.settled && choice != null) { starting = null; return; }
            go();
        }

        private void unsynced() { Toast.makeText(activity, t(SteamTexts.UNREACHABLE), Toast.LENGTH_LONG).show(); }

        void abandon() {
            quiet();
            starting = null;
            if (run != null && !run.finished && !run.send && !run.changing) run.stop();
            show();
        }

        void go() {
            quiet();
            if (run != null && !run.finished && run.changing) { handler.postDelayed(soon, FETCH_POLL_MS); return; }
            starting = null;
            if (run != null && !run.finished) run.leave();
            if (!LauncherActivity.visible) { show(); return; }
            record().starting(System.currentTimeMillis());
            game.run();
        }
    }

    /* ----------------------------------------------------------- sign out */

    private void askSignOut() {
        question = ui.show(ui.dialog().setTitle(t(SteamTexts.SIGN_OUT_ASK)).setMessage(t(cloud ? SteamTexts.SIGN_OUT_WHY : SteamTexts.STEAM_SIGN_OUT_WHY))
            .setNegativeButton(Texts.t(activity, Texts.CANCEL), null)
            .setPositiveButton(t(SteamTexts.SIGN_OUT), (d, which) -> {
                SteamSync.Run run = SteamSync.current();
                if (starting != null) starting.abandon();
                if (run != null) run.stop();
                unreachable = false;
                record().signedOut();
                try { account.signOut(); }
                catch (IOException e) { Work.warn("steam: " + e.getMessage(), null); }
                show();
            }));
    }

    private void signIn() { signIn(syncs() ? this::syncNow : download::library); }

    /** then: what the player signs in for. */
    void signIn(Runnable then) {
        if (task != null || dialog != null || starting != null) return;
        dialog = new SignInDialog(then);
        dialog.begin();
    }

    /* ------------------------------------------------------------- dialog */

    private static final int[] BUTTONS = {AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL};

    /** BUSY: Steam is asked. APPROVAL: the player approves in the Steam app. */
    private enum Page { QR, PASSWORD, BUSY, APPROVAL, CODE }

    /** Begins with the QR code. The password is for players whose Steam app is on this device, or who have none. */
    private final class SignInDialog {
        private final FrameLayout content = new FrameLayout(activity) {
            @Override protected void onConfigurationChanged(Configuration now) {
                super.onConfigurationChanged(now);
                SignInDialog.this.draw();
            }
        };
        private final AlertDialog window;
        private final Runnable then;
        private Page page = Page.QR;
        private String link;       /* the code on the screen; null: words in its place */
        private int words = SteamTexts.GETTING_CODE;
        private Runnable again;
        /* The sign-in by password. The fields outlive a redraw; the password leaves its field when it is sent. */
        private final EditText name, password, code;
        private String fault;      /* what Steam did not accept, below the fields */
        private boolean approvable, codeToo, email;   /* what Steam takes for this sign-in */

        SignInDialog(Runnable then) {
            this.then = then;
            window = new AlertDialog(activity, android.R.style.Theme_Material_Dialog_Alert) {
                @Override public void onBackPressed() {
                    if (page == Page.PASSWORD) begin();
                    else if (page == Page.CODE && approvable) askApproval();
                    else super.onBackPressed();
                }
            };
            window.setTitle(t(SteamTexts.DIALOG));
            window.setView(content);
            for (int which : BUTTONS) window.setButton(which, " ", (DialogInterface.OnClickListener) null);
            name = field(SteamTexts.ACCOUNT_NAME, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, View.AUTOFILL_HINT_USERNAME);
            password = field(SteamTexts.PASSWORD, InputType.TYPE_TEXT_VARIATION_PASSWORD, View.AUTOFILL_HINT_PASSWORD);
            code = field(SteamTexts.GUARD_CODE, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS, null);
            code.setGravity(Gravity.CENTER);
            code.setTextSize(22);
            code.setLetterSpacing(0.3f);
            name.setImeOptions(name.getImeOptions() | EditorInfo.IME_ACTION_NEXT);
            for (EditText last : new EditText[] {password, code}) {
                last.setImeOptions(last.getImeOptions() | EditorInfo.IME_ACTION_DONE);
                last.setOnEditorActionListener((v, action, event) -> {
                    /* The Enter key of a real keyboard comes as an event without an action. */
                    if (action != EditorInfo.IME_ACTION_DONE && (event == null || event.getAction() != KeyEvent.ACTION_DOWN)) return false;
                    send();
                    return true;
                });
            }
            window.setCanceledOnTouchOutside(false);
            window.setOnDismissListener(d -> {
                password.setText("");
                if (dialog != this) return;
                dialog = null;
                stop();
                show();
            });
            window.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            window.show();
            /* The platform keeps the keyboard from a dialog that has no field when it is made. */
            window.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
            window.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            for (int which : BUTTONS) window.getButton(which).setTextColor(ui.accent);
            focus(window.getButton(AlertDialog.BUTTON_NEGATIVE));
            draw();
        }

        private EditText field(int hint, int variation, String autofill) {
            EditText field = new EditText(window.getContext());
            field.setSingleLine(true);
            field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS | variation);
            field.setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
            field.setTextSize(16);
            field.setContentDescription(t(hint));
            field.setTypeface(Typeface.DEFAULT);   /* a password's kind of field has a monospaced one */
            field.setBackgroundTintList(ColorStateList.valueOf(ui.accent));
            field.setSaveEnabled(false);
            if (autofill != null) field.setAutofillHints(autofill);
            else field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
            field.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
                @Override public void afterTextChanged(Editable s) { ready(); }
            });
            return field;
        }

        void close() { window.dismiss(); }

        /** The QR code, with which every sign-in begins. */
        void begin() {
            stop();
            password.setText("");
            turn(Page.QR);
            say(SteamTexts.GETTING_CODE, null);
            Task mine = task = new Task();
            mine.start(session -> {
                SteamSession.Login login = session.signIn(device(), code -> mine.post(() -> code(code)), APPROVAL_MS);
                keep(mine, login);
            }, error -> failed(error instanceof TimeoutException ? SteamTexts.NOT_APPROVED : SteamTexts.NO_CONNECTION));
        }

        /** Kept at once: a connection lost after the approval must not cost the player another one. */
        private void keep(Task mine, SteamSession.Login login) {
            try { mine.keep(() -> account.save(login, "", null)); }
            catch (IOException e) {
                Work.warn("steam: " + e.getMessage(), null);
                mine.post(() -> { if (page == Page.QR) failed(SteamTexts.NOT_KEPT); else askPassword(t(SteamTexts.NOT_KEPT)); });
                return;
            }
            mine.post(this::approved);
        }

        private void turn(Page next) {
            if (page != next) hideKeyboard();
            page = next;
            /* What is typed here stays off screenshots, recordings and the list of recent apps. */
            window.getWindow().setFlags(next == Page.PASSWORD || next == Page.CODE ? WindowManager.LayoutParams.FLAG_SECURE : 0,
                WindowManager.LayoutParams.FLAG_SECURE);
        }

        /** fault: why the last attempt failed, or null. */
        private void askPassword(String fault) {
            stop();
            this.fault = fault;
            turn(Page.PASSWORD);
            draw();
            type(name.length() == 0 ? name : password);
        }

        private void askApproval() {
            turn(Page.APPROVAL);
            draw();
            /* Not on Cancel, where a gamepad's button would throw the sign-in away. */
            focus(window.getButton(steam() != null ? AlertDialog.BUTTON_POSITIVE : codeToo ? AlertDialog.BUTTON_NEUTRAL : AlertDialog.BUTTON_NEGATIVE));
        }

        private void askCode(boolean email, boolean wrong) {
            this.email = email;
            fault = wrong ? t(SteamTexts.CODE_WRONG) : null;
            code.setText("");
            turn(Page.CODE);
            draw();
            type(code);
        }

        private void send() {
            if (page == Page.CODE) {
                String typed = code.getText().toString().trim();
                if (typed.isEmpty() || task == null) return;
                task.enterCode(typed);
                turn(Page.BUSY);
                draw();
                return;
            }
            String who = name.getText().toString().trim(), secret = password.getText().toString();
            if (page != Page.PASSWORD || who.isEmpty() || secret.isEmpty()) return;
            password.setText("");
            approvable = codeToo = false;
            turn(Page.BUSY);
            draw();
            Task mine = task = new Task();
            mine.start(session -> keep(mine, session.signIn(device(), who, secret, new SteamPassword.Listener() {
                @Override public void onApproval(boolean code) { mine.post(() -> { approvable = true; codeToo = code; askApproval(); }); }
                @Override public void onCode(boolean email, boolean wrong) { mine.post(() -> askCode(email, wrong)); }
            }, APPROVAL_MS)), error -> askPassword(why(error)));
        }

        private String why(Throwable error) {
            if (error instanceof TimeoutException) return t(SteamTexts.NOT_APPROVED);
            if (!(error instanceof SteamPassword.RefusedException)) return t(SteamTexts.NO_CONNECTION);
            SteamPassword.RefusedException refused = (SteamPassword.RefusedException) error;
            switch (refused.why) {
            case WRONG: return t(SteamTexts.PASSWORD_WRONG);
            case TOO_MANY: return t(SteamTexts.TOO_MANY);
            case UNSUPPORTED: return t(SteamTexts.UNSUPPORTED);
            default: return SteamTexts.fmt(activity, SteamTexts.REFUSED, refused.result);
            }
        }

        private void type(EditText field) {
            field.setFocusableInTouchMode(true);
            field.requestFocus();
            field.post(() -> {
                if (field.getWindowToken() != null) activity.getSystemService(InputMethodManager.class).showSoftInput(field, 0);
            });
        }

        private void hideKeyboard() {
            activity.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(content.getWindowToken(), 0);
        }

        /** What follows, a sync or the question about the download, also asks for the name and the licence. */
        private void approved() {
            dialog = null;   /* before dismissing, whose listener would stop the question */
            task = null;
            window.dismiss();
            show();
            then.run();
        }

        private void failed(int why) {
            task = null;
            say(why, this::begin);
        }

        private void code(String next) {
            link = next;
            words = SteamTexts.GETTING_CODE;
            draw();
        }

        private void say(int text, Runnable again) {
            link = null;
            words = text;
            this.again = again;
            draw();
        }

        private void draw() {
            Configuration screen = activity.getResources().getConfiguration();
            boolean beside = screen.screenWidthDp > screen.screenHeightDp && screen.screenWidthDp >= 560;
            /* At the top of a low screen the keyboard leaves room for the fields. */
            window.getWindow().setGravity(beside && (page == Page.PASSWORD || page == Page.CODE) ? Gravity.TOP : Gravity.CENTER);
            if (page != Page.QR) {
                View typed = content.findFocus();   /* turning the device draws the page anew under the player's fingers */
                put(words(beside));
                buttons();
                if (typed instanceof EditText && typed.isAttachedToWindow()) type((EditText) typed);
                return;
            }
            /* The title, the buttons and the margins take about 190 dp of a low screen. */
            int size = ui.dp(Math.max(150, Math.min(232, beside ? screen.screenHeightDp - 190 : screen.screenHeightDp - 380)));
            LinearLayout box = new LinearLayout(activity);
            box.setPadding(ui.dp(24), ui.dp(12), ui.dp(24), 0);
            box.setOrientation(beside && link != null ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
            if (link == null) {
                TextView text = label(t(words), 14);
                text.setGravity(Gravity.CENTER);
                text.setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12));
                text.setBackgroundColor(0x33000000);
                text.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
                box.addView(text, new LinearLayout.LayoutParams(-1, size));
            } else {
                LinearLayout steps = new LinearLayout(activity);
                steps.setOrientation(LinearLayout.VERTICAL);
                steps.addView(label(t(SteamTexts.STEP_OPEN), 15));
                steps.addView(label(t(SteamTexts.STEP_SCAN), 15));
                TextView note = label(t(SteamTexts.CODE_NOTE), 13);
                note.setTextColor(0x99FFFFFF);
                ImageView image = new ImageView(activity);
                image.setImageDrawable(picture(link));
                image.setBackgroundColor(Color.WHITE);
                image.setContentDescription(t(SteamTexts.QR));
                LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(size, size);
                if (beside) {
                    steps.addView(note);
                    place.rightMargin = ui.dp(24);
                    box.addView(image, place);
                    box.addView(steps, new LinearLayout.LayoutParams(0, -2, 1));
                } else {
                    place.gravity = Gravity.CENTER_HORIZONTAL;
                    place.topMargin = place.bottomMargin = ui.dp(8);
                    box.addView(steps);
                    box.addView(image, place);
                    box.addView(note);
                }
            }
            put(box);
            buttons();
        }

        private void put(View box) {
            ScrollView scroll = new ScrollView(activity);
            scroll.setFocusable(false);
            scroll.addView(box);
            content.removeAllViews();
            content.addView(scroll);
        }

        /** Every page but the QR code's. */
        private View words(boolean beside) {
            LinearLayout box = new LinearLayout(activity);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(ui.dp(24), ui.dp(12), ui.dp(24), 0);
            for (EditText field : new EditText[] {name, password, code})
                if (field.getParent() != null) ((ViewGroup) field.getParent()).removeView(field);
            if (page == Page.PASSWORD) {
                LinearLayout fields = new LinearLayout(activity);
                fields.setOrientation(beside ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
                for (EditText field : new EditText[] {name, password}) {
                    LinearLayout one = new LinearLayout(activity);
                    one.setOrientation(LinearLayout.VERTICAL);
                    TextView title = label(t(field == name ? SteamTexts.ACCOUNT_NAME : SteamTexts.PASSWORD), 12);
                    title.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);   /* the field says it */
                    one.addView(title);
                    one.addView(field, new LinearLayout.LayoutParams(-1, -2));
                    LinearLayout.LayoutParams place = beside ? new LinearLayout.LayoutParams(0, -2, 1) : new LinearLayout.LayoutParams(-1, -2);
                    if (beside && field == name) place.rightMargin = ui.dp(20);
                    fields.addView(one, place);
                }
                box.addView(fields);
            } else if (page == Page.CODE) {
                box.addView(label(t(email ? SteamTexts.CODE_EMAIL : SteamTexts.CODE_APP), 15));
                box.addView(code, new LinearLayout.LayoutParams(-1, -2));
            } else {
                if (page == Page.APPROVAL) box.addView(label(t(SteamTexts.APPROVE), 15));
                TextView state = label(t(page == Page.APPROVAL ? SteamTexts.WAITING : SteamTexts.SIGNING_IN), page == Page.APPROVAL ? 13 : 15);
                state.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
                box.addView(state);
            }
            if (fault != null && (page == Page.PASSWORD || page == Page.CODE)) {
                TextView why = ui.label(fault, 14, ui.error);
                why.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
                box.addView(why);
            }
            if (page == Page.PASSWORD) {
                TextView note = label(t(SteamTexts.PASSWORD_NOTE), 13);
                note.setTextColor(0x99FFFFFF);
                box.addView(note);
            }
            return box;
        }

        private void buttons() {
            button(AlertDialog.BUTTON_NEGATIVE, Texts.t(activity, Texts.CANCEL), window::cancel);
            switch (page) {
            case QR:
                button(AlertDialog.BUTTON_NEUTRAL, t(SteamTexts.USE_PASSWORD), () -> askPassword(null));
                button(AlertDialog.BUTTON_POSITIVE, link != null || again == null ? null
                    : words == SteamTexts.NOT_APPROVED ? t(SteamTexts.NEW_CODE) : Texts.t(activity, Texts.TEX_RESCAN), again);
                break;
            case PASSWORD:
                button(AlertDialog.BUTTON_NEUTRAL, t(SteamTexts.QR_CODE), this::begin);
                button(AlertDialog.BUTTON_POSITIVE, t(SteamTexts.SIGN_IN_NOW), this::send);
                break;
            case CODE:
                button(AlertDialog.BUTTON_NEUTRAL, null, null);
                button(AlertDialog.BUTTON_POSITIVE, t(SteamTexts.SIGN_IN_NOW), this::send);
                break;
            case APPROVAL:
                button(AlertDialog.BUTTON_NEUTRAL, codeToo ? t(SteamTexts.ENTER_CODE) : null, () -> askCode(false, false));
                button(AlertDialog.BUTTON_POSITIVE, steam() != null ? t(SteamTexts.OPEN_APP) : null, this::openSteam);
                break;
            default:
                button(AlertDialog.BUTTON_NEUTRAL, null, null);
                button(AlertDialog.BUTTON_POSITIVE, null, null);
            }
            ready();
            if (window.getCurrentFocus() == null) focus(window.getButton(AlertDialog.BUTTON_NEGATIVE));
        }

        /** Its click is set here and not in the dialog's own way, which would close the dialog. */
        private void button(int which, String text, Runnable click) {
            Button button = window.getButton(which);
            button.setVisibility(text == null ? View.GONE : View.VISIBLE);
            button.setText(text);
            button.setOnClickListener(v -> { if (click != null) click.run(); });
        }

        /** Sign in needs something to send. */
        private void ready() {
            Button send = window.getButton(AlertDialog.BUTTON_POSITIVE);
            if (send == null) return;
            Ui.enable(send, page == Page.PASSWORD ? name.getText().toString().trim().length() > 0 && password.length() > 0
                : page != Page.CODE || code.getText().toString().trim().length() > 0);
        }

        private TextView label(String text, float size) { return ui.label(text, size, 0xDDFFFFFF); }

        /** One pixel per module, enlarged without smoothing; the writer adds the white margin a scanner needs. */
        private BitmapDrawable picture(String text) {
            try {
                BitMatrix code = new QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 1, 1);
                int w = code.getWidth(), h = code.getHeight();
                int[] pixels = new int[w * h];
                for (int i = 0; i < pixels.length; ++i) pixels[i] = code.get(i % w, i / w) ? Color.BLACK : Color.WHITE;
                BitmapDrawable picture = new BitmapDrawable(activity.getResources(), Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888));
                picture.setFilterBitmap(false);
                picture.setAntiAlias(false);
                return picture;
            } catch (WriterException e) {
                throw new IllegalStateException(e);   /* a link of some thirty characters always fits */
            }
        }

        private Intent steam() { return activity.getPackageManager().getLaunchIntentForPackage(STEAM_APP); }

        /** Only opens it: Steam shows the waiting sign-in by itself. It takes no sign-in link from another app. */
        private void openSteam() {
            Intent steam = steam();
            try { if (steam != null) activity.startActivity(steam); }
            catch (ActivityNotFoundException | SecurityException e) { Work.warn("steam app: " + e.getClass().getSimpleName(), null); }
        }
    }

    /** What the approval screen and Steam's list of signed-in devices call this launcher. */
    private String device() {
        return activity.getApplicationInfo().loadLabel(activity.getPackageManager()) + " (" + Build.MODEL + ")";
    }
}
