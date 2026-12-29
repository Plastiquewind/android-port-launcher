# Adding the launcher to a game

The launcher is a template: on every build its Java sources are copied into the game's own package
(`<application id>.launcher`), and everything that differs between games, without logic, is data in the game's
`android/port.json`. Logic the game needs (where it keeps its renderer choice, extra file checks, texture
conversion) goes into two optional interfaces the game implements.

## 1. Add it

```powershell
git submodule add https://github.com/Plastiquewind/android-port-launcher.git ext/android-port-launcher
```

A game's build usually looks for it in this order: a `PORT_LAUNCHER` environment variable, the submodule folder, a
checkout beside the project.

## 2. `android/port.json`

Check it with `python ext/android-port-launcher/tools/launcher.py check --spec android/port.json`. Texts can be
plain strings or `{"en": …, "ru": …, "de": …, "pl": …}`.

| Field | Meaning |
|---|---|
| `schema` | `1` |
| `app.label` | The app's name (notifications, banners) |
| `app.iconLabel` | Optional shorter name under the home-screen icon; the `<application>` label in the manifest stays the name in the system's app list |
| `app.title`, `app.subtitle` | The launcher's header |
| `app.javaPackage` | The launcher's package; default `<manifest package>.launcher` |
| `app.logTag` | The game's logcat tag (for reference) |
| `app.storage` | The port's folder in shared storage: `{storage}` = `/sdcard/<storage>` |
| `app.github` | `owner/repo`; empty: no GitHub link and no update checks |
| `app.updates` | `false`: no update checks even with `github` set |
| `app.languages` | The interface languages offered, a subset of `en`, `ru`, `de`, `pl` |
| `app.hooks` | The game's class implementing `PortHooks` (optional) |
| `app.allFilesAccess` | The game reads files by path outside the app's folders, so the launcher asks for all-files access (default `true`) |
| `app.localNetwork` | A LAN game: asks for `ACCESS_LOCAL_NETWORK` (Android 17) before the first start |
| `app.autoLaunch` | The app icon starts the last game directly when its previous start of this build reached its first frame |
| `app.adrenoOnly` | The port supports only Adreno GPUs (default `false`). On any other GPU the launcher says so once per install, in a dialog before the first start, and the diagnostic report marks the GPU as not supported; the game still starts. A GPU the launcher could not identify gets no warning, nor does a Mali GPU when the distribution has a renderer of kind `panvk`: the report then says the support is experimental |
| `app.overlayMenu` | The port has a settings menu over the running game (default `false`): `true`, or an object with the handle's first place and look, which the player can change in the menu: `handleSide` (`right` or `left`), `handleHeight` (percent from the top in steps of 5, 35) and `handleOpacity` (10 to 100 percent in steps of 5, 55). Its colours are the theme's `card`, `cell`, `accent`, `text` and `muted`; its entries are the `options[]` below. The game's activity adds it, see section 5 |
| `app.steam` | Steam Cloud saves and, with `depots`, a download of the game: `{"appId": N, "saves": "userdata/SteamCloud", "depots": {"game": [N]}}`, the game's Steam app id and the folder of its Steam Remote Storage files, relative to the app's external files folder (the default is where the host keeps them: flat, one file per save). A "Steam Cloud" card on the Game page: the player signs in by QR code, or by password when the Steam app is on the same device (the password goes only to Steam and is not kept), and the card shows the account and whether it owns the game. The sign-in is kept in `files/launcher/steam.properties`, encrypted with a key of the Android Keystore, until the player signs out. Saves sync with Steam Cloud on any network: newer ones are fetched when the player presses Play (for at most 10 seconds, then the game starts without them; with `saves` as an object, a download that has begun is shown with its size and waited for as long as something arrives), and those of the game are sent after it, however it ended, without opening the launcher: a small process `:steam` that lives beside the game notices its end, and a job sends the saves once there is a network. Some devices stop the whole app when it is swiped out of the recent apps, which also cancels its jobs; the saves are then sent when the launcher is opened again. Silent notifications tell that they are sent, not sent yet, or changed on both sides; the launcher asks for that permission once, after the first sync. "Sync now" does both. Saves changed on both sides, or last synced with another account, are asked about, and nothing moves until the player chooses. No save is replaced or deleted without a copy: the folder before a download in `<saves>.backup` (the last three), saves that lost a choice or that the game deleted in `<saves>.conflicts` (all of them). What was last synced is in `files/launcher/steam-sync.properties`. PC folders that Steam syncs by itself (Auto-Cloud) are left alone, unless `saves` is an object that names files in the game's own folder: `"saves": {"part": "game", "prefix": "%GameInstall%", "files": ["Save/*.sav", "System/Slots.ini"]}`. `part` is the part whose folder holds them, `prefix` what Steam calls that folder on Windows, and `files` which of its files are saves, with `*` and `?` only in the file's name. An add-on in a folder of its own is named the same way (`"The Island/Save/*.sav"`), and the launcher then writes "Slot1.sav (The Island)". Name every file that belongs to the saves, such as a list of the slots, and nothing else: settings of the PC do not fit the device. The same names are used on both sides, whatever their case. Files of another system (`%LinuxHome%`) and files that no pattern names are neither fetched nor changed. The copies are in the app's external files folder, in `userdata/SteamCloud.backup` (here only the saves that the download replaced) and `userdata/SteamCloud.conflicts`. Nothing is synced while the game is not there, nor for a game played from a stored ZIP, whose own saves the launcher does not see. The file `SteamCloud.id` marks the game's folder. When the player chooses another folder, or imports or downloads the game anew, the saves there are compared anew: nothing counts as deleted, and what differs is asked about. A save counts as deleted by the game only while its folder still holds another one. The PC's game has to be able to load the port's saves and the other way round; try that before turning it on. Adds the sources of `android/steam` and the Java libraries they need (`android/steam/libraries.json`, about 2 MB in the APK) with their licenses, the `INTERNET` permission, the `ACCESS_NETWORK_STATE` and `RECEIVE_BOOT_COMPLETED` permissions (a job waiting for a network outlives a restart), two services, a job and a query for the Steam app; needs an `android-port-build` with `java_libraries.py`. `depots` is optional: per part (its id, or `distribution/part` when several distributions have that id) the Steam depots its files come from, for a download of the game with the player's own licence. While such a part is missing, the Game files card stands above Steam Cloud and offers "Download from Steam…" beside the folder and the ZIP; the player signs in if needed, sees the size, the free space and the folder, and can choose another one. The download is the launcher's long work with a notification that has a bar and a Pause button. It uses Wi-Fi or a cable, and mobile data only after a question and only for that run. It can be paused, stopped with the files kept, or stopped with them deleted. What only an ended app, a restart or Android's time limit interrupted goes on by itself when the launcher is opened; a pause waits for the player. How it stands is in `files/launcher/steam-download.properties`, and the files wait in `<folder>.download` until all are there. Files that somebody put into the folder meanwhile are replaced only after a question. What is fetched is what the part's `needed` names, so it must be set and leave out the game's Windows programs: the launcher tells the player that they are not downloaded. The files come from the game's public version on Steam. Every depot in `depots` must belong to the base game's licence, not to an add-on or another language (those go into `extras`), and together they must hold all that the part's `required` names, or the download is refused. A part with `fixed` offers no other folder. Depots packed as ZIP, LZMA and Zstandard work, the three that Steam uses. `tested` is optional: the version the port was tested with, as the manifest id of each depot, in quotes (`{"481": "1234567890123456789"}`; Steam's own tools and depot lists show it). When Steam has another version, the launcher says so before the download, and also when a paused download goes on and the version has changed meanwhile; the player can download it anyway. A depot that `tested` does not name is not compared, so name all of them, those of `voices` and `extras` too. Without `tested` there is no such warning. `voices` is optional too: voices in other languages that the player can choose, several at once, before the download, and add to or delete from a game that is there with the button "Voices…" of the Game files card: `{"part": "game", "base": "English", "note": {"en": "Texts come in every language."}, "option": "voice_language", "packs": [{"id": "FR", "title": "Français", "depots": [482], "path": "GameData/Voices/French/", "size": 770000000}]}`. `part` is a key of `depots`, whose own voices are named by `base` and cannot be left out. `option` is optional: the key of a choice option whose value is the `id` of a pack; the language chosen there is ticked beforehand. `path` is the pack's own folder in the game and holds nothing but it: a pack comes and goes as this folder, as a whole. From its `depots`, which are not depots of the part, only this folder is fetched, and the part's `needed` must cover it. `size` is what it takes on the device, shown in the list before Steam is asked. Deleting needs neither a sign-in nor a network. Packs for a game that is there wait in `<folder>.voices.download`. A game played from a stored ZIP, or whose folder or the one above cannot be written to, has no such button. `extras` stands in the place of `voices` for a game with add-ons, or with languages that replace files of the game: `{"part": "game", "base": "English", "button": {"en": "The Island and languages…"}, "size": 5000000000, "option": "game_language", "packs": [{"id": "island", "title": "The Island", "addon": true, "depots": [484], "path": "Island/", "size": 3000000000, "required": ["Island/Maps/"], "keep": ["Island/Saves/"]}, {"id": "de", "title": "Deutsch", "depots": [485], "path": "languages/de/", "moved": true, "size": 600000000}]}`. The player chooses before the download, and later with the button that `button` names, which is there for a game copied from a folder as well. `size` is the game's own, without any pack. A pack with `addon` is something to play and not a language; name those first. Its folder may hold files of the player's: `keep` lists them, they stay when the add-on is deleted and when it comes back, and `required` says what must be there for the add-on to count as present. With `moved` the depots' files are laid below `path` as they are, beside the game's own files, which stay unchanged; the port then reads that folder first (`void_files_set_base_overlay` in the Win32 host). The option's values that have no pack on the device are greyed. `own` is optional: `{"file": "System/Version.ini", "key": "InstalledCountry", "values": {"DE": "de"}}` names a file of the game with a line `key=value` that tells the language of the game's own files, as in a copy of a PC game in German. The launcher then shows that language as the chosen one and greys the others, since a pack would cover only a part of the files; add-ons can still be added. `licences` names the add-ons whose licence covers depots of `extras`: `{"490": [484]}`, app id to depots. An add-on that the account does not own is greyed and named; a language loses only those of its depots that belong to a missing add-on. `"saves": false` leaves Steam Cloud out: the card has only the sign-in, and nothing is synced. Without `depots` there is only no download button; without `app.steam` the APK has none of all this |
| `app.processes.launcher`, `app.processes.probe` | Process names (defaults `:launcher`, `:probe`) |
| `app.licenses` | Asset files and folders (ending in `/`) for the Licenses screen: a path or `{"path": …, "title": …}`; `licenses/` is always added |
| `app.mountSidecarLimitMB` | How many MB of compressed files a stored ZIP may need unpacked beside it to be played in place (256) |
| `theme.*` | `background` (gradient colours), `card`, `cardStroke`, `cell`, `accent`, `accentDark`, `primaryFill`, `playGlow`, `playParticles`, `playEffect`, `text`, `muted`, `error`, `good`, `titleFont` (`sans-serif-medium` by default, the UI's own family; `serif-bold`, …), `backgroundImage` (an app drawable drawn over the gradient, cropped to the window), `backgroundShade` (a colour over that image, default `#99000000`); see [PLAY_BUTTON.md](PLAY_BUTTON.md) |
| `distributions[]` | The game's distributions, below |
| `renderers` | `default`, and `modes[]`: `id`, `kind` (`gles`, `vulkan`, `turnip` or `panvk`), `title`, `description`, `vulkan` (`"1.3"`), `minSdk`, `adreno` (`[600, 799]`), `libraries` (what must be in `nativeLibraryDir`), `driver` (required for `turnip`, optional for `panvk`: the driver library the probe loads through adrenotools), `needsBC` (the game needs BC1–3 textures; default `true`) |
| `options[]` | `key`, `type` (`bool`, `choice`, `range`, `text`), `default`, `title`, `hint`, `page` (`game`, `display`, `controls`, `diagnostics`, `about`; default `game`), `only` (distribution ids), `choices` (`value`, `title`; more than three become a list in a dialog); for `range` also `min`, `max`, `step`, `unit`; `defaultMinRamGiB` (a `bool` defaults to on only with at least this much RAM), `arm64Only`, `minScreenAspect` (shown only on a screen whose long side over short side is at least this, such as `1.8` for screens wider than 16:9; elsewhere the game gets an empty value), `shownWhen` (other `bool` or `choice` options' keys and the value, or list of values, with which this one is shown, such as `{"quality": "custom"}`; a hidden option keeps its value and the game still gets it), `overlay` (`true` or `false`: in the overlay menu or not; by default the Controls page, `fps_limit` and `fps_counter` are in; never a `text` option) |
| `cleanup.categories[]` | `id`, `part`, `title`, `hint`, `globs` (`*`, `?`, `**`; `folder/` for a whole folder; case-insensitive) |
| `textures.backend` | The game's class implementing `TextureBackend` (DXT to ETC2/ASTC) |
| `hints.gameFiles`, `hints.options` | Hints in the Game files card and under the options |

A distribution:

| Field | Meaning |
|---|---|
| `id` | `[a-z0-9_]+` |
| `title`, `version` | For its card |
| `activity` | The full name of the game activity this distribution starts |
| `theme` | Its Play button's colours: `primaryFill`, `accentDark`, `playGlow`, `playParticles` |
| `renderers` | Which of `renderers.modes` it offers |
| `intro` | `{"default": true}` shows a "Skip intro movies" switch |
| `parts[]` | Its files: `id`, `title`, `folder` (a template: `{storage}`, `{files}`, `{private}`), `fixed` (the game reads the part only from that folder, so an import copies, moves or unpacks there), `marker` (the path that identifies the part in a folder or archive), `required` (what must be there; folders end in `/`; case-insensitive), `needed` (what an import takes; default everything), `mount` (allow playing straight from a stored ZIP) |

Parts of several distributions in the same folder of an archive (an expansion installed over the base game) are
unpacked once, with what each needs, into the first one's folder, and all of them use it. A folder chosen with
**Folder…** is likewise assigned to every distribution found in it.

## 3. The manifest

- `targetSdkVersion 37`; on `<application>`, `android:icon` and `android:roundIcon`, and for games
  `android:appCategory="game"` (otherwise Android 16+ ignores the orientation on tablets).
- Two markers, expanded by `tools/launcher.py`:
  - `<!-- launcher:manifest -->` inside `<manifest>`: permissions (all-files access, notifications, the `dataSync`
    foreground service, wake lock, `ACCESS_LOCAL_NETWORK`, `INTERNET` with updates) and `<queries>` (pickers,
    browser, DocumentsUI packages, which targetSdk 30+ cannot see otherwise);
  - `<!-- launcher:application -->` inside `<application>`: `LauncherActivity` (MAIN/LAUNCHER),
    `FileBrowserActivity`, `Work$WorkService`, and with Vulkan modes the probe service (`android:process=":probe"`).
- Remove `MAIN/LAUNCHER` from the game's activity: the launcher is the entry point. `exported="true"` can stay for
  `am start` from tools. Permissions the game already declares are not repeated; the result is checked as XML.
- With `minSdkVersion` below 30 (Android 8–10, no all-files access) the launcher adds `READ/WRITE_EXTERNAL_STORAGE`
  with `android:maxSdkVersion="29"` and, if missing, `android:requestLegacyExternalStorage="true"`.
- No `--` inside XML comments (aapt2 refuses them).

## 4. The build

```python
sys.path.insert(0, str(LAUNCHER / "tools"))
import launcher as port_launcher
prepared = port_launcher.prepare(ROOT / "android/port.json", ROOT / "android/app/AndroidManifest.xml", stage / "launcher")
shutil.copytree(Path(prepared["assets"]) / "launcher", assets / "launcher")          # port.json, build.json
run(aapt2, "compile", "--dir", ROOT / "android/app/res", "-o", stage / "resources.zip")
run(aapt2, "link", "-I", android_jar_37, "--manifest", prepared["manifest"], "-A", assets, stage / "resources.zip", "-o", base_apk)
sources = game_sources + [Path(p) for p in prepared["sources"]]                    # javac --release 8
if prepared["probe"]:                                                                # Vulkan modes present
    probe = port_launcher.build_probe(stage / "probe", prepared["package"])          # into lib/arm64-v8a/
```

`build_probe(folder, package, ndk=None)` compiles `native/vulkan_probe.c` with the NDK's clang (API 30,
`-Wl,-z,max-page-size=16384` for 16 KB pages) and returns the path of `libportprobe.so`; the NDK is found through
`ANDROID_NDK_HOME`, `ANDROID_NDK_ROOT` or the SDK. From a console:
`python tools/launcher.py probe --package <package> --out <folder>`. The library registers its JNI on
`<package>.Probe` and is loaded only in `:probe`.

`build.json` (versionName, versionCode, commit, time) is shown in the header and in About. Check the icons with
`python ext/android-port-launcher/tools/icons.py check android/app/res` ([ICONS.md](ICONS.md)).

## 5. The game's activity

```java
import <package>.launcher.Launch;

launch = Launch.attach(this);              // onCreate, before native code: PORT_* in the process environment
launch.distribution();                      // the distribution's id
launch.renderer();                          // the renderer the launcher chose (also the "renderer" extra)
launch.folder("game");                      // a part's folder
launch.option("key");                       // an option's value
launch.skipIntro();
launch.language();                          // the launcher's interface language (empty: the system's)
launch.starting();                          // the game really starts (clears an earlier refusal)
launch.failed(reason);                      // the game refused to start: the launcher shows reason, auto-launch is off
launch.firstFrame(rootFrameLayout);         // first frame shown: the start counts, an update banner may show
launch.exited(code);                        // the game ended: 0 returns to the launcher (the game process ends)
launch.exiting(0, next);                    // the same when native code calls exit() itself right after a JNI
                                            // callback; next: a distribution to start at once, or null
Launch.openLauncher(this, launch.distribution());   // "Launcher" in the game's menu
Launch.openLauncher(this, "other", true);   // "Switch game": start that distribution like Play, or show what it lacks
Launch.ready(context);                      // ids of the distributions whose files are in place
```

The launcher treats a game as running ("Return to game", auto-launch returns to it) only while its process lives.

- **Back with targetSdk 36+:** Android 16+ calls neither `onBackPressed()` nor sends `KEYCODE_BACK`. Register
  `getOnBackInvokedDispatcher().registerOnBackInvokedCallback(...)` (API 33+) and keep the old path for devices
  with predictive back off.
- **`PortHooks`** (the class in `app.hooks`): `renderer()`/`setRenderer()` when the game keeps the renderer choice
  in its own settings; `prepare()` adds extras to the start intent; `missing()` reports what a part lacks beyond
  `required` (e.g. the files of the language chosen in the game); `migrate()` runs once per process before the
  player's choices are read, so a game that had a launcher of its own can hand its settings over with
  `Launch.adopt(context, map)` (keys `part.<distribution>.<part>`, `option.<key>`, `intro.<distribution>`,
  `renderer.<distribution>`, `last`; only what the player has not chosen here yet is taken).
- **`TextureBackend`** (the class in `textures.backend`): `scan`, `convert`, `undo`, `cancel`, `progress`,
  `message` over the game's own container; the card, the background work and the progress are the launcher's.
  Optionally `removeOriginals()` frees space after a conversion.

### The overlay menu

With `app.overlayMenu`, the player changes settings while the game runs. `Launch.overlayOptions()` describes the
options (without `app.overlayMenu` it is empty) and `Launch.setOption(key, value)` stores a value where the launcher
reads it; the menu itself is `OverlayMenu` in `android-port-app`, and the host's `nativeHold` stops the game behind it.
Turn it on only with a host that has `nativeHold`. Create the menu once the game has started (it answers Android's back
gesture from then on):

```java
static native void nativeHold(boolean hold);

if (launch != null && launch.overlayMenu()) {
    List<MenuOption> entries = new ArrayList<>();
    for (Map<String, Object> option : launch.overlayOptions()) entries.add(MenuOption.of(option));
    entries.add(MenuOption.bool("my_entry", "My entry", true));                // the port's own, not in port.json
    overlay = new OverlayMenu(this, launch.language(), launch.overlayStyle(), entries, new OverlayMenu.Host() {
        public boolean opened(boolean open) {
            input.release();                                                   // the game's gamepad code
            if (open) touchPad.stop(); else touchPad.start();
            nativePause(open);                                                 // sound and input
            nativeHold(open);                                                  // the game itself
            return true;                                                       // the menu says "Game paused"
        }
        public boolean live(String key) { return key.startsWith("touch_"); }   // what apply() handles
        public void apply(String key, String value) { ... touchPad.apply(options); }
        public void save(String key, String value) { launch.setOption(key, value); }   // and the port's own entries
        public boolean preview(String key, boolean on) {                       // the pad behind the faded menu
            if (!key.equals("touch_controls_alpha")) return false;             // only what is set by eye
            touchPad.preview(on);
            return true;
        }
        public void gameKey(KeyEvent event) { gameKeyEvent(event); }           // the game's own key handling
        public boolean free(int left, int top, int right, int bottom) { return touchPad.free(left, top, right, bottom); }
    });
    root.addView(overlay, new FrameLayout.LayoutParams(-1, -1));               // above every other view
}
```

- `dispatchKeyEvent` and `dispatchGenericMotionEvent` ask `overlay.key(event)` and `overlay.motion(event)` first, once
  the game has started, and return `true` when they do.
- It opens with a swipe on its handle at the screen's edge, the gamepad's Select held for half a second, and the Back
  key, which then no longer reaches the game as Escape; the pad's START, or an Escape key, still pauses. A short press
  of Select reaches the game when it lifts, through `gameKey`.
- The player moves the handle (press and hold, or the menu's own entries), since a phone's edge panel may sit on the
  same spot. The menu's "Show handle" switch hides it altogether; Back and Select still open the menu. The menu keeps
  all of this in the app's preferences.
- `port.json` decides what the menu may list, in which order and words, and how it looks. Options stand under the
  title of their launcher page, `fps_limit` and `fps_counter` under "Performance"; the port's own entries take a heading with `MenuOption.in("My section")`. The code answers one question:
  `live`, whether `apply` changes an option in the running game. The menu leaves out the others.
- The frame rate limit: `apply` hands the number to the host's `nativeFpsLimit(int fps)`, which changes the limiter of
  either renderer and the display's rate. A limiter of the game's own must allow the highest rate from the start.
- The FPS counter: `apply` stops and removes the `FpsOverlay` and adds one for the new mode. Stop it while the menu is
  open, or it counts the pause.
- The on-screen pad's layout: with `TouchPad.Options.layouts` set (`new PadLayouts(file)`, a file in a folder the
  player's backups include) and `Host.pad` returning the pad, the menu has an entry that opens an editor, where buttons
  are moved, resized and hidden. Without them there is no entry and the pad is as before.
- `onResume` calls `nativePause(false)` only while the menu is closed (`overlay.isOpen()`), and the activity calls
  `nativeHold(false)` before it ends the game.

## 6. The game's native code

- `native/port_env.h` lists what the game process receives: `PORT_DISTRIBUTION`, `PORT_VERSION_NAME`/`CODE`,
  `PORT_LANGUAGE`, `PORT_RENDERER`, `PORT_SKIP_INTRO`, `PORT_PART_<ID>`, `PORT_OPTION_<KEY>`, `PORT_TURNIP_DRIVER`
  (the player's own Turnip library, a full path; empty for the bundled one), `PORT_UPDATE_VERSION`/`PAGE`, with `app.steam`
  `PORT_STEAM_NAME` and `PORT_STEAM_ID` (the public name and SteamID64 of the last sign-in, for the game's own Steam
  functions; both empty when signed out or not known yet, never the login name or a token), and for
  a part played from a stored ZIP `PORT_MOUNT_<ID>` (the index) and `PORT_MOUNT_FD_<ID>` (an open descriptor).
  Every part folder gets an empty `.nomedia` file (when it is unpacked, and at each start for folders installed
  earlier), so the game's own images do not show up in the device's gallery.
- `native/zipmount.c`/`.h`: a read-only layer over a stored ZIP: `zm_from_env("game")`, `zm_find` (case-insensitive,
  `\` or `/`), `zm_pread`, `zm_map`, `zm_list`, `zm_sidecar_path`. A host's file layer consults it before plain
  paths (in [android-win32-d3d9-host](https://github.com/Plastiquewind/android-win32-d3d9-host): `files.c`).

### The player's own Turnip driver

For `turnip` modes on Adreno the renderer card shows the driver with **Own driver…** and **Use the bundled one**
(`TurnipDriver.java`). It takes an adrenotools package (a ZIP with `meta.json`, whose `libraryName` names the
library; without it, the archive's only `.so`) or an AArch64 library itself. The file is copied to
`files/launcher/turnip/`; its name and fingerprint are part of the probe report's key, so the probe runs again
for it. The game receives its full path as `PORT_TURNIP_DRIVER` and passes folder and name to
`adrenotools_open_libvulkan`.

### A PanVK driver on Mali GPUs

A mode of kind `panvk` runs DXVK on Mesa's PanVK, for Arm Mali GPUs. Its `driver` names the library the port
ships (android-port-native-libs, `tools/fetch_panvk.py`); without it the player has to bring one. A port opts in by
adding the mode (`libraries`: DXVK, `libadrenotools.so` and its hooks) to `renderers.modes`
and to a distribution's `renderers`. The launcher lists it on Mali GPUs only, shows the same **Own driver…** button
for it, and keeps it unavailable while there is no driver of either kind. The probe checks the driver under the prefix `panvk.` and
accepts Mesa's PanVK alone, not Arm's driver. It is an experiment: it cannot be `renderers.default` and is never
chosen by itself, and after a start that never reached the game a button leads back to the mode that runs there.
The player's driver arrives in `PORT_TURNIP_DRIVER` like a Turnip one; the host's name for the renderer is `dxvk-panvk`.
