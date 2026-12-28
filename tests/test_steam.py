"""Compiles the sources of android/steam against their pinned libraries and runs SteamSelfcheck.java, without an account
and without the network. The libraries come from PORT_JAVA_LIBRARIES (a game's build/java-libraries folder) or from
build/java-libraries here, which is filled from the pinned repository the first time."""
import hashlib
import http.client
import json
import os
from pathlib import Path
import subprocess
import urllib.request


def libraries(root):
    manifest = json.loads((root / "android/steam/libraries.json").read_text(encoding="utf-8"))
    cache = Path(os.environ.get("PORT_JAVA_LIBRARIES") or root / "build/java-libraries")
    cache.mkdir(parents=True, exist_ok=True)
    jars = []
    for item in manifest["artifacts"]:
        group, name, version = item["artifact"].split(":")
        jar = cache / f"{name}-{version}.jar"
        if not jar.is_file():
            url = f"{manifest['repository']}{group.replace('.', '/')}/{name}/{version}/{jar.name}"
            with urllib.request.urlopen(url, timeout=60) as response:
                data = response.read()
            assert hashlib.sha256(data).hexdigest() == item["sha256"], item["artifact"]
            jar.write_bytes(data)
        assert hashlib.sha256(jar.read_bytes()).hexdigest() == item["sha256"], f"{jar} is not the pinned file"
        jars.append(jar)
    return jars


def check(root, folder, android_jar, java_tool):
    try:
        jars = libraries(root)
    except (OSError, http.client.HTTPException) as error:
        print(f"skipped: the Steam sources, their libraries cannot be fetched ({error})")
        return True
    classes = folder / "steam-classes"
    classes.mkdir()
    sources = [*(root / "android/src/port/launcher").glob("*.java"), *(root / "android/steam/src/port/launcher").glob("*.java"),
               root / "tests/SteamSelfcheck.java", root / "tests/CloudSyncSelfcheck.java",
               root / "tests/DownloadSelfcheck.java"]
    path = os.pathsep.join(map(str, [android_jar, *jars]))
    subprocess.run([java_tool("javac"), "--release", "8", "-Xlint:-options", "-encoding", "UTF-8", "-cp", path, "-d", str(classes),
                    *map(str, sources)], check=True)
    json_classes = folder / "json-classes"   # android.jar has only the outside of org.json
    json_classes.mkdir()
    subprocess.run([java_tool("javac"), "--release", "8", "-Xlint:-options", "-encoding", "UTF-8", "-d", str(json_classes),
                    *map(str, sorted((root / "tests/json").rglob("*.java")))], check=True)
    state = folder / "steam-state"
    state.mkdir()
    result = subprocess.run([java_tool("java"), "-cp", os.pathsep.join([str(json_classes), str(classes), *map(str, jars), str(android_jar)]),
                             "port.launcher.SteamSelfcheck", str(state)])
    return result.returncode == 0
