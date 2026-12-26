package port.launcher;

import android.app.Activity;
import android.widget.LinearLayout;
import org.json.JSONObject;

/** A card of an optional feature on the Game page. The feature's sources are only in the APK of a game whose port.json
 *  opts in (tools/launcher.py), so the launcher finds the card by name and knows nothing else about it. */
abstract class ExtraCard {
    /** Draws the card into the place the page has for it. */
    abstract void attach(LinearLayout holder);
    /** The launcher is in front again. */
    void resume() { }
    /** The launcher's window goes away: ends what the card runs. */
    void destroy() { }

    /** The Steam card of app.steam; null without it. */
    static ExtraCard steam(Activity activity, Ui ui, Spec spec) {
        JSONObject app = spec.json.optJSONObject("app"), steam = app == null ? null : app.optJSONObject("steam");
        if (steam == null) return null;
        try {
            String name = ExtraCard.class.getName().replace("ExtraCard", "SteamCard");
            return (ExtraCard) Class.forName(name).getDeclaredConstructor(Activity.class, Ui.class, int.class)
                .newInstance(activity, ui, steam.optInt("appId"));
        } catch (ReflectiveOperationException | LinkageError missing) {
            Work.warn("app.steam without its sources: " + missing, missing);
            return null;
        }
    }
}
