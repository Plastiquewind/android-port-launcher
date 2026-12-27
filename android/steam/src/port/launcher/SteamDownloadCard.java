package port.launcher;

import android.app.AlertDialog;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.util.List;
import org.json.JSONObject;

/** The download of the game in the Game files card: the button that offers it, the questions before it, and the card while
 *  files are on their way. */
final class SteamDownloadCard {
    private static final long SPARE = 64L << 20;   /* as Download wants it */
    private static final long LIST_BYTES = 5_000_000L;   /* Steam's list of the files, fetched even when all of them are here */

    private final LauncherActivity launcher;
    private final Ui ui;
    private final int app;
    private final JSONObject steam;
    private final SteamCard card;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private AlertDialog window;    /* the one on the screen */
    private boolean asking;        /* it is about a running download, whose end closes it */
    private Asked asked;           /* what the player is being asked about */
    private boolean deleting, tidying, focused;
    /* The running card; drawn anew only when it changes its kind. */
    private SteamDownload shown;
    private int shownTitle;
    private boolean shownEnding;
    private ProgressBar bar;
    private TextView numbers, times;

    SteamDownloadCard(LauncherActivity launcher, Ui ui, int app, JSONObject steam, SteamCard card) {
        this.launcher = launcher;
        this.ui = ui;
        this.app = app;
        this.steam = steam;
        this.card = card;
    }

    /** From the button to the start: Steam's answer and the folder. */
    private final class Asked {
        final Spec.Distribution distribution;
        final Spec.Part part;
        final SteamDownload.Question question;
        SteamDepot.Plan plan;
        File target, givenUp;
        String version = "";   /* the untested one that the player wants all the same */

        Asked(Spec.Distribution distribution, Spec.Part part) {
            this.distribution = distribution;
            this.part = part;
            question = new SteamDownload.Question(launcher, app, depots(distribution, part), part);
        }

        /** Bytes of an earlier download in this folder: as noted, or what its files take when nothing is known of them. */
        long there() {
            if (!Download.begun(target)) return 0;
            SteamDownload.Record before = record();
            boolean known = before.part.equals(SteamDownload.name(distribution, part)) && before.target.equals(target) && before.done > 0;
            return Math.min(known ? before.done : Download.occupied(target), plan.size);
        }
        long toFetch() { return SteamDownload.toFetch(plan, there()); }
    }

    private String t(int id) { return SteamTexts.t(launcher, id); }
    private String fmt(int id, Object... args) { return SteamTexts.fmt(launcher, id, args); }
    private String size(long bytes) { return Texts.size(launcher, bytes); }
    private SteamDownload.Record record() { return SteamDownload.Record.read(State.folder(launcher)); }
    private List<Integer> depots(Spec.Distribution d, Spec.Part p) { return SteamDepot.depots(steam, d.id, p.id); }

    void close() {
        drop();
        handler.removeCallbacksAndMessages(null);
    }

    private void drop() {
        Asked before = asked;
        asked = null;
        if (before != null) before.question.stop();
        dismiss();
    }

    private void dismiss() {
        AlertDialog open = window;
        window = null;
        asking = false;
        if (open != null) open.dismiss();
    }

    /* ----------------------------------------------------------- the button */

    View[] offer(Spec.Distribution d, List<Spec.Part> missing, boolean idle) {
        if (record().open()) return null;   /* another edition's files are on their way */
        for (Spec.Part p : missing) {
            if (depots(d, p).isEmpty()) continue;
            TextView button = ui.button(t(SteamTexts.GET), Ui.PROMINENT, () -> begin(d, p));
            Ui.enable(button, idle);
            /* The first thing to do for a player with a gamepad, but only once: the focus is theirs afterwards. */
            if (!focused && idle) {
                focused = true;
                button.post(() -> { if (!button.isInTouchMode()) button.requestFocus(); });
            }
            return new View[] {ui.buttons(button), ui.label(t(SteamTexts.GET_NOTE), 12, ui.muted)};
        }
        return null;
    }

    private void begin(Spec.Distribution d, Spec.Part p) {
        if (!launcher.idle() || !launcher.filesAllowed()) return;
        if (card.status().signedIn) ask(new Asked(d, p));
        else card.signIn(() -> ask(new Asked(d, p)));
    }

    private void ask(Asked about) {
        drop();
        asked = about;
        ProgressBar moving = ui.progress();
        moving.setIndeterminate(true);
        LinearLayout box = column();
        box.addView(ui.label(t(SteamTexts.ASKING_GAME), 15, 0xDDFFFFFF));
        box.addView(moving, new LinearLayout.LayoutParams(-1, ui.dp(12)));
        show(ui.dialog().setView(box).setNegativeButton(Texts.t(launcher, Texts.CANCEL), (d, w) -> drop())
            .setOnCancelListener(d -> drop()), AlertDialog.BUTTON_NEGATIVE);
        new Thread(() -> {
            SteamDepot.Plan plan = null;
            Throwable failure = null;
            try { plan = about.question.ask(); }
            catch (Throwable e) {   /* errors of the library too */
                failure = e;
                Work.warn("steam download: " + e.getClass().getSimpleName(), null);
            }
            final SteamDepot.Plan answer = plan;
            final Throwable problem = failure;
            handler.post(() -> {
                if (asked != about) return;
                dismiss();
                card.show();   /* the name and the licence are known now */
                if (problem == null) {
                    about.plan = answer;
                    about.target = first(about);
                    String untested = SteamDepot.untested(SteamDepot.tested(steam), answer);
                    if (untested.isEmpty()) question();
                    else version(about, untested);
                } else refused(about, problem);
            });
        }, "steam-ask").start();
    }

    private void refused(Asked about, Throwable why) {
        if (why instanceof SteamDownload.NoAccess) {
            asked = null;
            Runnable again = () -> card.signIn(() -> ask(new Asked(about.distribution, about.part)));
            if (((SteamDownload.NoAccess) why).code == SteamDownload.Record.SIGNED_OUT) { again.run(); return; }
            show(ui.dialog().setTitle(t(SteamTexts.NOT_OWNER)).setMessage(notOwner(about.distribution))
                .setNeutralButton(t(SteamTexts.OTHER_ACCOUNT), (d, w) -> again.run())
                .setPositiveButton(Texts.t(launcher, Texts.OK), null), AlertDialog.BUTTON_POSITIVE);
            return;
        }
        AlertDialog.Builder told = ui.dialog().setNegativeButton(Texts.t(launcher, Texts.CANCEL), (d, w) -> drop()).setOnCancelListener(d -> drop());
        if (why instanceof Failure) told.setMessage(failure((Failure) why));
        else told.setTitle(t(SteamTexts.UNANSWERED)).setMessage(t(SteamTexts.NO_CONNECTION))
            .setPositiveButton(t(SteamTexts.TRY_NOW), (d, w) -> ask(new Asked(about.distribution, about.part)));
        show(told, why instanceof Failure ? AlertDialog.BUTTON_NEGATIVE : AlertDialog.BUTTON_POSITIVE);
    }

    /** The launcher's own words for these are about an archive. */
    private String failure(Failure f) {
        switch (f.code) {
        case Failure.METHOD: case Failure.CORRUPT: case Failure.UNSAFE: case Failure.NOT_FOUND:
            return fmt(SteamTexts.UNUSABLE, f.detail == null || f.detail.isEmpty() ? "–" : f.detail);
        default: return Texts.failure(launcher, f);
        }
    }

    private String notOwner(Spec.Distribution d) {
        String name = card.status().name;
        return fmt(SteamTexts.NOT_OWNER_WHY, name.isEmpty() ? t(SteamTexts.THIS_ACCOUNT) : name, Texts.of(launcher, d.title));
    }

    /* ------------------------------------------------------------ the folder */

    /** Where an earlier download got to, else where the launcher looks for the game. A folder with other things in it is left
     *  alone: the game gets one beside it. */
    private File first(Asked about) {
        SteamDownload.Record before = record();
        if (before.mode == SteamDownload.Record.Mode.KEPT && before.part.equals(SteamDownload.name(about.distribution, about.part))
            && Download.begun(before.target)) return before.target;
        File folder = Install.folder(launcher, Spec.get(launcher), about.distribution, about.part);
        String[] inside = folder.list();
        if (about.part.fixed || !folder.exists() || inside != null && inside.length == 0) return folder;
        return Install.target(folder.getParentFile(), folder.getName());
    }

    private void otherFolder() { launcher.pickTarget(); }

    void picked(File chosen) {
        Asked about = asked;
        if (about == null || about.plan == null) return;
        if (chosen != null) {
            Spec spec = Spec.get(launcher);
            String name = spec.storage.isEmpty() ? about.part.id : spec.storage;
            File target = Install.target(chosen, name), parent = target.getParentFile();
            /* The files wait beside their folder, which is not possible for a whole card. */
            if (target.equals(chosen) && (parent == null || !parent.canWrite())) target = new File(chosen, name);
            if (chosen.isDirectory() && chosen.canWrite()) about.target = target;
            else Toast.makeText(launcher, chosen.isDirectory() ? Texts.fmt(launcher, Texts.E_READ_ONLY, chosen.getPath())
                : Texts.t(launcher, Texts.E_NO_PATH), Toast.LENGTH_LONG).show();
        }
        question();
    }

    /* --------------------------------------------------------- the questions */

    private void question() {
        Asked about = asked;
        long free = Storage.free(about.target), needed = Math.max(0, about.plan.size - Download.occupied(about.target));
        AlertDialog.Builder builder = ui.dialog().setNegativeButton(Texts.t(launcher, Texts.CANCEL), (d, w) -> drop())
            .setOnCancelListener(d -> drop());
        if (!about.part.fixed) builder.setNeutralButton(t(SteamTexts.OTHER_FOLDER), (d, w) -> otherFolder());
        if (free < needed + SPARE) {
            show(builder.setTitle(t(SteamTexts.NO_SPACE)).setMessage(fmt(SteamTexts.SPACE_WHY, size(needed + SPARE), size(free))),
                AlertDialog.BUTTON_NEGATIVE);
            return;
        }
        LinearLayout box = column();
        String title = Texts.of(launcher, about.distribution.title), name = card.status().name;
        box.addView(ui.label(name.isEmpty() ? title : fmt(SteamTexts.OWNED_BY, title, name), 15, 0xDDFFFFFF));
        LinearLayout rows = new LinearLayout(launcher);
        rows.setOrientation(LinearLayout.VERTICAL);
        rows.setPadding(0, ui.dp(8), 0, ui.dp(8));
        row(rows, SteamTexts.ROW_DOWNLOAD, size(about.toFetch()));
        row(rows, SteamTexts.ROW_DEVICE, fmt(SteamTexts.ROW_SPACE, size(about.plan.size), size(free)));
        row(rows, SteamTexts.ROW_FOLDER, about.target.getPath());
        box.addView(rows);
        String replace = SteamDownload.content(about.target);
        SteamDownload.Record before = record();
        boolean givesUp = before.mode == SteamDownload.Record.Mode.KEPT && !before.target.equals(about.target) && Download.begun(before.target);
        about.givenUp = givesUp ? before.target : null;
        String why = t(SteamTexts.GET_WHY) + (!replace.isEmpty() ? "\n\n" + Texts.t(launcher, Texts.REPLACE) : "")
            + (givesUp ? "\n\n" + fmt(SteamTexts.GIVES_UP, size(Download.occupied(before.target)), before.target.getPath()) : "");
        box.addView(ui.label(launcher.withNotificationNote(why), 15, 0xDDFFFFFF));
        ScrollView scroll = new ScrollView(launcher);
        scroll.setFocusable(false);
        scroll.addView(box);
        show(builder.setTitle(t(SteamTexts.GET_ASK)).setView(scroll).setPositiveButton(Texts.t(launcher, Texts.DOWNLOAD), (d, w) -> {
            if (SteamDownload.wifi(launcher)) start(about, false, replace);
            else mobile(about.toFetch(), mobile -> start(about, mobile, replace), this::drop);
        }), AlertDialog.BUTTON_POSITIVE);
    }

    private void version(Asked about, String untested) {
        show(ui.dialog().setTitle(t(SteamTexts.OTHER_VERSION)).setMessage(t(SteamTexts.OTHER_VERSION_WHY))
            .setNegativeButton(Texts.t(launcher, Texts.CANCEL), (d, w) -> drop())
            .setPositiveButton(t(SteamTexts.GET_ANYWAY), (d, w) -> { about.version = untested; question(); })
            .setOnCancelListener(d -> drop()), AlertDialog.BUTTON_NEGATIVE);
    }

    private void row(LinearLayout rows, int name, String value) {
        LinearLayout row = new LinearLayout(launcher);
        row.addView(ui.label(t(name), 14, 0x99FFFFFF), new LinearLayout.LayoutParams(ui.dp(112), -2));
        row.addView(ui.label(value, 14, 0xCCFFFFFF), new LinearLayout.LayoutParams(0, -2, 1));
        rows.addView(row);
    }

    private interface Answer { void take(boolean mobile); }

    private void mobile(long bytes, Answer answer, Runnable back) {
        show(ui.dialog().setTitle(t(SteamTexts.MOBILE_ASK)).setMessage(fmt(SteamTexts.MOBILE_WHY, size(bytes)))
            .setNegativeButton(t(SteamTexts.WAIT_FOR_WIFI), (d, w) -> answer.take(false))
            .setPositiveButton(t(SteamTexts.USE_MOBILE), (d, w) -> answer.take(true))
            .setOnCancelListener(d -> back.run()), AlertDialog.BUTTON_NEGATIVE);
    }

    private void start(Asked about, boolean mobile, String replace) {
        asked = null;
        start(about.distribution, about.part, about.target, about.plan, mobile, replace, about.version, about.givenUp);
    }

    private void start(Spec.Distribution d, Spec.Part p, File target, SteamDepot.Plan plan, boolean mobile, String replace, String version, File givenUp) {
        if (!launcher.idle()) return;
        launcher.startJob(new SteamDownload(launcher, app, steam, d, p, target, plan, mobile, replace, version, givenUp));
    }

    /* -------------------------------------------------- files on their way */

    boolean instead(LinearLayout box, Spec.Distribution d) {
        SteamDownload job = SteamDownload.current();
        if (shown != null && job == null) handler.post(card::show);   /* Steam may have said something new about the account */
        shown = null;
        SteamDownload.Record record = record();
        if (asking && job == null) dismiss();
        if (job != null ? !job.of(d) : !record.open() || find(record, d) == null) return false;
        if (job != null) { running(box, job); return true; }
        box.addView(ui.label(record.target.getPath(), 12, ui.muted));
        if (record.mode == SteamDownload.Record.Mode.DELETING) {
            delete(record);   /* the word may have come when the download was ending by itself */
            box.addView(ui.label(Texts.t(launcher, Texts.JOB_CLEAN), 15, ui.text));
            return true;
        }
        boolean full = record.code == Failure.FULL && record.required >= 0;
        boolean version = record.code == SteamDownload.Record.OTHER_VERSION;
        box.addView(ui.label(t(full ? SteamTexts.NO_SPACE : version ? SteamTexts.OTHER_VERSION : SteamTexts.PAUSED), 15, ui.text));
        ProgressBar still = ui.progress();
        still.setProgress(record.total > 0 ? (int) Math.min(1000, record.done * 1000 / record.total) : 0);
        box.addView(still, barPlace());
        Runnable on = () -> goOn(record, d);
        int button = SteamTexts.GO_ON;
        if (record.mode != SteamDownload.Record.Mode.FAILED) {
            if (record.total > 0) box.addView(ui.label(there(record.done, record.total), 13, ui.muted));
        } else {
            String why;
            if (full) why = fmt(SteamTexts.NO_SPACE_WHY, size(record.required), size(record.available));
            else if (record.code == SteamDownload.Record.SIGNED_OUT) why = t(SteamTexts.SIGN_IN_TO_GO_ON);
            else if (record.code == SteamDownload.Record.NOT_OWNED) why = notOwner(d);
            else if (record.code == SteamDownload.Record.REPLACES) why = t(SteamTexts.FOLDER_FILLED);
            else if (version) why = t(SteamTexts.OTHER_VERSION_CARD);   /* folder and ZIP come back with Cancel */
            else why = failure(record.failure());
            box.addView(ui.label(why, 13, version || record.code == SteamDownload.Record.REPLACES ? Ui.WARNING : ui.error));
            if (version) button = SteamTexts.GET_ANYWAY;
            if (record.code == SteamDownload.Record.SIGNED_OUT || record.code == SteamDownload.Record.NOT_OWNED) {
                button = record.code == SteamDownload.Record.SIGNED_OUT ? SteamTexts.SIGN_IN : SteamTexts.OTHER_ACCOUNT;
                on = () -> card.signIn(() -> goOn(record, d));
            }
        }
        TextView go = ui.button(t(button), Ui.SECONDARY, on);
        TextView cancel = ui.button(t(SteamTexts.CANCEL_ASK), Ui.QUIET, () -> askStop(record.done, () -> end(record, SteamDownload.Record.Mode.KEPT),
            () -> end(record, SteamDownload.Record.Mode.DELETING)));
        Ui.enable(go, launcher.idle());
        Ui.enable(cancel, launcher.idle());
        box.addView(ui.buttons(go, cancel));
        return true;
    }

    private void running(LinearLayout box, SteamDownload job) {
        shown = job;
        SteamDownload.Stage stage = job.stage();
        shownTitle = SteamDownload.title(stage);
        shownEnding = job.cancelled;
        box.addView(ui.label(job.target.getPath(), 12, ui.muted));
        box.addView(ui.label(job.deleting() ? Texts.t(launcher, Texts.JOB_CLEAN) : t(shownTitle), 15, ui.text));
        bar = ui.progress();
        box.addView(bar, barPlace());
        numbers = ui.label("", 13, job.waiting() ? Ui.WARNING : ui.text);
        times = ui.label("", 13, ui.muted);
        box.addView(numbers);
        box.addView(times);
        /* Without a size there is nothing to ask the player about; Wi-Fi brings it. */
        TextView first = stage == SteamDownload.Stage.NO_WIFI && job.all() > 0
            ? ui.button(t(SteamTexts.USE_MOBILE_ASK), Ui.SECONDARY, () -> {
                mobile(Math.max(job.toFetch(), LIST_BYTES), yes -> { if (yes) job.useMobile(); }, () -> { });
                asking = true;
            })
            : stage == SteamDownload.Stage.NO_ANSWER ? ui.button(t(SteamTexts.TRY_NOW), Ui.SECONDARY, job::tryNow)
            : ui.button(t(SteamTexts.PAUSE), Ui.SECONDARY, () -> { if (!job.cancelled) end(job, SteamDownload.Record.Mode.PAUSED); });
        TextView cancel = ui.button(t(SteamTexts.CANCEL_ASK), Ui.QUIET, () -> {
            if (job.cancelled) return;
            askStop(job.there(), () -> end(job, SteamDownload.Record.Mode.KEPT), () -> end(job, SteamDownload.Record.Mode.DELETING));
            asking = true;
        });
        if (job.cancelled) {   /* ending: they stay focusable, or a gamepad's focus would leave the card */
            first.setAlpha(0.42f);
            cancel.setAlpha(0.42f);
        }
        box.addView(ui.buttons(first, cancel));
        numbers(job);
    }

    private LinearLayout.LayoutParams barPlace() {
        LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(-1, ui.dp(6));
        place.topMargin = ui.dp(8);
        place.bottomMargin = ui.dp(4);
        return place;
    }

    private String there(long done, long total) { return fmt(SteamTexts.THERE, size(done), size(total)); }

    private void numbers(SteamDownload job) {
        String[] lines = job.progressText(launcher).split("\n");
        boolean known = job.total > 0, waiting = job.waiting(), moves = job.stage() == SteamDownload.Stage.FETCHING;
        bar.setIndeterminate(!known && !waiting);
        bar.setProgress(job.permille());
        String line = waiting ? (known ? there(job.done, job.total) + " " : "")
            + t(job.stage() == SteamDownload.Stage.NO_WIFI ? SteamTexts.GOES_ON : SteamTexts.TRIES_AGAIN) : known ? lines[0] : "";
        set(numbers, line);
        set(times, moves && known ? lines[1] : "");
    }

    private static void set(TextView view, String text) {
        if (!text.contentEquals(view.getText())) view.setText(text);
        view.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
    }

    void tick() {
        SteamDownload job = SteamDownload.current();
        if (job == null || job != shown) return;   /* another edition's card is on the screen */
        if (SteamDownload.title(job.stage()) != shownTitle || job.cancelled != shownEnding) launcher.refresh(Texts.GAME_FILES);
        else numbers(job);
    }

    /* ------------------------------------------------------- going on, ending */

    private Spec.Part find(SteamDownload.Record record, Spec.Distribution d) {
        for (Spec.Part p : d.parts) if (record.part.equals(SteamDownload.name(d, p))) return p;
        return null;
    }

    private void goOn(SteamDownload.Record record, Spec.Distribution d) {
        Spec.Part p = find(record, d);
        if (!launcher.idle() || p == null || !launcher.filesAllowed()) return;
        if (inPlace(record, d, p)) return;
        /* With the warning on the card, going on is the player's yes. */
        String replace = record.code == SteamDownload.Record.REPLACES ? SteamDownload.content(record.target) : record.replace;
        String version = record.code == SteamDownload.Record.OTHER_VERSION ? record.detail : record.version;
        if (SteamDownload.wifi(launcher) || record.total <= 0) start(d, p, record.target, null, false, replace, version, null);
        else mobile(Math.max(record.toFetch, LIST_BYTES), yes -> start(d, p, record.target, null, yes, replace, version, null), () -> { });
    }

    /** The app ended when the files were in their place already: only the record is behind. */
    private boolean inPlace(SteamDownload.Record record, Spec.Distribution d, Spec.Part p) {
        if (Download.begun(record.target) || !Install.present(p, record.target)) return false;
        SteamDownload.place(launcher, d, p, record.target);
        Download.discard(record.target);   /* its empty folder */
        launcher.refresh(Texts.PLAY, Texts.GAME_FILES, Texts.TEXTURES, Texts.SPACE);
        return true;
    }

    /** The launcher is open: what only an ended app, a restart or Android's time limit interrupted goes on by itself. */
    void ready() {
        SteamDownload.Record record = record();
        if (record.mode == SteamDownload.Record.Mode.DELETING) { delete(record); return; }
        if (!record.open() && record.leftover != null && !tidying) {   /* a memory card may be back */
            tidying = true;
            File folder = State.folder(launcher);
            new Thread(() -> {
                SteamDownload.tidy(folder, record.leftover);
                handler.post(() -> { tidying = false; launcher.refresh(Texts.SPACE); });
            }, "steam-tidy").start();
        }
        boolean running = record.mode == SteamDownload.Record.Mode.RUNNING;
        if (!running && record.mode != SteamDownload.Record.Mode.PAUSED) return;
        for (Spec.Distribution d : Spec.get(launcher).distributions) {
            Spec.Part p = find(record, d);
            if (p == null) continue;
            if (inPlace(record, d, p) || !running) return;
            if (depots(d, p).isEmpty()) return;
            else if (Storage.own(launcher, record.target) || Storage.allFiles(launcher)) start(d, p, record.target, null, false, record.replace, record.version, null);
            return;
        }
    }

    private void askStop(long there, Runnable keep, Runnable delete) {
        if (there <= 0) { delete.run(); return; }   /* nothing to lose */
        show(ui.dialog().setTitle(t(SteamTexts.STOP_ASK)).setMessage(fmt(SteamTexts.STOP_WHY, size(there)))
            .setNeutralButton(t(SteamTexts.DELETE_THEM), (d, w) -> delete.run())
            .setNegativeButton(t(SteamTexts.STOP_KEEP), (d, w) -> keep.run())
            .setPositiveButton(t(SteamTexts.KEEP_ON), null), AlertDialog.BUTTON_POSITIVE);
    }

    private void end(SteamDownload job, SteamDownload.Record.Mode how) {
        job.end(how);
        launcher.refresh(Texts.GAME_FILES);
    }

    private void end(SteamDownload.Record record, SteamDownload.Record.Mode how) {
        if (!launcher.idle()) return;
        if (how == SteamDownload.Record.Mode.DELETING) delete(record);
        else SteamDownload.Record.set(State.folder(launcher), how);
        launcher.refresh(Texts.GAME_FILES);
    }

    private void delete(SteamDownload.Record record) {
        if (deleting) return;
        deleting = true;
        File folder = State.folder(launcher);
        SteamDownload.Record.set(folder, SteamDownload.Record.Mode.DELETING);
        new Thread(() -> {
            SteamDownload.delete(folder, record.target);
            handler.post(() -> { deleting = false; launcher.refresh(Texts.GAME_FILES, Texts.SPACE); });
        }, "steam-delete").start();
    }

    /* --------------------------------------------------------------- dialogs */

    private LinearLayout column() {
        LinearLayout box = new LinearLayout(launcher);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(ui.dp(24), ui.dp(12), ui.dp(24), 0);
        return box;
    }

    /** One dialog at a time; Back is its Cancel. */
    private void show(AlertDialog.Builder builder, int focus) {
        dismiss();
        AlertDialog now = ui.show(builder);
        window = now;
        now.setCanceledOnTouchOutside(false);
        card.focus(now.getButton(focus));
    }
}
