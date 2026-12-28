package port.launcher;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.view.View;
import android.widget.LinearLayout;
import java.io.File;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.json.JSONObject;

/** A card of an optional feature on the Game page. The feature's sources are only in the APK of a game whose port.json
 *  opts in (tools/launcher.py), so the launcher finds the card by name and knows nothing else about it. */
abstract class ExtraCard {
    /** Draws the card into the place the page has for it. */
    abstract void attach(LinearLayout holder);
    /** The launcher is in front again. */
    void resume() { }
    /** The launcher, still open, was opened once more. */
    void newIntent(Intent intent) { }
    /** The launcher's window goes away: ends what the card runs. */
    void destroy() { }

    /** Play was pressed, or the game asked for its start: true when the card takes over and runs go itself, once and only
     *  while the launcher is in front, or not at all when the player goes back. */
    boolean beforePlay(Runnable go) { return false; }

    /* A feature may also bring the game's files (Work.Job.ownCard): then it has a say in the Game files card. */

    /** Fills the Game files card of this distribution instead of the launcher while files are on their way. */
    boolean filesInstead(LinearLayout card, Spec.Distribution d) { return false; }
    /** A way to get the parts that are missing: a row of its own above the launcher's buttons and a line below them, or null. */
    View[] filesOffer(Spec.Distribution d, List<Spec.Part> missing, boolean idle) { return null; }
    /** What else can be done with the files of a game that is there: a row below the launcher's buttons, or null. */
    View filesMore(Spec.Distribution d, boolean idle) { return null; }
    /** Why a value of a choice option cannot be chosen, in a word or two, such as a language that is not on the device; null: it can. */
    String missing(Spec.Distribution d, Spec.Option o, String value) { return null; }
    /** The value that counts when the one chosen is missing: the option's default, or another. */
    String instead(Spec.Distribution d, Spec.Option o) { return o.value; }
    /** A small file of the part that the card reads; one in a ZIP that stays packed is laid out for it. null: none. */
    String reads(Spec.Distribution d, Spec.Part p) { return null; }
    /** Several times a second while a job with a card of its own runs. */
    void tick() { }
    /** The launcher is in front, has looked at the files and does nothing else. */
    void ready() { }
    /** The folder the player picked after LauncherActivity.pickTarget; null when they went back. */
    void picked(File folder) { }

    /** What a card tells the game: PORT_* variables, none without app.steam. */
    @SuppressWarnings("unchecked")
    static Map<String, String> environment(Context context, Spec spec) {
        JSONObject app = spec.json.optJSONObject("app");
        if (app == null || !app.has("steam")) return Collections.emptyMap();
        try {
            return (Map<String, String>) Class.forName(ExtraCard.class.getName().replace("ExtraCard", "SteamAccount"))
                .getDeclaredMethod("environment", Context.class).invoke(null, context.getApplicationContext());
        } catch (ReflectiveOperationException | LinkageError | RuntimeException failed) {
            Work.warn("app.steam: " + failed, failed);
            return Collections.emptyMap();
        }
    }

    /** In the game's process, when it starts: what a card has to do after the game. Never stands in the game's way. */
    static void gameStarted(Context context, Spec spec) {
        JSONObject app = spec.json.optJSONObject("app");
        if (app == null || !app.has("steam")) return;
        try {
            Class.forName(ExtraCard.class.getName().replace("ExtraCard", "SteamAfterPlay")).getDeclaredMethod("watch", Context.class)
                .invoke(null, context.getApplicationContext());
        } catch (ReflectiveOperationException | LinkageError | RuntimeException failed) {
            Work.warn("app.steam: " + failed, failed);
        }
    }

    /** The Steam card of app.steam; null without it. */
    static ExtraCard steam(Activity activity, Ui ui, Spec spec) {
        JSONObject app = spec.json.optJSONObject("app"), steam = app == null ? null : app.optJSONObject("steam");
        if (steam == null) return null;
        try {
            String name = ExtraCard.class.getName().replace("ExtraCard", "SteamCard");
            return (ExtraCard) Class.forName(name).getDeclaredConstructor(Activity.class, Ui.class, JSONObject.class)
                .newInstance(activity, ui, steam);
        } catch (ReflectiveOperationException | LinkageError missing) {
            Work.warn("app.steam without its sources: " + missing, missing);
            return null;
        }
    }
}
