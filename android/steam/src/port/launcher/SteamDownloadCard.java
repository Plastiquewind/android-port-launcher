package port.launcher;

import android.app.AlertDialog;
import android.content.res.ColorStateList;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
    private SteamDownload.Question library;   /* what the account has, being asked */

    SteamDownloadCard(LauncherActivity launcher, Ui ui, int app, JSONObject steam, SteamCard card) {
        this.launcher = launcher;
        this.ui = ui;
        this.app = app;
        this.steam = steam;
        this.card = card;
    }

    /** From the button to the start: Steam's answer and the folder. */
    private final class Asked {
        final SteamDownload.Goal goal;
        final SteamDownload.Question question;
        SteamDepot.Plan plan;
        File target, givenUp;
        String version = "";   /* the untested one that the player wants all the same */

        Asked(SteamDownload.Goal goal) {
            this.goal = goal;
            question = new SteamDownload.Question(launcher, app, steam, goal);
        }
        Asked again() { return new Asked(goal); }
        File game() { return goal.adding ? SteamVoices.game(target) : target; }

        /** Bytes of an earlier download in this folder: as noted, or what its files take when nothing is known of them. */
        long there() {
            if (!Download.begun(target)) return 0;
            SteamDownload.Record before = record();
            return Math.min(goal.same(before, target) && before.done > 0 ? before.done : here(), plan.size);
        }
        /** What the files that are of use now take there. */
        long here() { return Download.occupied(target, plan.items); }
        long toFetch() { return SteamDownload.toFetch(plan, there()); }
    }

    private String t(int id) { return SteamTexts.t(launcher, id); }
    private String fmt(int id, Object... args) { return SteamTexts.fmt(launcher, id, args); }
    private String size(long bytes) { return Texts.size(launcher, bytes); }
    private SteamDownload.Record record() { return SteamDownload.Record.read(State.folder(launcher)); }
    private List<Integer> depots(Spec.Distribution d, Spec.Part p) { return SteamDepot.depots(steam, d.id, p.id); }
    private SteamVoices voices(Spec.Distribution d, Spec.Part p) { return SteamVoices.of(steam, d.id, p.id); }
    private File game(Spec.Distribution d, Spec.Part p) { return Install.folder(launcher, Spec.get(launcher), d, p); }

    void close() {
        drop();
        handler.removeCallbacksAndMessages(null);
    }

    private void drop() {
        Asked before = asked;
        SteamDownload.Question open = library;
        asked = null;
        library = null;
        if (open != null) open.stop();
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

    /** After a sign-in that nothing else follows: which of it the account has. */
    void library() { library(() -> { }); }

    private void library(Runnable next) {
        if (voices() == null) { next.run(); return; }
        drop();
        SteamDownload.Question about = new SteamDownload.Question(launcher, app, steam, null);
        library = about;
        waiting(SteamTexts.ASKING_LIBRARY);
        new Thread(() -> {
            try { about.ask(); }
            catch (Throwable e) { Work.warn("steam library: " + e.getClass().getSimpleName(), null); }   /* what was known before still counts */
            handler.post(() -> {
                if (library != about) return;
                library = null;
                dismiss();
                card.show();
                next.run();
            });
        }, "steam-ask").start();
    }

    private SteamVoices voices() {
        for (Spec.Distribution d : Spec.get(launcher).distributions) for (Spec.Part p : d.parts) if (voices(d, p) != null) return voices(d, p);
        return null;
    }

    /** ExtraCard.instead: the language of the game's own files. */
    String instead(Spec.Distribution d, Spec.Option o) {
        for (Spec.Part p : d.parts) {
            SteamVoices voices = voices(d, p);
            String own = voices == null || !voices.extras || !o.key.equals(voices.option) ? null : voices.own(game(d, p));
            if (own != null && o.choices.contains(own)) return own;
        }
        return o.value;
    }

    String reads(Spec.Distribution d, Spec.Part p) {
        SteamVoices voices = voices(d, p);
        return voices == null ? null : voices.ownFile;
    }

    /** ExtraCard.missing: a language that is not in the game's folder, or cannot be laid over the one the game itself has. */
    String missing(Spec.Distribution d, Spec.Option o, String value) {
        for (Spec.Part p : d.parts) {
            SteamVoices voices = voices(d, p);
            if (voices == null || !voices.extras || !o.key.equals(voices.option)) continue;
            String own = voices.own(game(d, p));
            if (own != null) return value.equals(own) ? null : value.equals(o.value) ? t(SteamTexts.NOT_HERE) : onlyBase(voices);
            if (value.equals(o.value)) return null;
            for (SteamVoices.Pack pack : voices.packs) if (pack.id.equals(value) && !SteamVoices.there(game(d, p), pack)) return t(SteamTexts.NOT_HERE);
        }
        return null;
    }

    private String onlyBase(SteamVoices voices) { return fmt(SteamTexts.ONLY_BASE, Texts.of(launcher, voices.base)); }

    private void begin(Spec.Distribution d, Spec.Part p) {
        if (!launcher.idle() || !launcher.filesAllowed()) return;
        signedIn(() -> {
            if (voices(d, p) != null) list(d, p, null);
            else ask(new Asked(new SteamDownload.Goal(d, p, Collections.emptyList(), false, Collections.emptyList())));
        });
    }

    private void signedIn(Runnable next) {
        if (card.status().signedIn) next.run();
        else card.signIn(next);
    }

    /* ----------------------------------------------------------- the voices */

    /** The button for a game that is there: its voices come and go. */
    View more(Spec.Distribution d, boolean idle) {
        if (record().open()) return null;
        for (Spec.Part p : d.parts) {
            if (voices(d, p) == null || !Install.mount(launcher, d, p).isEmpty()) continue;
            File game = game(d, p), beside = game.getParentFile();
            if (!game.canWrite() || beside == null || !beside.canWrite()) continue;   /* packs wait beside it */
            SteamVoices voices = voices(d, p);
            TextView button = ui.button(voices.extras ? Texts.of(launcher, voices.button) : t(SteamTexts.VOICES), Ui.SECONDARY, () -> {
                if (launcher.idle() && launcher.filesAllowed()) list(d, p, game);
            });
            Ui.enable(button, idle);
            return ui.buttons(button);
        }
        return null;
    }

    /** What the account may not have is asked for first: it may have been bought since. */
    private void list(Spec.Distribution d, Spec.Part p, File game) {
        SteamVoices voices = voices(d, p);
        Map<Integer, Boolean> has = card.licences();
        boolean ask = false;
        for (SteamVoices.Pack pack : voices.packs)
            ask |= voices.extras && (game == null || !SteamVoices.there(game, pack)) && !Boolean.TRUE.equals(SteamVoices.licensed(steam, pack, has));
        if (ask && card.status().signedIn) library(() -> choose(d, p, game));
        else choose(d, p, game);
    }

    /** The list of voices, or of add-ons and languages, for a game that is to come (null) or one that is there. */
    private void choose(Spec.Distribution d, Spec.Part p, File game) {
        drop();
        SteamVoices voices = voices(d, p);
        Set<String> there = game == null ? Collections.emptySet() : SteamVoices.ids(voices.there(game));
        Set<String> chosen = new LinkedHashSet<>(there);
        SteamDownload.Record before = record();
        /* An earlier download that was given up knows the choice; else the game's language counts, before its first download. */
        boolean kept = before.mode == SteamDownload.Record.Mode.KEPT && before.part.equals(SteamDownload.name(d, p, game != null))
            && (game == null || before.game().equals(game)) && Download.begun(before.target);
        if (kept) chosen.addAll(before.voices);
        else if (game == null) for (Spec.Option o : Spec.get(launcher).options)
            if (o.key.equals(voices.option)) chosen.add(Launch.option(launcher, o));
        Map<Integer, Boolean> has = card.licences();
        /* The whole of what the player owns, except the languages. */
        if (!kept && game == null && voices.extras) for (SteamVoices.Pack pack : voices.packs)
            if (pack.addon && Boolean.TRUE.equals(SteamVoices.licensed(steam, pack, has))) chosen.add(pack.id);
        String own = voices.own(game);
        SteamVoices.Pack self = null;
        for (SteamVoices.Pack pack : voices.packs) if (pack.id.equals(own)) self = pack;
        LinearLayout box = column();
        String note = game == null ? Texts.of(launcher, voices.note) : "";
        if (!note.isEmpty()) box.addView(ui.label(note, 15, 0xDDFFFFFF));
        View[] first = new View[1];
        boolean languages = !voices.extras;
        if (languages) voice(box, Texts.of(launcher, voices.base), t(game == null ? SteamTexts.ALWAYS : SteamTexts.HERE), true, null);
        else voice(box, Texts.of(launcher, d.title), game == null ? size(voices.size) : t(SteamTexts.HERE), true, null);
        for (SteamVoices.Pack pack : voices.packs) {
            boolean here = there.contains(pack.id);
            if (!languages && !pack.addon) {   /* the languages come after the add-ons */
                languages = true;
                box.addView(ui.heading(t(SteamTexts.EXTRAS_LANGUAGES)));
                if (self == null) voice(box, Texts.of(launcher, voices.base), t(SteamTexts.ALWAYS), true, null);
                else voice(box, Texts.of(launcher, self.title), t(SteamTexts.HERE), true, null);
            }
            if (self != null && !pack.addon && !here) {   /* what is there can still be deleted */
                chosen.remove(pack.id);
                if (pack != self) voice(box, Texts.of(launcher, pack.title), onlyBase(voices), false, null);
                continue;
            }
            if (!here && Boolean.FALSE.equals(SteamVoices.licensed(steam, pack, has))) {
                chosen.remove(pack.id);
                voice(box, Texts.of(launcher, pack.title), t(SteamTexts.EXTRAS_NOT_OWNED), false, null);
                continue;
            }
            String size = size(here ? SteamVoices.size(game, Collections.singletonList(pack)) : pack.size);
            TextView[] state = new TextView[1];
            state[0] = voice(box, Texts.of(launcher, pack.title), here && chosen.contains(pack.id) ? fmt(SteamTexts.HERE_SIZE, size) : size,
                chosen.contains(pack.id), on -> {
                    if (on) chosen.add(pack.id);
                    else chosen.remove(pack.id);
                    if (here) state[0].setText(on ? fmt(SteamTexts.HERE_SIZE, size) : t(SteamTexts.GOES));
                    ((LinearLayout) state[0].getParent()).getChildAt(0).setContentDescription(Texts.of(launcher, pack.title) + ", " + state[0].getText());
                });
            if (first[0] == null) first[0] = (View) state[0].getParent();
        }
        ScrollView scroll = new ScrollView(launcher);
        scroll.setFocusable(false);
        scroll.addView(box);
        show(ui.dialog().setTitle(t(voices.extras ? SteamTexts.EXTRAS_WHICH : SteamTexts.WHICH_VOICES)).setView(scroll).setNegativeButton(Texts.t(launcher, Texts.CANCEL), null)
            .setPositiveButton(t(SteamTexts.NEXT), (w, b) -> {
                List<SteamVoices.Pack> wanted = voices.pick(chosen), unwanted = new ArrayList<>();
                if (game != null) for (SteamVoices.Pack pack : voices.packs) {
                    if (!there.contains(pack.id)) continue;
                    if (!wanted.remove(pack)) unwanted.add(pack);
                }
                if (game != null && wanted.isEmpty()) {
                    /* What was kept of an earlier download is not wanted any more either. */
                    if (kept || !unwanted.isEmpty()) remove(voices, game, unwanted, kept ? before : null);
                    return;
                }
                if (!unwanted.isEmpty() && gameRuns()) return;
                signedIn(() -> ask(new Asked(new SteamDownload.Goal(d, p, wanted, game != null, unwanted))));
            }), AlertDialog.BUTTON_POSITIVE);
        /* A gamepad starts in the list of a game that is there, where something is to be changed. */
        if (game != null && first[0] != null) card.focus(((LinearLayout) first[0]).getChildAt(0));
    }

    /** One line of the list; returns the text at its end. Without a sink it cannot be changed. */
    private TextView voice(LinearLayout box, String title, String state, boolean on, Ui.BoolSink sink) {
        LinearLayout row = new LinearLayout(launcher);
        row.setGravity(Gravity.CENTER_VERTICAL);
        CheckBox check = new CheckBox(ui.dialog().getContext());
        check.setText(title);
        check.setTextSize(15);
        check.setTextColor(0xDDFFFFFF);
        check.setButtonTintList(new ColorStateList(new int[][] {{android.R.attr.state_checked}, {}}, new int[] {ui.accent, 0xB0FFFFFF}));
        check.setChecked(on);
        check.setContentDescription(title + ", " + state);   /* read out with it */
        check.setMinHeight(ui.dp(44));
        check.setPadding(ui.dp(8), 0, ui.dp(8), 0);
        TextView end = ui.label(state, 14, 0x99FFFFFF);
        end.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.addView(check, new LinearLayout.LayoutParams(0, -2, 1));
        row.addView(end, new LinearLayout.LayoutParams(-2, -2));
        if (sink == null) Ui.enable(row, false);
        if (sink == null) check.setEnabled(false);
        else {
            check.setOnCheckedChangeListener((v, now) -> sink.set(now));
            row.setOnClickListener(v -> check.toggle());
            row.setFocusable(false);
        }
        box.addView(row);
        return end;
    }

    private boolean gameRuns() {
        if (!SteamSync.gameRuns(launcher)) return false;
        Toast.makeText(launcher, t(SteamTexts.GAME_RUNS), Toast.LENGTH_LONG).show();
        return true;
    }

    /** kept: an earlier download whose files go too, or null. */
    private void remove(SteamVoices voices, File game, List<SteamVoices.Pack> packs, SteamDownload.Record kept) {
        if (!packs.isEmpty() && gameRuns()) return;
        boolean saves = false;
        for (SteamVoices.Pack pack : packs) saves |= !pack.keep.isEmpty();
        String why = packs.isEmpty() ? "" : voices.extras ? fmt(SteamTexts.EXTRAS_DELETE_WHY, titles(packs), size(SteamVoices.size(game, packs)))
            + (saves ? " " + t(SteamTexts.EXTRAS_SAVES_STAY) : "") + "\n\n" + t(SteamTexts.EXTRAS_AGAIN) : fmt(SteamTexts.DELETE_VOICES_WHY, titles(packs), size(SteamVoices.size(game, packs)), Texts.of(launcher, voices.base));
        if (kept != null) why += (why.isEmpty() ? "" : "\n\n") + fmt(SteamTexts.GIVES_UP, size(Download.occupied(kept.target)), game.getPath());
        show(ui.dialog().setTitle(t(voices.extras ? SteamTexts.EXTRAS_DELETE : SteamTexts.DELETE_VOICES)).setMessage(why)
            .setNegativeButton(Texts.t(launcher, Texts.CANCEL), null)
            .setPositiveButton(Texts.t(launcher, Texts.DELETE), (d, w) -> {
                if (!launcher.idle() || !packs.isEmpty() && gameRuns()) return;
                if (kept != null) delete(kept);
                if (!packs.isEmpty()) launcher.startJob(new SteamVoices.Removal(Texts.t(launcher, Texts.JOB_CLEAN), game, packs));
            }), AlertDialog.BUTTON_NEGATIVE);
    }

    private String titles(List<SteamVoices.Pack> packs) {
        StringBuilder all = new StringBuilder();
        for (SteamVoices.Pack p : packs) all.append(all.length() == 0 ? "" : ", ").append(Texts.of(launcher, p.title));
        return all.toString();
    }

    /* ------------------------------------------------------------ the question */

    private void ask(Asked about) {
        drop();
        asked = about;
        waiting(SteamTexts.ASKING_GAME);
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

    private void waiting(int text) {
        ProgressBar moving = ui.progress();
        moving.setIndeterminate(true);
        LinearLayout box = column();
        box.addView(ui.label(t(text), 15, 0xDDFFFFFF));
        box.addView(moving, new LinearLayout.LayoutParams(-1, ui.dp(12)));
        show(ui.dialog().setView(box).setNegativeButton(Texts.t(launcher, Texts.CANCEL), (d, w) -> drop())
            .setOnCancelListener(d -> drop()), AlertDialog.BUTTON_NEGATIVE);
    }

    private void refused(Asked about, Throwable why) {
        if (why instanceof SteamDownload.NoAccess) {
            asked = null;
            Runnable again = () -> card.signIn(() -> ask(about.again()));
            if (((SteamDownload.NoAccess) why).code == SteamDownload.Record.SIGNED_OUT) { again.run(); return; }
            show(ui.dialog().setTitle(t(SteamTexts.NOT_OWNER)).setMessage(notOwner(about.goal.distribution, about.goal.adding, ((SteamDownload.NoAccess) why).detail))
                .setNeutralButton(t(SteamTexts.OTHER_ACCOUNT), (d, w) -> again.run())
                .setPositiveButton(Texts.t(launcher, Texts.OK), null), AlertDialog.BUTTON_POSITIVE);
            return;
        }
        AlertDialog.Builder told = ui.dialog().setNegativeButton(Texts.t(launcher, Texts.CANCEL), (d, w) -> drop()).setOnCancelListener(d -> drop());
        if (why instanceof Failure) told.setMessage(failure((Failure) why, about.goal.adding));
        else told.setTitle(t(SteamTexts.UNANSWERED)).setMessage(t(SteamTexts.NO_CONNECTION))
            .setPositiveButton(t(SteamTexts.TRY_NOW), (d, w) -> ask(about.again()));
        show(told, why instanceof Failure ? AlertDialog.BUTTON_NEGATIVE : AlertDialog.BUTTON_POSITIVE);
    }

    /** The launcher's own words for these are about an archive. */
    private String failure(Failure f, boolean adding) {
        switch (f.code) {
        case Failure.METHOD: case Failure.CORRUPT: case Failure.UNSAFE: case Failure.NOT_FOUND:
            return fmt(adding && extras() ? SteamTexts.EXTRAS_UNUSABLE : adding ? SteamTexts.VOICES_UNUSABLE : SteamTexts.UNUSABLE, f.detail == null || f.detail.isEmpty() ? "–" : f.detail);
        default: return Texts.failure(launcher, f);
        }
    }

    private boolean extras() { return steam.has("extras"); }

    /** detail: the id of the pack that it is about, or null for the game itself. */
    private String notOwner(Spec.Distribution d, boolean adding, String detail) {
        Object title = d.title;
        SteamVoices voices = voices();
        if (detail != null && voices != null) for (SteamVoices.Pack pack : voices.pick(Collections.singletonList(detail))) title = pack.title;
        String name = card.status().name;
        String why = fmt(SteamTexts.NOT_OWNER_WHY, name.isEmpty() ? t(SteamTexts.THIS_ACCOUNT) : name, Texts.of(launcher, title));
        return adding || title != d.title ? why.split("\n")[0] : why;   /* a folder or an archive is no other way to voices */
    }

    /* ------------------------------------------------------------ the folder */

    /** Where an earlier download got to, else where the launcher looks for the game. A folder with other things in it is left
     *  alone: the game gets one beside it. */
    private File first(Asked about) {
        SteamDownload.Goal goal = about.goal;
        if (goal.adding) return SteamVoices.target(game(goal.distribution, goal.part));
        SteamDownload.Record before = record();
        if (before.mode == SteamDownload.Record.Mode.KEPT && before.part.equals(goal.name())
            && Download.begun(before.target)) return before.target;
        File folder = game(goal.distribution, goal.part);
        String[] inside = folder.list();
        if (goal.part.fixed || !folder.exists() || inside != null && inside.length == 0) return folder;
        return Install.target(folder.getParentFile(), folder.getName());
    }

    private void otherFolder() { launcher.pickTarget(); }

    void picked(File chosen) {
        Asked about = asked;
        if (about == null || about.plan == null) return;
        if (chosen != null) {
            Spec spec = Spec.get(launcher);
            String name = spec.storage.isEmpty() ? about.goal.part.id : spec.storage;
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
        SteamDownload.Goal goal = about.goal;
        long gone = goal.unwanted.isEmpty() ? 0 : SteamVoices.size(about.game(), goal.unwanted);
        long free = Storage.free(about.target) + gone, needed = Math.max(0, about.plan.size - about.here());
        AlertDialog.Builder builder = ui.dialog().setNegativeButton(Texts.t(launcher, Texts.CANCEL), (d, w) -> drop())
            .setOnCancelListener(d -> drop());
        if (!goal.part.fixed && !goal.adding) builder.setNeutralButton(t(SteamTexts.OTHER_FOLDER), (d, w) -> otherFolder());
        if (free < needed + SPARE) {
            show(builder.setTitle(t(SteamTexts.NO_SPACE)).setMessage(fmt(SteamTexts.SPACE_WHY, size(needed + SPARE), size(free))),
                AlertDialog.BUTTON_NEGATIVE);
            return;
        }
        LinearLayout box = column();
        String title = Texts.of(launcher, goal.distribution.title), name = card.status().name;
        box.addView(ui.label(name.isEmpty() ? title : fmt(SteamTexts.OWNED_BY, title, name), 15, 0xDDFFFFFF));
        LinearLayout rows = new LinearLayout(launcher);
        rows.setOrientation(LinearLayout.VERTICAL);
        rows.setPadding(0, ui.dp(8), 0, ui.dp(8));
        SteamVoices voices = voices(goal.distribution, goal.part);
        if (voices != null && voices.extras) {
            List<SteamVoices.Pack> addons = new ArrayList<>(), languages = new ArrayList<>();
            for (SteamVoices.Pack pack : goal.voices) (pack.addon ? addons : languages).add(pack);
            if (!addons.isEmpty()) row(rows, SteamTexts.EXTRAS_ADDON, titles(addons));
            String names = titles(languages);
            if (!goal.adding) names = Texts.of(launcher, voices.base) + (names.isEmpty() ? "" : ", " + names);
            if (!names.isEmpty()) row(rows, SteamTexts.EXTRAS_LANGUAGES, names);
        } else if (goal.adding) row(rows, SteamTexts.ROW_VOICES, titles(goal.voices));
        else if (voices != null) row(rows, SteamTexts.ROW_VOICES, Texts.of(launcher, voices.base) + (goal.voices.isEmpty() ? "" : ", " + titles(goal.voices)));
        row(rows, SteamTexts.ROW_DOWNLOAD, size(about.toFetch()));
        row(rows, SteamTexts.ROW_DEVICE, fmt(SteamTexts.ROW_SPACE, size(about.plan.size), size(free)));
        if (gone > 0) row(rows, SteamTexts.ROW_GOES, titles(goal.unwanted) + ", " + size(gone));
        row(rows, SteamTexts.ROW_FOLDER, about.game().getPath());
        box.addView(rows);
        String replace = goal.adding ? "" : SteamDownload.content(about.target);
        SteamDownload.Record before = record();
        boolean givesUp = before.mode == SteamDownload.Record.Mode.KEPT && !before.target.equals(about.target) && Download.begun(before.target);
        about.givenUp = givesUp ? before.target : null;
        long lost = givesUp ? Download.occupied(before.target)   /* or voices that were on their way and are not chosen any more */
            : goal.adding && !goal.voices.containsAll(voices.pick(before.voices)) && Download.begun(about.target) ? Download.occupied(about.target) - about.here() : 0;
        String why = t(goal.adding && extras() ? SteamTexts.EXTRAS_WHY : goal.adding ? SteamTexts.VOICES_WHY : SteamTexts.GET_WHY) + (!replace.isEmpty() ? "\n\n" + Texts.t(launcher, Texts.REPLACE) : "")
            + (givesUp || lost > 0 ? "\n\n" + fmt(SteamTexts.GIVES_UP, size(lost), before.game().getPath()) : "");
        box.addView(ui.label(launcher.withNotificationNote(why), 15, 0xDDFFFFFF));
        ScrollView scroll = new ScrollView(launcher);
        scroll.setFocusable(false);
        scroll.addView(box);
        show(builder.setTitle(t(goal.adding && extras() ? SteamTexts.EXTRAS_ASK : goal.adding ? SteamTexts.VOICES_ASK : SteamTexts.GET_ASK)).setView(scroll).setPositiveButton(Texts.t(launcher, Texts.DOWNLOAD), (d, w) -> {
            if (!goal.unwanted.isEmpty() && gameRuns()) { drop(); return; }
            if (SteamDownload.wifi(launcher)) start(about, false, replace);
            else mobile(about.toFetch(), mobile -> start(about, mobile, replace), this::drop);
        }), AlertDialog.BUTTON_POSITIVE);
    }

    private void version(Asked about, String untested) {
        show(ui.dialog().setTitle(t(SteamTexts.OTHER_VERSION)).setMessage(t(about.goal.adding && extras() ? SteamTexts.EXTRAS_VERSION : about.goal.adding ? SteamTexts.VOICES_VERSION : SteamTexts.OTHER_VERSION_WHY))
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
        start(about.goal, about.target, about.plan, mobile, replace, about.version, about.givenUp);
    }

    private void start(SteamDownload.Goal goal, File target, SteamDepot.Plan plan, boolean mobile, String replace, String version, File givenUp) {
        if (!launcher.idle() || !goal.unwanted.isEmpty() && gameRuns()) return;   /* it begins with deleting them */
        launcher.startJob(new SteamDownload(launcher, app, steam, goal, target, plan, mobile, replace, version, givenUp));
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
        box.addView(ui.label(record.game().getPath(), 12, ui.muted));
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
            else if (record.code == SteamDownload.Record.NOT_OWNED) why = notOwner(d, record.adding(), record.detail.isEmpty() ? null : record.detail);
            else if (record.code == SteamDownload.Record.REPLACES) why = t(SteamTexts.FOLDER_FILLED);
            else if (version) why = t(record.adding() && extras() ? SteamTexts.EXTRAS_VERSION : record.adding() ? SteamTexts.VOICES_VERSION : SteamTexts.OTHER_VERSION_CARD);   /* folder and ZIP come back with Cancel */
            else why = failure(record.failure(), record.adding());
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
        box.addView(ui.label(job.game().getPath(), 12, ui.muted));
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

    /** What the record is about, when this edition has it; voices that have come already are not asked for again. */
    private SteamDownload.Goal find(SteamDownload.Record record, Spec.Distribution d) {
        for (Spec.Part p : d.parts) {
            SteamVoices voices = voices(d, p);
            boolean adding = record.adding();
            if (!record.part.equals(SteamDownload.name(d, p, adding)) || adding && voices == null) continue;
            List<SteamVoices.Pack> packs = voices == null ? Collections.emptyList() : voices.pick(record.voices);
            List<SteamVoices.Pack> unwanted = Collections.emptyList();
            if (adding) {
                packs.removeAll(voices.there(record.game()));
                unwanted = voices.pick(record.unwanted);
            }
            return new SteamDownload.Goal(d, p, packs, adding, unwanted);
        }
        return null;
    }

    private void goOn(SteamDownload.Record record, Spec.Distribution d) {
        SteamDownload.Goal goal = find(record, d);
        if (!launcher.idle() || goal == null || !launcher.filesAllowed()) return;
        if (inPlace(record, goal)) return;
        /* With the warning on the card, going on is the player's yes. */
        String replace = record.code == SteamDownload.Record.REPLACES ? SteamDownload.content(record.target) : record.replace;
        String version = record.code == SteamDownload.Record.OTHER_VERSION ? record.detail : record.version;
        if (SteamDownload.wifi(launcher) || record.total <= 0) start(goal, record.target, null, false, replace, version, null);
        else mobile(Math.max(record.toFetch, LIST_BYTES), 
            yes -> start(goal, record.target, null, yes, replace, version, null), () -> { });
    }

    /** The app ended when the files were in their place already: only the record is behind. */
    private boolean inPlace(SteamDownload.Record record, SteamDownload.Goal goal) {
        if (goal.adding ? !goal.voices.isEmpty() : Download.begun(record.target) || !Install.present(goal.part, record.target)) return false;
        SteamDownload.place(launcher, goal, record.target);
        Download.discard(record.target);   /* its empty folder */
        launcher.refresh(Texts.PLAY, Texts.GAME_FILES, Texts.OPTIONS, Texts.TEXTURES, Texts.SPACE);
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
        for (Spec.Distribution d : Spec.get(launcher).distributions) for (Spec.Part p : d.parts) {   /* the app ended while voices were deleted */
            File game = voices(d, p) == null ? null : game(d, p);
            if (game != null && SteamVoices.untidy(game)) new Thread(() -> SteamVoices.tidy(game, voices(d, p).packs), "steam-tidy").start();
        }
        if (record.open() && record.adding()) {   /* voices that this version of the port does not know: no card could end it */
            boolean known = false;
            for (Spec.Distribution d : Spec.get(launcher).distributions) known |= find(record, d) != null;
            if (!known) { delete(record); return; }
        }
        boolean running = record.mode == SteamDownload.Record.Mode.RUNNING;
        if (!running && record.mode != SteamDownload.Record.Mode.PAUSED) return;
        for (Spec.Distribution d : Spec.get(launcher).distributions) {
            SteamDownload.Goal goal = find(record, d);
            if (goal == null) continue;
            if (inPlace(record, goal) || !running) return;
            if (goal.depots(steam).isEmpty()) return;
            else if (Storage.own(launcher, record.target) || Storage.allFiles(launcher))
                start(goal, record.target, null, false, record.replace, record.version, null);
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
