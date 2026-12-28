"""Prepare the launcher base for a game's APK build.

    python tools/launcher.py prepare --spec GAME/android/port.json --manifest GAME/android/app/AndroidManifest.xml --out BUILD/launcher
    python tools/launcher.py check --spec GAME/android/port.json
    python tools/launcher.py probe --package org.example.port.launcher --out BUILD/lib/arm64-v8a

prepare writes into --out:
  src/<package>/*.java        the base's sources in the game's own Java package (app.javaPackage, by
                              default "<manifest package>.launcher"): the base is a template, every
                              game gets its own copy at build time
  AndroidManifest.xml         the game's manifest with its two markers expanded:
                                <!-- launcher:manifest -->     permissions and <queries> (inside <manifest>)
                                <!-- launcher:application -->  the launcher's activities and services
                              (with a minSdkVersion below 30 also the storage permissions of Android 8-10
                              and requestLegacyExternalStorage for Android 10)
  assets/launcher/port.json   the specification the launcher reads at run time
  assets/launcher/build.json  versionName, versionCode, commit and build time
and prints a JSON summary. With app.steam in port.json, src also holds the sources of android/steam, and "libraries"
in the summary names the pinned Java libraries they need (android-port-build packages them). A build script imports prepare() instead. Standard library only.

probe compiles native/vulkan_probe.c into libportprobe.so (arm64-v8a, 16 KB pages) with the Android
NDK for the game's launcher package: the Vulkan driver check behind the DXVK renderers (Probe.java).
A build script calls build_probe() and puts the library beside the game's own.
"""
import argparse
import datetime
import json
import os
from pathlib import Path
import re
import subprocess
import sys
from xml.etree import ElementTree
from xml.sax.saxutils import escape as xml_escape

ROOT = Path(__file__).resolve().parents[1]
SOURCES = ROOT / "android/src/port/launcher"
STEAM = ROOT / "android/steam"   # only in the APK of a game whose port.json has app.steam
TEMPLATE_PACKAGE = "port.launcher"
PROBE_SOURCE = ROOT / "native/vulkan_probe.c"
PROBE_LIBRARY = "libportprobe.so"
LANGUAGES = ("en", "ru", "de", "pl")
KINDS = ("gles", "vulkan", "turnip", "panvk")
OPTION_TYPES = ("bool", "choice", "range", "text")
OPTION_PAGES = ("game", "display", "controls", "diagnostics")
ANDROID = "http://schemas.android.com/apk/res/android"


class SpecError(ValueError):
    pass


def text_ok(value):
    if isinstance(value, str):
        return bool(value)
    return isinstance(value, dict) and value and all(isinstance(k, str) and isinstance(v, str) for k, v in value.items())


def validate_voices(spec, voices, depots, need, extras=False):
    """Checks app.steam.voices, the voices a player can choose for a download, or app.steam.extras, its add-ons and languages;
    returns the depots it names, as text."""
    where = "app.steam.extras" if extras else "app.steam.voices"
    need(isinstance(voices, dict), f"{where} must be an object")
    if not isinstance(voices, dict):
        return set()
    unknown = set(voices) - ({"part", "base", "option", "packs", "button", "size", "own"} if extras else {"part", "base", "note", "option", "packs"})
    if extras:
        need(text_ok(voices.get("button")), f"{where}.button must be the words of the button for a game that is there")
        need(type(voices.get("size")) is int and voices["size"] > 0, f"{where}.size must be the game's bytes on the device without any pack")
    need(not unknown, f"{where}: unknown {', '.join(sorted(unknown))}")
    part = voices.get("part")
    need(isinstance(part, str) and part in depots, f"{where}.part must be one of app.steam.depots")
    need(text_ok(voices.get("base")), f"{where}.base must be the title of the {'language' if extras else 'voices'} that belong{'s' if extras else ''} to the game")
    need("note" not in voices or text_ok(voices["note"]), f"{where}.note must be a text or a map of texts")
    option = next((o for o in spec.get("options", []) if o.get("key") == voices.get("option")), None)
    need("option" not in voices or option is not None and option.get("type") == "choice",
         f"{where}.option must be the key of a choice option")
    values = [c.get("value") for c in option.get("choices", [])] if option else []
    game = {i for ids in depots.values() if isinstance(ids, list) for i in ids}
    parts = [p for d in spec.get("distributions", []) for p in d.get("parts", []) if part in (p.get("id"), f"{d.get('id')}/{p.get('id')}")]
    packs = voices.get("packs")
    need(isinstance(packs, list) and packs and all(isinstance(p, dict) for p in packs), f"{where}.packs must list the voices to choose from")
    own = voices.get("own")
    if extras and own is not None:
        good = isinstance(own, dict) and set(own) == {"file", "key", "values"} and isinstance(own["values"], dict) and own["values"]
        need(good and all(isinstance(own[k], str) and own[k] for k in ("file", "key")) and not own["file"].endswith("/"),
             f"{where}.own must hold file (a file of the game), key and values (each value of the key with the id of its language)")
        languages = {p.get("id") for p in packs if isinstance(p, dict) and not p.get("addon")} if isinstance(packs, list) else set()
        need(not good or all(isinstance(v, str) and v in languages for v in own["values"].values()), f"{where}.own.values must name languages of packs")
    ids, paths, named = [], [], set()
    for pack in packs if isinstance(packs, list) and all(isinstance(p, dict) for p in packs) else ():
        name = pack.get("id")
        unknown = set(pack) - {"id", "title", "depots", "path", "size", *(("addon", "moved", "required", "keep") if extras else ())}
        addon = extras and pack.get("addon", False)
        need(type(addon) is bool and type(pack.get("moved", False)) is bool, f"{where}: {name}: addon and moved must be true or false")
        for key in ("required", "keep"):
            paths_of = pack.get(key, [])
            below = str(pack.get("path")).lower()
            need(isinstance(paths_of, list) and all(isinstance(p, str) and p.lower().startswith(below) and p.lower() != below for p in paths_of),
                 f"{where}: {name}: {key} must list paths below the pack's own")
        need(not pack.get("keep") or pack.get("required"), f"{where}: {name}: a pack with keep must say in required what makes it complete")
        need(not pack.get("keep") or not pack.get("moved"), f"{where}: {name}: a moved pack holds nothing of the player's")
        need(not unknown, f"{where}: {name}: unknown {', '.join(sorted(unknown))}")
        need(isinstance(name, str) and re.fullmatch(r"[\w-]+", name) and name not in ids, f"{where}: id {name!r} must be [A-Za-z0-9_-]+ and its own")
        ids.append(name)
        need(option is None or addon or name in values, f"{where}: {name} is not a value of the option {voices.get('option')}")
        need(text_ok(pack.get("title")), f"{where}: {name}: title must be a text or a map of texts")
        of = pack.get("depots")
        good = isinstance(of, list) and of and all(type(i) is int and i > 0 for i in of)
        need(good, f"{where}: {name}: depots must be a list of Steam depot ids")
        if good:
            need(not game & set(of), f"{where}: {name}: a depot of the game itself cannot be chosen")
            named |= {str(i) for i in of}
        need(type(pack.get("size")) is int and pack["size"] > 0, f"{where}: {name}: size must be the pack's bytes on the device")
        path = pack.get("path")
        good = isinstance(path, str) and re.fullmatch(r"([^/\\]+/)+", path) and not {".", ".."} & set(path.split("/"))
        need(good, f"{where}: {name}: path must be the pack's own folder in the game, with / at its end")
        if good:
            lower = path.lower()
            need(not any(lower.startswith(p) or p.startswith(lower) for p in paths), f"{where}: {name}: its folder is not its own")
            need(all(any(n.endswith("/") and lower.startswith(n.lower()) or addon and n.lower().startswith(lower) for n in p.get("needed", [])) for p in parts),
                 f"{where}: {name}: the part's needed must name a folder that holds {path}, or a folder or ZIP would come without it")
            need(not any(r.lower().startswith(lower) for p in parts for r in p.get("required", [])),
                 f"{where}: {name}: the game requires a file of {path}, so it cannot be a choice")
            paths.append(lower)
    return named


def validate(spec):
    """Raises SpecError naming everything wrong with a port.json."""
    errors = []

    def need(condition, message):
        if not condition:
            errors.append(message)

    def theme_colours(theme, path, keys):
        need(isinstance(theme, dict), f"{path} must be an object")
        if isinstance(theme, dict):
            for key in keys:
                if key in theme:
                    need(isinstance(theme[key], str) and re.fullmatch(r"#[0-9a-fA-F]{6}", theme[key]),
                         f"{path}.{key} must be an opaque #RRGGBB colour")

    theme_colours(spec.get("theme", {}), "theme", ("playGlow", "playParticles"))
    theme = spec.get("theme")
    effect = theme.get("playEffect", "none") if isinstance(theme, dict) else "none"
    need(effect in ("sparkle", "pulse", "none"), "theme.playEffect must be sparkle, pulse or none")
    need(spec.get("schema") == 1, "schema must be 1")
    app = spec.get("app") or {}
    need(isinstance(app.get("label"), str) and app.get("label"), "app.label is required")
    if "iconLabel" in app:
        need(isinstance(app["iconLabel"], str) and app["iconLabel"].strip(), "app.iconLabel must be a non-empty text")
    for key in ("title", "subtitle"):
        if key in app:
            need(text_ok(app[key]), f"app.{key} must be a text or a map of texts")
    if "adrenoOnly" in app:
        need(isinstance(app["adrenoOnly"], bool), "app.adrenoOnly must be true or false")
    if "overlayMenu" in app:
        overlay = app["overlayMenu"]
        need(isinstance(overlay, (bool, dict)), "app.overlayMenu must be true, false or an object")
        if isinstance(overlay, dict):
            unknown = set(overlay) - {"handleSide", "handleHeight", "handleOpacity"}
            need(not unknown, f"app.overlayMenu: unknown {', '.join(sorted(unknown))}")
            need(overlay.get("handleSide", "right") in ("right", "left"), "app.overlayMenu.handleSide must be right or left")
            height = overlay.get("handleHeight", 35)
            need(type(height) is int and 0 <= height <= 100 and height % 5 == 0,
                 "app.overlayMenu.handleHeight must be a percentage from 0 to 100 in steps of 5")
            opacity = overlay.get("handleOpacity", 55)
            need(type(opacity) is int and 10 <= opacity <= 100 and opacity % 5 == 0,
                 "app.overlayMenu.handleOpacity must be a percentage from 10 to 100 in steps of 5")
    if "steam" in app:
        steam = app["steam"]
        need(isinstance(steam, dict), "app.steam must be an object")
        if isinstance(steam, dict):
            unknown = set(steam) - {"appId", "saves", "depots", "tested", "voices", "extras", "licences"}
            need(not unknown, f"app.steam: unknown {', '.join(sorted(unknown))}")
            need(type(steam.get("appId")) is int and steam["appId"] > 0, "app.steam.appId must be the game's Steam app id")
            saves = steam.get("saves", "userdata/SteamCloud")
            if saves is False:   # no Steam Cloud: the account is only for the download
                saves = "none"
                need(steam.get("depots"), "app.steam.saves is false and nothing can be downloaded: the card would be of no use")
            if isinstance(saves, dict):   # files in the game's folder that Steam keeps in step on the PC by itself
                need(set(saves) == {"part", "prefix", "files"}, "app.steam.saves as an object needs part, prefix and files, and nothing else")
                need([name for d in spec.get("distributions", []) for p in d.get("parts", [])
                      for name in (p.get("id"), f"{d.get('id')}/{p.get('id')}")].count(saves.get("part")) == 1,
                     "app.steam.saves.part must be the id of exactly one part, or distribution/part")
                need(isinstance(saves.get("prefix"), str) and re.fullmatch(r"%\w+%", saves["prefix"]),
                     'app.steam.saves.prefix must be the name Steam gives the game\'s folder, such as "%GameInstall%"')
                files = saves.get("files")
                need(isinstance(files, list) and files and all(isinstance(name, str) and re.fullmatch(
                    r"(?:[\w -][\w. -]*/)*[\w*? -][\w.*? -]*", name) and "**" not in name for name in files),
                     "app.steam.saves.files must be paths in the part, with * and ? only in the file's name, such as Save/*.sav")
                saves = "none"
            need(isinstance(saves, str) and re.fullmatch(r"[\w-][\w.-]*(/[\w-][\w.-]*)*", saves),
                 "app.steam.saves must be a folder in the app's own folder, such as userdata/SteamCloud")
            depots = steam.get("depots", {})
            need(isinstance(depots, dict), "app.steam.depots must map a part's id to its Steam depots")
            parts = [name for d in spec.get("distributions", []) for p in d.get("parts", [])
                     for name in (p.get("id"), f"{d.get('id')}/{p.get('id')}")]
            for part, ids in depots.items() if isinstance(depots, dict) else ():
                need(parts.count(part) == 1, f"app.steam.depots: {part} must be the id of exactly one part, or distribution/part")
                fetched = [p.get("needed") for d in spec.get("distributions", []) for p in d.get("parts", [])
                           if part in (p.get("id"), f"{d.get('id')}/{p.get('id')}")]
                need(all(fetched), f"app.steam.depots.{part}: the part's needed must say what is fetched, without the Windows programs")
                need(isinstance(ids, list) and ids and all(type(i) is int and i > 0 for i in ids),
                     f"app.steam.depots.{part} must be a list of Steam depot ids")
            tested = steam.get("tested", {})
            need(isinstance(tested, dict), "app.steam.tested must map a depot id to the manifest id the port was tested with")
            named = {str(i) for ids in depots.values() if isinstance(ids, list) for i in ids} if isinstance(depots, dict) else set()
            if "voices" in steam:
                named |= validate_voices(spec, steam["voices"], depots if isinstance(depots, dict) else {}, need)
            if "extras" in steam:
                need("voices" not in steam, "app.steam: extras and voices exclude each other")
                named |= validate_voices(spec, steam["extras"], depots if isinstance(depots, dict) else {}, need, True)
            licences = steam.get("licences", {})
            need(isinstance(licences, dict) and "extras" in steam or not licences, "app.steam.licences must map the app id of an add-on to its depots, for app.steam.extras")
            covered = []
            for app_id, of in licences.items() if isinstance(licences, dict) else ():
                need(app_id.isdigit() and int(app_id) > 0 and int(app_id) != steam.get("appId"), f"app.steam.licences: {app_id} must be the app id of an add-on")
                good = isinstance(of, list) and of and all(type(i) is int for i in of)
                need(good, f"app.steam.licences.{app_id} must be a list of Steam depot ids")
                covered += of if good else []
            own = {str(i) for ids in depots.values() if isinstance(ids, list) for i in ids} if isinstance(depots, dict) else set()
            need(len(set(covered)) == len(covered) and all(str(i) in named and str(i) not in own for i in covered),
                 "app.steam.licences: every depot must be one of app.steam.extras, once")
            for depot, manifest in tested.items() if isinstance(tested, dict) else ():
                need(depot in named, f"app.steam.tested: {depot} is not in app.steam.depots or app.steam.voices")
                need(isinstance(manifest, str) and re.fullmatch(r"[1-9][0-9]{0,19}", manifest),
                     f"app.steam.tested.{depot} must be a Steam manifest id as text, in quotes")
    github = app.get("github", "")
    need(github == "" or re.fullmatch(r"[\w.-]+/[\w.-]+", github or ""), "app.github must be OWNER/NAME or empty")
    for language in app.get("languages", ["en"]):
        need(language in LANGUAGES, f"app.languages: {language} is not one of {', '.join(LANGUAGES)}")
    for entry in app.get("licenses", []):
        path = entry.get("path") if isinstance(entry, dict) else entry
        need(isinstance(path, str) and path and ".." not in path.split("/") and not path.startswith("/"),
             f"app.licenses: {entry!r} must be an asset path or {{\"path\", \"title\"}}")
        if isinstance(entry, dict) and "title" in entry:
            need(text_ok(entry["title"]), f"app.licenses: {path}: title must be a text or a map of texts")
    package = app.get("javaPackage", "")
    need(package == "" or re.fullmatch(r"[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)+", package), "app.javaPackage must be a Java package")
    renderers = spec.get("renderers") or {}
    modes = [m.get("id") for m in renderers.get("modes", [])]
    for mode in renderers.get("modes", []):
        need(isinstance(mode.get("id"), str) and mode.get("id"), "renderers.modes[].id is required")
        need(mode.get("kind", "gles") in KINDS, f"renderer {mode.get('id')}: kind must be one of {', '.join(KINDS)}")
        if "vulkan" in mode:
            need(re.fullmatch(r"\d+\.\d+", str(mode["vulkan"])), f"renderer {mode.get('id')}: vulkan must look like 1.3")
        if "adreno" in mode:
            need(isinstance(mode["adreno"], list) and len(mode["adreno"]) == 2, f"renderer {mode.get('id')}: adreno must be [min, max]")
        if mode.get("kind") == "turnip":
            need(isinstance(mode.get("driver"), str) and mode.get("driver", "").endswith(".so"),
                 f"renderer {mode.get('id')}: a turnip mode names its driver library (\"driver\": \"lib….so\")")
        if mode.get("kind") == "panvk" and "driver" in mode:
            need(isinstance(mode["driver"], str) and mode["driver"].endswith(".so"),
                 f"renderer {mode.get('id')}: driver must be the name of a library")
        if "needsBC" in mode:
            need(isinstance(mode["needsBC"], bool), f"renderer {mode.get('id')}: needsBC must be true or false")
    if modes:
        need(renderers.get("default", modes[0]) in modes, "renderers.default must be one of the modes")
        need(all(m.get("kind") != "panvk" or m.get("id") != renderers.get("default", modes[0]) for m in renderers["modes"]),
             "renderers.default cannot be a panvk mode: it is an experiment")
    distributions = spec.get("distributions") or []
    need(distributions, "at least one distribution is required")
    ids = set()
    for d in distributions:
        did = d.get("id")
        theme_colours(d.get("theme", {}), f"distribution {did}: theme",
                      ("primaryFill", "accentDark", "playGlow", "playParticles"))
        need(isinstance(did, str) and re.fullmatch(r"[a-z0-9_]+", did or ""), f"distribution id {did!r} must be [a-z0-9_]+")
        need(did not in ids, f"distribution {did} is listed twice")
        ids.add(did)
        need(isinstance(d.get("activity"), str) and "." in d.get("activity", ""), f"distribution {did}: activity must be a class name")
        for mode in d.get("renderers", []):
            need(mode in modes, f"distribution {did}: renderer {mode} is not in renderers.modes")
        parts = d.get("parts") or []
        need(parts, f"distribution {did}: parts are required")
        part_ids = set()
        for p in parts:
            pid = p.get("id")
            need(isinstance(pid, str) and re.fullmatch(r"[a-z0-9_]+", pid or ""), f"{did}: part id {pid!r} must be [a-z0-9_]+")
            need(pid not in part_ids, f"{did}: part {pid} is listed twice")
            part_ids.add(pid)
            need(p.get("required"), f"{did}/{pid}: required is empty")
            for path in p.get("required", []) + p.get("needed", []):
                need(isinstance(path, str) and ".." not in path.split("/") and not path.startswith("/"),
                     f"{did}/{pid}: {path!r} must be a relative path")
    for o in spec.get("options", []):
        need(o.get("type", "bool") in OPTION_TYPES, f"option {o.get('key')}: type must be one of {', '.join(OPTION_TYPES)}")
        need(re.fullmatch(r"[a-z0-9_]+", o.get("key", "")), f"option key {o.get('key')!r} must be [a-z0-9_]+")
        minimum = o.get("defaultMinRamGiB", 0)
        need(type(minimum) is int and 0 <= minimum <= 1024,
             f"option {o.get('key')}: defaultMinRamGiB must be an integer from 0 to 1024")
        need(not minimum or o.get("type", "bool") == "bool",
             f"option {o.get('key')}: defaultMinRamGiB requires a bool option")
        aspect = o.get("minScreenAspect", 0)
        need(type(aspect) in (int, float) and (aspect == 0 or 1 <= aspect <= 4),
             f"option {o.get('key')}: minScreenAspect must be 0 or a number from 1 to 4")
        need(type(o.get("arm64Only", False)) is bool,
             f"option {o.get('key')}: arm64Only must be a boolean")
        need(type(o.get("overlay", False)) is bool,
             f"option {o.get('key')}: overlay must be true or false")
        need(not (o.get("overlay") and o.get("type") == "text"),
             f"option {o.get('key')}: a text option cannot be in the overlay menu")
        when = o.get("shownWhen", {})
        need(isinstance(when, dict), f"option {o.get('key')}: shownWhen must map option keys to values")
        for other, values in when.items() if isinstance(when, dict) else ():
            values = values if isinstance(values, list) else [values]
            source = next((x for x in spec.get("options", []) if x.get("key") == other), None)
            need(source is not None and other != o.get("key") and source.get("type", "bool") in ("bool", "choice"),
                 f"option {o.get('key')}: shownWhen names {other!r}, which is not another bool or choice option")
            if source is None:
                continue
            allowed = [c.get("value") for c in source.get("choices", [])] if source.get("type") == "choice" else ["0", "1"]
            need(values and all(value in allowed for value in values),
                 f"option {o.get('key')}: shownWhen {other} must be among {', '.join(map(str, allowed))}")
        for only in o.get("only", []):
            need(only in ids, f"option {o.get('key')}: unknown distribution {only}")
        if o.get("type") == "choice":
            need(o.get("choices"), f"option {o.get('key')}: choices are required")
        if o.get("type") == "range":
            lo, hi, step, default = o.get("min"), o.get("max"), o.get("step", 1), o.get("default")
            ok = all(type(x) is int for x in (lo, hi, step)) and step > 0 and lo < hi and (hi - lo) % step == 0
            need(ok, f"option {o.get('key')}: a range needs integers min < max and a step > 0 that divides max - min")
            if ok:
                need(type(default) is int and lo <= default <= hi and (default - lo) % step == 0,
                     f"option {o.get('key')}: default must be an integer on the range's steps")
            need(isinstance(o.get("unit", ""), str), f"option {o.get('key')}: unit must be a string")
        need(o.get("page", "game") in OPTION_PAGES,
             f"option {o.get('key')}: page must be one of {', '.join(OPTION_PAGES)}")
    for key, value in (spec.get("hints") or {}).items():
        need(key in ("gameFiles", "options") and text_ok(value), f"hints.{key}: a text or a map of texts for gameFiles or options")
    for c in (spec.get("cleanup") or {}).get("categories", []):
        need(c.get("id") and c.get("globs"), "cleanup categories need an id and globs")
        for glob in c.get("globs", []):
            need(".." not in glob.split("/"), f"cleanup {c.get('id')}: {glob!r} must stay inside the game folder")
    if errors:
        raise SpecError("port.json:\n  " + "\n  ".join(errors))


def manifest_attribute(text, name):
    match = re.search(r'\b' + re.escape(name) + r'\s*=\s*"([^"]*)"', text)
    return match.group(1) if match else None


def java_package(spec, manifest_text):
    package = (spec.get("app") or {}).get("javaPackage", "")
    if package:
        return package
    application = manifest_attribute(manifest_text, "package")
    if not application:
        raise SpecError("the manifest has no package attribute; set app.javaPackage")
    return application + ".launcher"


def render_sources(package, out, steam=False):
    """The base's sources, with the Steam ones on request, in the game's package; returns the written files."""
    target = Path(out) / package.replace(".", "/")
    target.mkdir(parents=True, exist_ok=True)
    written = []
    for source in sorted(SOURCES.glob("*.java")) + (sorted((STEAM / "src/port/launcher").glob("*.java")) if steam else []):
        text = source.read_text(encoding="utf-8")
        line = f"package {TEMPLATE_PACKAGE};"
        if not text.startswith(line):
            raise SpecError(f"{source.name} does not start with '{line}'")
        path = target / source.name
        path.write_text(f"package {package};" + text[len(line):], encoding="utf-8", newline="\n")
        written.append(path)
    return written


def min_sdk(text):
    """The manifest's minSdkVersion (1 when it names none, as Android reads it)."""
    match = re.search(r'android:minSdkVersion\s*=\s*"(\d+)"', text)
    return int(match.group(1)) if match else 1


def expand_manifest(text, spec, package):
    """The game's manifest with the launcher's permissions, queries and components in place."""
    app = spec.get("app") or {}
    for marker in ("<!-- launcher:manifest -->", "<!-- launcher:application -->"):
        if text.count(marker) != 1:
            raise SpecError(f"the manifest needs exactly one {marker}")
    launchers = re.findall(r'<category\s+android:name="android\.intent\.category\.LAUNCHER"', text)
    if launchers:
        raise SpecError("another activity is the home-screen entry (category LAUNCHER): the launcher takes it")
    declared = set(re.findall(r'<uses-permission\s+android:name="([^"]+)"', text))
    permissions = ["android.permission.POST_NOTIFICATIONS", "android.permission.FOREGROUND_SERVICE",
                   "android.permission.FOREGROUND_SERVICE_DATA_SYNC", "android.permission.WAKE_LOCK"]
    legacy = []
    if app.get("allFilesAccess", True):
        permissions.insert(0, "android.permission.MANAGE_EXTERNAL_STORAGE")
        if min_sdk(text) < 30:
            # Android 8-10 have no "All files access": there the launcher asks for these
            # (Storage.requestAllFiles), which only works when the manifest declares them.
            legacy = ["android.permission.READ_EXTERNAL_STORAGE", "android.permission.WRITE_EXTERNAL_STORAGE"]
    if (app.get("github") and app.get("updates", True)) or "steam" in app:
        permissions.append("android.permission.INTERNET")
    if "steam" in app:
        permissions += ["android.permission.ACCESS_NETWORK_STATE", "android.permission.RECEIVE_BOOT_COMPLETED"]
    if app.get("localNetwork"):
        permissions.append("android.permission.ACCESS_LOCAL_NETWORK")
    head = ["  <!-- Added by the launcher base (tools/launcher.py). -->"]
    head += [f'  <uses-permission android:name="{name}" />' for name in permissions if name not in declared]
    head += [f'  <uses-permission android:name="{name}" android:maxSdkVersion="29" />' for name in legacy if name not in declared]
    if legacy and "requestLegacyExternalStorage" not in text:
        # Android 10 gives a target SDK of 29 or later scoped storage unless the app asks for the
        # legacy view: game files are read by path. Android 11+ ignores the flag (All files access).
        at = text.rfind("<application", 0, text.index("<!-- launcher:application -->"))
        if at < 0:
            raise SpecError("<!-- launcher:application --> must be inside <application>")
        at += len("<application")
        text = text[:at] + ' android:requestLegacyExternalStorage="true"' + text[at:]
    head += [
        "  <queries>",
        '    <intent><action android:name="android.intent.action.OPEN_DOCUMENT_TREE" /></intent>',
        '    <intent><action android:name="android.intent.action.OPEN_DOCUMENT" /><data android:mimeType="*/*" /></intent>',
        '    <intent><action android:name="android.intent.action.VIEW" /><data android:scheme="https" /></intent>',
        '    <package android:name="com.google.android.documentsui" />',
        '    <package android:name="com.android.documentsui" />',
        *(['    <package android:name="com.valvesoftware.android.steam.community" />'] if "steam" in app else []),
        "  </queries>",
    ]
    process = (app.get("processes") or {}).get("launcher", ":launcher")
    where = f' android:process="{process}"' if process else ""
    probe = (app.get("processes") or {}).get("probe", ":probe")
    vulkan = any(m.get("kind") in ("vulkan", "turnip", "panvk") for m in (spec.get("renderers") or {}).get("modes", []))
    changes = "orientation|screenSize|smallestScreenSize|screenLayout|keyboardHidden|keyboard|navigation|uiMode|density"
    # The name under the home-screen icon; without it Android shows the <application> label there too.
    icon = f' android:label="{xml_escape(app["iconLabel"], {chr(34): "&quot;"})}"' if app.get("iconLabel") else ""
    body = [
        "    <!-- The launcher base (tools/launcher.py): the home-screen entry. -->",
        f'    <activity android:name="{package}.LauncherActivity" android:exported="true"{where}{icon}',
        '        android:theme="@android:style/Theme.Material.NoActionBar"',
        f'        android:configChanges="{changes}">',
        "      <intent-filter>",
        '        <action android:name="android.intent.action.MAIN" />',
        '        <category android:name="android.intent.category.LAUNCHER" />',
        "      </intent-filter>",
        "    </activity>",
        f'    <activity android:name="{package}.FileBrowserActivity" android:exported="false"{where}',
        '        android:theme="@android:style/Theme.Material.NoActionBar"',
        f'        android:configChanges="{changes}" />',
        f'    <service android:name="{package}.Work$WorkService" android:exported="false"{where}',
        '        android:foregroundServiceType="dataSync" />',
    ]
    if "steam" in app:
        body += [f'    <service android:name="{package}.SteamSync$KeepAlive" android:exported="false"{where}',
                 '        android:foregroundServiceType="dataSync" />',
                 "    <!-- Notices the end of the game in a small process of its own; the job then sends the saves. -->",
                 f'    <service android:name="{package}.SteamAfterPlay$Watch" android:exported="false" android:process=":steam" />',
                 f'    <service android:name="{package}.SteamAfterPlay$Send" android:exported="false"{where}',
                 '        android:permission="android.permission.BIND_JOB_SERVICE" />']
    if vulkan:
        body += [
            "    <!-- The Vulkan driver check (libportprobe.so): a driver that crashes takes only this process. -->",
            f'    <service android:name="{package}.Probe" android:exported="false" android:process="{probe}" />',
        ]
    text = text.replace("<!-- launcher:manifest -->", "\n".join(head).lstrip())
    return text.replace("<!-- launcher:application -->", "\n".join(body).lstrip())


def git_commit(folder):
    try:
        result = subprocess.run(["git", "-C", str(folder), "rev-parse", "--short=8", "HEAD"], capture_output=True, text=True, timeout=20)
        return result.stdout.strip() if result.returncode == 0 else ""
    except (OSError, subprocess.SubprocessError):
        return ""


def write_assets(spec, manifest_text, out, game_root):
    folder = Path(out) / "launcher"
    folder.mkdir(parents=True, exist_ok=True)
    (folder / "port.json").write_text(json.dumps(spec, ensure_ascii=False, indent=1) + "\n", encoding="utf-8", newline="\n")
    build = {
        "versionName": manifest_attribute(manifest_text, "android:versionName") or "",
        "versionCode": int(manifest_attribute(manifest_text, "android:versionCode") or 0),
        "commit": git_commit(game_root),
        "built": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
    }
    (folder / "build.json").write_text(json.dumps(build, indent=1) + "\n", encoding="utf-8", newline="\n")
    return build


def ndk_root():
    """The newest Android NDK: ANDROID_NDK_HOME / ANDROID_NDK_ROOT, else the SDK's ndk folder."""
    for name in ("ANDROID_NDK_HOME", "ANDROID_NDK_ROOT"):
        if os.environ.get(name) and Path(os.environ[name]).is_dir():
            return Path(os.environ[name])
    sdk = next((Path(os.environ[n]) for n in ("ANDROID_HOME", "ANDROID_SDK_ROOT", "ANDROID_SDK")
                if os.environ.get(n) and Path(os.environ[n]).is_dir()), Path.home() / "AppData/Local/Android/Sdk")
    versions = sorted((sdk / "ndk").glob("*"), key=lambda p: [int(x) for x in re.findall(r"\d+", p.name)])
    return versions[-1] if versions else None


def ndk_clang(ndk=None):
    ndk = Path(ndk) if ndk else ndk_root()
    if ndk is None:
        raise SpecError("no Android NDK: set ANDROID_NDK_HOME")
    for host in ("windows-x86_64", "linux-x86_64", "darwin-x86_64"):
        for name in ("clang.exe", "clang"):
            clang = ndk / "toolchains/llvm/prebuilt" / host / "bin" / name
            if clang.is_file():
                return clang
    raise SpecError(f"{ndk}: no NDK clang")


def jni_class(package):
    """The JNI name of the launcher's Probe class in the game's package."""
    return (package + ".Probe").replace(".", "/")


def build_probe(out, package, ndk=None, api=30):
    """Compiles libportprobe.so (the Vulkan driver check) for arm64-v8a into the folder out, with
    16 KB page alignment; returns its path. The Java class it registers with is the game's."""
    out = Path(out)
    out.mkdir(parents=True, exist_ok=True)
    library = out / PROBE_LIBRARY
    command = [str(ndk_clang(ndk)), f"--target=aarch64-linux-android{api}", "-std=c11", "-O2", "-fPIC", "-shared",
               "-Wall", "-Wextra", "-Werror", f'-DPORT_PROBE_CLASS="{jni_class(package)}"',
               "-Wl,-z,max-page-size=16384", "-Wl,--build-id=sha1", "-o", str(library), str(PROBE_SOURCE), "-ldl"]
    subprocess.run(command, check=True)
    return library


def prepare(spec_path, manifest_path, out):
    spec_path, manifest_path, out = Path(spec_path), Path(manifest_path), Path(out)
    spec = json.loads(spec_path.read_text(encoding="utf-8"))
    validate(spec)
    manifest_text = manifest_path.read_text(encoding="utf-8")
    package = java_package(spec, manifest_text)
    for name in ("src", "assets"):
        stale = out / name
        if stale.exists():
            for path in sorted(stale.rglob("*"), reverse=True):
                path.unlink() if path.is_file() else path.rmdir()
    steam = "steam" in (spec.get("app") or {})
    sources = render_sources(package, out / "src", steam)
    manifest = out / "AndroidManifest.xml"
    expanded = expand_manifest(manifest_text, spec, package)
    try:
        ElementTree.fromstring(expanded.encode("utf-8"))
    except ElementTree.ParseError as failure:
        raise SpecError(f"{manifest_path}: the manifest is not well-formed XML: {failure}") from failure
    manifest.write_text(expanded, encoding="utf-8", newline="\n")
    build = write_assets(spec, manifest_text, out / "assets", spec_path.parent)
    vulkan = any(m.get("kind") in ("vulkan", "turnip", "panvk") for m in (spec.get("renderers") or {}).get("modes", []))
    return {"package": package, "sources": [str(p) for p in sources], "manifest": str(manifest),
            "assets": str(out / "assets"), "build": build, "probe": vulkan,
            "libraries": str(STEAM / "libraries.json") if steam else None}


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True)
    p = commands.add_parser("prepare")
    p.add_argument("--spec", required=True, type=Path)
    p.add_argument("--manifest", required=True, type=Path)
    p.add_argument("--out", required=True, type=Path)
    c = commands.add_parser("check")
    c.add_argument("--spec", required=True, type=Path)
    b = commands.add_parser("probe")
    b.add_argument("--package", required=True, help="the launcher's Java package, e.g. org.example.port.launcher")
    b.add_argument("--out", required=True, type=Path)
    b.add_argument("--ndk", type=Path)
    args = parser.parse_args()
    try:
        if args.command == "check":
            validate(json.loads(args.spec.read_text(encoding="utf-8")))
            print(f"{args.spec}: valid")
        elif args.command == "probe":
            print(build_probe(args.out, args.package, args.ndk))
        else:
            print(json.dumps(prepare(args.spec, args.manifest, args.out), indent=2))
    except (SpecError, json.JSONDecodeError, subprocess.CalledProcessError) as failure:
        sys.exit(str(failure))


if __name__ == "__main__":
    main()
