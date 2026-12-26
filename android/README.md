# mkxp-z on Android

An Android app is made of three parts, built without Gradle:

| Part | Where | Built by |
|---|---|---|
| Engine: one `libmain.so` per ABI, with SDL2 inside | the whole repository | Meson, with a cross file written by `cross.py` |
| App: launcher, touch controls, SDL's Java activity | `app/`, and `subprojects/SDL2-*/android-project` | `build_apk.py` |
| Game (optional) | any RPG Maker game folder | `build_apk.py --game` |

Android 8.0 (API 26) or later. The app asks for no permission.

## Building

You need the NDK, a JDK, and the Android SDK packages `build-tools` (35 or later) and `platforms;android-35` (or later).

```sh
export ANDROID_HOME=... ANDROID_NDK_HOME=...

python3 android/cross.py arm64-v8a > cross-arm64.txt
meson setup --cross-file cross-arm64.txt --buildtype release -Dangle=disabled -Dopenssl=disabled build-arm64
ninja -C build-arm64

python3 android/build_apk.py --lib arm64-v8a=build-arm64/libmain.so --strip \
    --game /path/to/game --app-id org.example.mygame --label "My game" \
    --version-name 1.0 --version-code 1 --out mygame.apk
```

`python3 android/build_apk.py --help` lists every option. `--lib` can be repeated for several ABIs. Without `--game` or
`--game-zip`, the APK is a bare player.

**Keep the signing key.** Without `--keystore`, the APK is signed with `~/.android/debug.keystore`, created if needed. Android
only updates an app with an APK signed by the same key; with another key the app must be uninstalled first, which deletes the saves.
`--ks-pass` also accepts `env:NAME` and `file:PATH`, which keep the password out of the command line.

## Which game is played

1. `Android/data/<app id>/files/game` in the shared storage, if it contains `mkxp.json` or `Game.ini`. This is for development. Start
   the app once so that Android creates the folder, then `adb push /path/to/game/. /sdcard/Android/data/<app id>/files/game`.
2. Otherwise, the game inside the APK. It is unpacked to `game/` in the app's private storage at the first start, and again when its
   content changes (`assets/game.version` is a hash of it). During an update, there must be room for both copies; if there is not, the
   old one is deleted first.

The saves are elsewhere in the private storage. The installer only ever touches `game`, `game.tmp` and `game.version` there. Android's
backup covers the saves and leaves these three out.

`*.exe`, `*.dll`, `*.bat`, `desktop.ini`, `Thumbs.db`, `.DS_Store` and `.git*` are left out of the APK. Add more with
`--game-exclude`: a pattern matches a whole relative path (`Graphics/Drafts/*`) or any one file or folder name (`*.psd`).

## Controls

The touch controls press keys of the engine's default keyboard bindings:

| Control | Key | RGSS1 button | Pokémon Essentials |
|---|---|---|---|
| Pad | arrows | directions | directions |
| A | C | C | Use |
| B, and Android's Back | X | B | Back, run |
| X | Z | A | Action |
| Y | D | Z | Special |
| L | A | X | Page up |
| R | S | Y | Page down |

They disappear when a keyboard or a gamepad is used, and come back at the next touch. If the player changes the keyboard bindings
(F1), the touch controls follow the keys and not the buttons. In RGSS2 and RGSS3 games the C key is not bound by default, so A does
nothing until it is.

## Testing

An APK built with `--debuggable` accepts environment variables (`KEY=VALUE`, separated by `;` or line breaks) and program arguments
(separated by spaces). Other APKs ignore them. `-S` stops the running game first; without it they would have no effect.

```sh
adb shell am start -S -n <app id>/org.mkxpz.app.LauncherActivity --es env "'A=1;B=2'" --es args "'debug'"
adb logcat -s mkxp-z SDL
```

## Limits

- SDL is built without hidapi, haptics, sensors, audio and locale support. `app/src/org/libsdl/app/HIDDeviceManager.java` stands in for
  SDL's class of the same name. Gamepads work through Android's own input events; those that Android itself does not support do not.
- The game and the APK must each stay under 4 GB.
- The engine runs in its own process (`:game`), which is killed when the game ends: Ruby can only start once per process.
