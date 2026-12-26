package port.launcher;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.BitmapDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import java.io.IOException;
import java.util.concurrent.TimeoutException;

/** The Steam card on the Game page and its sign-in dialog. Nothing here touches the network until the player asks for
 *  it, and whatever Steam answers, the game can be played. */
final class SteamCard extends ExtraCard {
    private static final long APPROVAL_MS = 5 * 60_000L;
    private static final String STEAM_APP = "com.valvesoftware.android.steam.community";

    private final Activity activity;
    private final Ui ui;
    private final int app;
    private final SteamAccount account;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private LinearLayout holder;
    private Task task;             /* what runs now; the card has one at a time */
    private boolean unreachable;   /* the last question got no answer: not kept, the next one may */
    private SignInDialog dialog;
    private AlertDialog question;

    SteamCard(Activity activity, Ui ui, int app) {
        this.activity = activity;
        this.ui = ui;
        this.app = app;
        account = new SteamAccount(activity);
    }

    @Override void attach(LinearLayout holder) {
        this.holder = holder;
        show();
    }

    @Override void resume() { show(); }

    @Override void destroy() {
        if (dialog != null) dialog.close();
        if (question != null) question.dismiss();
        stop();
        handler.removeCallbacksAndMessages(null);
    }

    /* --------------------------------------------------------------- card */

    private void show() {
        View focused = holder.findFocus();
        Object tag = focused != null ? focused.getTag() : null;
        holder.removeAllViews();
        LinearLayout card = ui.card(holder);
        card.addView(ui.heading(t(SteamTexts.TITLE)));
        SteamAccount.Status status = account.status();
        if (!status.signedIn) {
            card.addView(ui.label(t(status.ended ? SteamTexts.ENDED : SteamTexts.PITCH), 15, ui.text));
            card.addView(ui.label(t(status.ended ? SteamTexts.ENDED_WHY : SteamTexts.WHY), 13, ui.muted));
            card.addView(ui.buttons(ui.button(t(SteamTexts.SIGN_IN), Ui.SECONDARY, this::signIn)));
            card.addView(ui.label(t(SteamTexts.UNOFFICIAL), 12, ui.muted));
        } else {
            card.addView(ui.label(status.name.isEmpty() ? t(SteamTexts.SIGNED_IN_UNNAMED)
                : SteamTexts.fmt(activity, SteamTexts.SIGNED_IN, status.name), 15, ui.text));
            boolean asking = task != null && dialog == null, refused = Boolean.FALSE.equals(status.owns);
            if (asking) card.addView(ui.label(t(SteamTexts.ASKING), 13, ui.muted));
            else if (unreachable || status.owns == null) card.addView(ui.label(t(SteamTexts.UNREACHABLE), 13, Ui.WARNING));
            else card.addView(ui.label(t(refused ? SteamTexts.NOT_OWNED : SteamTexts.OWNED), 13, refused ? ui.error : ui.good));
            if (asking) card.addView(ui.buttons(ui.button(Texts.t(activity, Texts.STOP), Ui.SECONDARY, this::stopAsking)));
            else {
                TextView first = refused && !unreachable ? ui.button(t(SteamTexts.OTHER_ACCOUNT), Ui.SECONDARY, this::signIn)
                    : ui.button(Texts.t(activity, unreachable ? Texts.TEX_RESCAN : Texts.RETRY_CHECK), Ui.SECONDARY, this::ask);
                card.addView(ui.buttons(first, ui.button(t(SteamTexts.SIGN_OUT), Ui.QUIET, this::askSignOut)));
            }
        }
        if (tag == null) return;
        View next = holder.findViewWithTag(tag);
        if (next == null) next = firstButton(holder);
        if (next != null) next.requestFocus();
    }

    /** A gamepad's focus stays on the card when the button it was on is gone. */
    private static View firstButton(ViewGroup group) {
        for (int i = 0; i < group.getChildCount(); ++i) {
            View v = group.getChildAt(i);
            View found = v instanceof ViewGroup ? firstButton((ViewGroup) v) : v.isFocusable() ? v : null;
            if (found != null) return found;
        }
        return null;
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

    private void stopAsking() {
        stop();
        show();
    }

    /** Logs on with the kept sign-in and asks for the name and the licence again. */
    private void ask() {
        if (task != null) return;
        Task mine = task = new Task();
        unreachable = false;
        show();
        mine.start(session -> {
            SteamSession.Login login = account.login();
            if (login != null) {
                try { session.logOn(login); }
                catch (SteamSession.RefusedException refused) {
                    if (!refused.signInAgain()) throw refused;
                    Work.warn("steam: " + refused.getMessage(), null);
                    mine.keep(account::end);
                    mine.post(this::finished);
                    return;
                }
                String name = session.displayName();
                boolean owns = session.owns(app);
                mine.keep(() -> account.answered(name, owns));
            }
            mine.post(this::finished);
        }, error -> {
            unreachable = true;
            finished();
        });
    }

    private void finished() {
        task = null;
        show();
    }

    private void askSignOut() {
        question = ui.show(ui.dialog().setTitle(t(SteamTexts.SIGN_OUT_ASK)).setMessage(t(SteamTexts.SIGN_OUT_WHY))
            .setNegativeButton(Texts.t(activity, Texts.CANCEL), null)
            .setPositiveButton(t(SteamTexts.SIGN_OUT), (d, which) -> {
                stop();
                unreachable = false;
                try { account.signOut(); }
                catch (IOException e) { Work.warn("steam: " + e.getMessage(), null); }
                show();
            }));
    }

    private void signIn() {
        if (task != null || dialog != null) return;
        dialog = new SignInDialog();
        dialog.begin();
    }

    /* ------------------------------------------------------------- dialog */

    private final class SignInDialog {
        private final FrameLayout content = new FrameLayout(activity) {
            @Override protected void onConfigurationChanged(Configuration now) {
                super.onConfigurationChanged(now);
                SignInDialog.this.draw();
            }
        };
        private final AlertDialog window;
        private String link;       /* the code on the screen; null: words in its place */
        private int words = SteamTexts.GETTING_CODE;
        private Runnable again;

        SignInDialog() {
            window = ui.dialog().setTitle(t(SteamTexts.DIALOG)).setView(content)
                .setNegativeButton(Texts.t(activity, Texts.CANCEL), null).setPositiveButton(" ", null).create();
            window.setCanceledOnTouchOutside(false);
            window.setOnDismissListener(d -> {
                if (dialog != this) return;
                dialog = null;
                stop();
                show();
            });
            window.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            window.show();
            Button cancel = window.getButton(AlertDialog.BUTTON_NEGATIVE), action = window.getButton(AlertDialog.BUTTON_POSITIVE);
            cancel.setTextColor(ui.accent);
            action.setTextColor(ui.accent);
            action.setOnClickListener(v -> {   /* set here, not in the builder: the dialog stays open */
                if (link != null) openSteam();
                else if (again != null) again.run();
            });
            /* A new window can start in touch mode although the launcher is steered with a gamepad. */
            if (!holder.isInTouchMode()) cancel.setFocusableInTouchMode(true);
            cancel.post(cancel::requestFocus);
            draw();
        }

        void close() { window.dismiss(); }

        void begin() {
            say(SteamTexts.GETTING_CODE, null);
            Task mine = task = new Task();
            mine.start(session -> {
                SteamSession.Login login = session.signIn(device(), code -> mine.post(() -> code(code)), APPROVAL_MS);
                /* Kept at once: a connection lost after the approval must not cost the player another scan. */
                try { mine.keep(() -> account.save(login, "", null)); }
                catch (IOException e) {
                    Work.warn("steam: " + e.getMessage(), null);
                    mine.post(() -> failed(SteamTexts.NOT_KEPT));
                    return;
                }
                mine.post(this::approved);
            }, error -> failed(error instanceof TimeoutException ? SteamTexts.NOT_APPROVED : SteamTexts.NO_CONNECTION));
        }

        /** The card takes over and asks Steam for the name and the licence. */
        private void approved() {
            dialog = null;   /* before dismissing, whose listener would stop the question */
            task = null;
            window.dismiss();
            ask();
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
            ScrollView scroll = new ScrollView(activity);
            scroll.setFocusable(false);
            scroll.addView(box);
            content.removeAllViews();
            content.addView(scroll);
            Button action = window.getButton(AlertDialog.BUTTON_POSITIVE);
            if (action == null) return;
            boolean open = link != null && steamInstalled();
            action.setVisibility(open || (link == null && again != null) ? View.VISIBLE : View.GONE);
            action.setText(open ? t(SteamTexts.OPEN_APP) : words == SteamTexts.NOT_APPROVED ? t(SteamTexts.NEW_CODE)
                : Texts.t(activity, Texts.TEX_RESCAN));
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

        private boolean steamInstalled() {
            try {
                activity.getPackageManager().getPackageInfo(STEAM_APP, 0);
                return true;
            } catch (PackageManager.NameNotFoundException e) { return false; }
        }

        private void openSteam() {
            try { activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(link)).setPackage(STEAM_APP)); }
            catch (ActivityNotFoundException | SecurityException e) { Work.warn("steam app: " + e.getClass().getSimpleName(), null); }
        }
    }

    /** What the approval screen and Steam's list of signed-in devices call this launcher. */
    private String device() {
        return activity.getApplicationInfo().loadLabel(activity.getPackageManager()) + " (" + Build.MODEL + ")";
    }
}
