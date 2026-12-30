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
    --keystore mygame.keystore --ks-pass file:mygame.keystore.pass \
    --version-name 1.0 --version-code 1 --out mygame.apk
```

`python3 android/build_apk.py --help` lists every option. `--lib` can be repeated for several ABIs. Without `--game` or
`--game-zip`, the APK is a bare player.

**Keep the signing key.** Android only updates an app with an APK signed by the same key; with another key the app must be
uninstalled first, which deletes the saves (the uninstall dialog offers to keep them, and Android's backup has them if the player
turned it on). So an APK with a game needs `--keystore`. Make the key once and keep it somewhere that outlives the build machine:

```sh
keytool -genkeypair -keystore mygame.keystore -storetype PKCS12 -alias mygame -keyalg RSA -keysize 4096 -validity 20000 \
    -dname "CN=My game" -storepass:file mygame.keystore.pass
```

`--ks-pass` accepts `pass:X`, `env:NAME` and `file:PATH`; the last two keep the password out of the command line. The script ends
with the SHA-256 digest of the certificate: two builds that must update each other show the same one. Without a game, or with
`--allow-debug-key`, the APK is signed with `~/.android/debug.keystore`, created if needed.

## Which game is played

1. `Android/data/<app id>/files/game` in the shared storage, if it contains `mkxp.json` or `Game.ini`. This is for development. Start
   the app once so that Android creates the folder, then `adb push /path/to/game/. /sdcard/Android/data/<app id>/files/game`.
2. Otherwise, the game inside the APK. It is unpacked to `game/` in the app's private storage at the first start, and again when its
   content changes (`assets/game.version` is a hash of it). During an update, there must be room for both copies; if there is not, the
   old one is deleted first.

The saves are elsewhere in the private storage. The installer only ever touches `game`, `game.tmp` and `game.version` there, and
`pack` and `pack.tmp` for the [second file](#a-second-file). Android's backup covers the saves and leaves these out.

`*.exe`, `*.dll`, `*.bat`, `desktop.ini`, `Thumbs.db`, `.DS_Store` and `.git*` are left out of the APK. Add more with
`--game-exclude`: a pattern matches a whole relative path (`Graphics/Drafts/*`) or any one file or folder name (`*.psd`).

## A second file

An APK must stay under 2 GB, and so must a file of a GitHub release. The folders that do not fit can go in a second file, which
the player downloads next to the app:

```sh
python3 android/build_apk.py ... --game /path/to/game --pack-folders folders.txt --pack-name mygame-images --out mygame.apk
```

`folders.txt` has one folder of the game per line (`Graphics/Extras/Forest`). They are left out of the APK and written to
`mygame-images-<digest>.zip`, next to it. The script fails if either file passes 2 GB.

At its first start the app asks for this file. "Choose the file" opens Android's file picker, so the app still needs no permission;
"Play without it" starts the game, which must then cope with the missing folders. The app asks once per file. A long press on its
icon ("Second file") brings the screen back, but not while the game runs: the engine lists its files when it starts. Once the file
is installed, the app offers to delete the download. A debuggable app that is given environment variables does not ask.

The folders are kept in `pack/` in the private storage, outside of `game/`, so an update of the game does not lose them. Before each
start, `GamePack.java` puts symbolic links to them in `game/`. The APK lists the folders it does without, each with a digest
(`assets/pack.list`), and the zip file starts with the same list: after an update, the app asks for the new file only if one of these
folders is new or has changed. Until then the game plays with the older ones. The zip file must be stored, not compressed, and can
only hold files of the folders in its list.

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

They disappear when a keyboard or a gamepad is used, and come back at the next touch. The touch controls press keys, not buttons:
with other keyboard bindings they follow the keys. The key bindings menu (F1) is a second window and does not exist on Android. In
RGSS2 and RGSS3 games the C key is not bound by default, so A does nothing until it is.

A key is seen pressed by one `Input.update` at least, however short the press: a tap is never lost in a slow frame, and the Enter and
Backspace of a soft keyboard, which are pressed and released at once, reach the game.

`Input.text_input = true` shows the soft keyboard. Android's Back closes it; a touch on the screen brings it back as long as the
game waits for text.

## In the background

When the app leaves the screen (Home, another app, screen off), the engine stops at its next `Graphics.update`, gives up its GL
context and sleeps, with the audio device paused. It wakes up with the app. The time spent asleep does not count in `System.uptime`,
so the play time and the timers of a game stand still. A game that is busy for long without `Graphics.update` (a long load) goes to
sleep when it gets there, or not at all when the app is back on screen before.

## The log

The engine's output (the console lines of the game, script errors, Ruby's crash report, the shader logs) goes to Android's system
log, which a player cannot read. The app also keeps it in two files of its own, one for the last run and one for the run before,
each starting with the app version, the device, the Android version and the screen.

When the game's process ended on a failure (a crash, or Android stopping it for lack of memory while it was on screen), the app says
so at its next start and offers to send the log. A long press on the app's icon offers it at any time ("Game log"), over a game
that is running too: "Start the game" then goes back to it. "Send the log" writes a report in the Downloads folder
(`<app name>-log-<date>.txt`: the device, how the last runs ended, then the two logs) and opens Android's share sheet with it.

Before Android 11 the app is not told how the process ended, so only the long press offers the log; before Android 10 the report
is shared as text and not saved. The log files are in the app's private storage, outside its backups, 8 MB each at most: a log
that gets full starts again, so it always ends with what the game printed last.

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
- The game in the APK, the APK and the second file must each stay under 2 GB.
- No audio focus: the game's sound plays over another app's, and goes on from the speaker when headphones are unplugged.
- The engine runs in its own process (`:game`), which is killed when the game ends: Ruby can only start once per process.
