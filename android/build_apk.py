#!/usr/bin/env python3
"""Build a signed APK of mkxp-z, with or without a game inside, without Gradle.

    python3 android/build_apk.py --lib arm64-v8a=build/libmain.so --out mkxp-z.apk
    python3 android/build_apk.py --lib arm64-v8a=build/libmain.so --game /path/to/game \\
        --app-id org.example.mygame --label "My game" --out mygame.apk

Needs a JDK, the Android SDK (build-tools 35 or later, platform 35 or later) and, for --strip, the NDK.
See android/README.md.
"""
import argparse
import fnmatch
import glob
import hashlib
import os
import re
import shutil
import string
import struct
import subprocess
import sys
import tempfile
import zipfile
from xml.sax.saxutils import escape

HERE = os.path.dirname(os.path.abspath(__file__))
REPOSITORY = os.path.dirname(HERE)
APP = os.path.join(HERE, 'app')

MIN_SDK = 26
TARGET_SDK = 35
ELF_MACHINES = {'arm64-v8a': 183, 'x86_64': 62, 'armeabi-v7a': 40, 'x86': 3}

# Files of an RPG Maker project that mean nothing on Android
DEFAULT_EXCLUDES = ['*.exe', '*.dll', '*.bat', 'desktop.ini', 'Thumbs.db', '.DS_Store', '.git*']

# The parts of Android and its tools that read zip files are not all ready for the zip64 format
# Past 2 GiB, Python's zipfile writes zip64 fields, which StoredZip.java does not read
ZIP_MAX_SIZE = 2 ** 31 - 1
ZIP_MAX_ENTRIES = 0xfffe

COPY_SIZE = 1 << 20


def fail(message):
    sys.exit('build_apk.py: error: ' + message)


def say(message):
    print('* ' + message, flush=True)


def run(command, **options):
    """Run a command and return what it wrote. Its output only shows when it fails."""
    command = [str(part) for part in command]
    try:
        result = subprocess.run(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, **options)
    except OSError as error:
        fail('cannot run %s: %s' % (command[0], error))
    output = result.stdout.decode('utf-8', 'replace')
    if result.returncode != 0:
        sys.stderr.write(output)
        fail('%s failed (exit code %d)' % (os.path.basename(command[0]), result.returncode))
    return output


# Tools

def version_of(folder, key):
    """The version that an SDK package declares, as a tuple. The name of its folder can be anything."""
    try:
        with open(os.path.join(folder, 'source.properties'), encoding='utf-8') as file:
            properties = dict(re.findall(r'^\s*([^#=\s]+)\s*=\s*(.*?)\s*$', file.read(), re.M))
    except OSError:
        properties = {}
    return tuple(int(number) for number in re.findall(r'\d+', properties.get(key, '')))


def newest(pattern, key, needed_file):
    folders = [folder for folder in glob.glob(pattern) if os.path.exists(os.path.join(folder, needed_file))]
    return max(folders, key=lambda folder: (version_of(folder, key), folder), default=None)


class Tools:
    def __init__(self, args):
        sdk = args.sdk or os.environ.get('ANDROID_HOME') or os.environ.get('ANDROID_SDK_ROOT')
        if not sdk:
            fail('pass --sdk or set ANDROID_HOME')
        if not os.path.isdir(sdk):
            fail('no Android SDK in %s' % sdk)
        exe, script = ('.exe', '.bat') if os.name == 'nt' else ('', '')

        build_tools = newest(os.path.join(sdk, 'build-tools', '*'), 'Pkg.Revision', 'aapt2' + exe)
        platform = newest(os.path.join(sdk, 'platforms', '*'), 'AndroidVersion.ApiLevel', 'android.jar')
        if not build_tools or version_of(build_tools, 'Pkg.Revision') < (35,):
            fail('build-tools 35 or later not found in %s' % sdk)
        if not platform or version_of(platform, 'AndroidVersion.ApiLevel') < (TARGET_SDK,):
            fail('platform %d or later not found in %s' % (TARGET_SDK, sdk))
        self.android_jar = os.path.join(platform, 'android.jar')
        self.lambda_stubs = os.path.join(build_tools, 'core-lambda-stubs.jar')
        self.aapt2 = os.path.join(build_tools, 'aapt2' + exe)
        self.zipalign = os.path.join(build_tools, 'zipalign' + exe)
        self.d8 = os.path.join(build_tools, 'd8' + script)
        self.apksigner = os.path.join(build_tools, 'apksigner' + script)

        self.javac = self.jdk_tool('javac')
        self.keytool = self.jdk_tool('keytool')

        self.strip = None
        if args.strip:
            ndk = (args.ndk or os.environ.get('ANDROID_NDK_HOME') or os.environ.get('ANDROID_NDK_ROOT')
                   or os.environ.get('ANDROID_NDK')
                   or newest(os.path.join(sdk, 'ndk', '*'), 'Pkg.Revision', 'source.properties'))
            found = glob.glob(os.path.join(ndk, 'toolchains/llvm/prebuilt/*/bin/llvm-strip' + exe)) if ndk else []
            if not found:
                fail('--strip needs the NDK: pass --ndk or set ANDROID_NDK_HOME')
            self.strip = found[0]

    @staticmethod
    def jdk_tool(name):
        home = os.environ.get('JAVA_HOME')
        path = (shutil.which(name, path=os.path.join(home, 'bin')) if home else None) or shutil.which(name)
        if not path:
            fail('%s not found: install a JDK, or set JAVA_HOME' % name)
        return path


# Steps

def compile_java(tools, sdl_java, work):
    sdl = os.path.join(sdl_java, 'org', 'libsdl', 'app')
    if not os.path.exists(os.path.join(sdl, 'SDLActivity.java')):
        fail('no SDLActivity.java in %s' % sdl)
    sources = sorted(glob.glob(os.path.join(APP, 'src', '**', '*.java'), recursive=True))
    # SDL is built without hidapi: app/src has a stand-in for HIDDeviceManager
    sources += [path for path in sorted(glob.glob(os.path.join(sdl, '*.java')))
                if not os.path.basename(path).startswith('HIDDevice')]
    say('javac: %d files' % len(sources))
    classes = os.path.join(work, 'classes')
    os.mkdir(classes)
    # android.jar as the boot class path, and not --release 8: only what exists on Android compiles.
    # What it lacks is the compiler's own support for lambdas, which SDL uses and d8 rewrites.
    run([tools.javac, '-encoding', 'UTF-8', '-source', '8', '-target', '8',
         '-bootclasspath', tools.android_jar + os.pathsep + tools.lambda_stubs, '-classpath', classes,
         '-implicit:none', '-proc:none', '-Xlint:-options', '-d', classes] + sources)

    say('d8')
    jar = os.path.join(work, 'classes.jar')
    with zipfile.ZipFile(jar, 'w') as archive:
        for path in sorted(glob.glob(os.path.join(classes, '**', '*.class'), recursive=True)):
            archive.write(path, os.path.relpath(path, classes))
    run([tools.d8, '--release', '--min-api', MIN_SDK, '--lib', tools.android_jar, '--output', work, jar])
    return os.path.join(work, 'classes.dex')


def link_resources(tools, args, work):
    say('aapt2')
    resources = os.path.join(work, 'res')
    shutil.copytree(os.path.join(APP, 'res'), resources)
    mipmap = os.path.join(resources, 'mipmap-xxxhdpi')
    os.mkdir(mipmap)
    shutil.copyfile(args.icon, os.path.join(mipmap, 'ic_launcher.png'))

    with open(os.path.join(APP, 'AndroidManifest.xml'), encoding='utf-8') as file:
        template = string.Template(re.sub(r'<!--.*?-->', '', file.read(), flags=re.S))
    # aapt2 reads a leading @ or ? as a reference, and unescapes backslashes and quotes
    label = re.sub(r'''(^[@?]|[\\'"])''', r'\\\1', args.label)
    manifest = os.path.join(work, 'AndroidManifest.xml')
    with open(manifest, 'w', encoding='utf-8') as file:
        file.write(template.substitute(
            APP_ID=args.app_id,
            VERSION_CODE=args.version_code,
            VERSION_NAME=escape(args.version_name, {'"': '&quot;'}),
            LABEL=escape(label, {'"': '&quot;'}),
            DEBUGGABLE='true' if args.debuggable else 'false'))

    compiled = os.path.join(work, 'resources.zip')
    run([tools.aapt2, 'compile', '--dir', resources, '-o', compiled])
    apk = os.path.join(work, 'base.apk')
    run([tools.aapt2, 'link', '--manifest', manifest, '-I', tools.android_jar, '-o', apk, compiled])
    return apk


def zip_info(name, compression=zipfile.ZIP_STORED):
    info = zipfile.ZipInfo(name, (1980, 1, 1, 0, 0, 0))
    info.compress_type = compression
    info.create_system = 3
    info.external_attr = (0o40755 << 16 | 0x10) if name.endswith('/') else 0o100644 << 16
    return info


def add_file(archive, name, path, compression=zipfile.ZIP_STORED):
    info = zip_info(name, compression)
    info.file_size = os.path.getsize(path)
    with open(path, 'rb') as source, archive.open(info, 'w') as target:
        shutil.copyfileobj(source, target, COPY_SIZE)


class Excluder:
    """Tells what to leave out: a pattern matches a whole relative path or any one of its parts, in any case."""

    def __init__(self, patterns):
        self.patterns = [pattern.replace('\\', '/').strip('/').lower() for pattern in patterns]

    def __call__(self, name):
        name = name.strip('/').lower()
        return any(fnmatch.fnmatchcase(part, pattern)
                   for pattern in self.patterns for part in [name] + name.split('/'))


def folder_entries(root, excluded):
    """Every file of a folder as (name, size, open function), and its empty folders as (name + '/', 0, None)."""
    entries = []

    def stop(error):
        raise error

    for folder, subfolders, files in os.walk(root, onerror=stop):
        prefix = os.path.relpath(folder, root).replace(os.sep, '/') + '/'
        prefix = '' if prefix == './' else prefix
        kept = []
        for name in subfolders:
            if excluded(prefix + name):
                continue
            if os.path.islink(os.path.join(folder, name)):
                fail('%s%s is a link to a folder: copy the folder instead, or exclude it' % (prefix, name))
            kept.append(name)
        subfolders[:] = kept
        files = [name for name in files if not excluded(prefix + name)]
        if prefix and not files and not kept:
            entries.append((prefix, 0, None))
        for name in files:
            path = os.path.join(folder, name)
            entries.append((prefix + name, os.path.getsize(path), lambda path=path: open(path, 'rb')))
    return entries


def archive_entries(archive, excluded):
    return [(info.filename, info.file_size, None if info.is_dir() else lambda info=info: archive.open(info))
            for info in archive.infolist() if not excluded(info.filename)]


def write_zip(path, entries, digest, first=()):
    """Write entries (see folder_entries) to a zip file, uncompressed, after the (name, text) pairs of first."""
    with zipfile.ZipFile(path, 'w') as target_zip:
        for name, text in first:
            target_zip.writestr(zip_info(name), text.encode('utf-8'))
        for name, file_size, open_source in entries:
            digest.update(struct.pack('<Q', len(name.encode('utf-8'))) + name.encode('utf-8'))
            digest.update(struct.pack('<Q', file_size))
            info = zip_info(name)
            if open_source is None:
                target_zip.writestr(info, b'')
                continue
            info.file_size = file_size
            written = 0
            with open_source() as source, target_zip.open(info, 'w') as target:
                while True:
                    block = source.read(COPY_SIZE)
                    if not block:
                        break
                    digest.update(block)
                    target.write(block)
                    written += len(block)
            if written != file_size:
                fail('%s changed while it was read' % name)


def write_pack(args, entries, work):
    """Move the folders of --pack-folders out of the game, to a zip file that the player downloads next to the APK
    (GamePack.java). Return the entries that stay in the game, and the assets that describe the pack."""
    with open(args.pack_folders, encoding='utf-8') as file:
        folders = {line.strip().strip('/') for line in file if line.strip()}
    content = {}
    kept = []
    for entry in entries:
        parts = entry[0].split('/')
        folder = next((path for path in ('/'.join(parts[:i]) for i in range(1, len(parts))) if path in folders), None)
        if folder is None:
            kept.append(entry)
        else:
            content.setdefault(folder, []).append(entry)
    if folders - set(content):
        fail('--pack-folders: no file in %s' % ', '.join(sorted(folders - set(content))[:5]))
    if not content:
        return kept, {}

    # One digest per folder: the app knows which ones a pack that is already on the phone still has right
    lines = []
    for folder in sorted(content):
        digest = hashlib.sha256()
        for name, file_size, open_source in content[folder]:
            digest.update(struct.pack('<Q', len(name.encode('utf-8'))) + name.encode('utf-8'))
            digest.update(struct.pack('<Q', file_size))
            if open_source:
                with open_source() as source:
                    for block in iter(lambda: source.read(COPY_SIZE), b''):
                        digest.update(block)
        lines.append('%s %s\n' % (digest.hexdigest()[:16], folder))
    listing = ''.join(lines)
    packed = [entry for folder in sorted(content) for entry in content[folder]]
    size = sum(entry[1] for entry in packed)
    name = '%s-%s.zip' % (args.pack_name, hashlib.sha256(listing.encode('utf-8')).hexdigest()[:8])
    say('pack: %d folders, %d files, %.1f MB' % (len(content), len(packed), size / 1e6))
    if len(packed) > ZIP_MAX_ENTRIES or size > ZIP_MAX_SIZE * 0.98:
        fail('the pack is too large (2 GB, %d files)' % ZIP_MAX_ENTRIES)
    path = os.path.join(os.path.dirname(os.path.abspath(args.out)), name)
    write_zip(path + '.tmp', packed, hashlib.sha256(), [('pack.list', listing)])
    if os.path.getsize(path + '.tmp') > ZIP_MAX_SIZE:
        fail('the pack is larger than 2 GB')
    os.replace(path + '.tmp', path)
    say('%s: %.1f MB' % (path, os.path.getsize(path) / 1e6))

    assets = {}
    for asset, text in (('pack.list', listing), ('pack.name', name + '\n'), ('pack.size', '%d\n' % os.path.getsize(path))):
        assets['assets/' + asset] = os.path.join(work, asset)
        with open(assets['assets/' + asset], 'w', encoding='utf-8') as file:
            file.write(text)
    return kept, assets


def pack_game(args, work):
    """Write the assets game.zip, game.version and game.size. Return their paths by name."""
    excluded = Excluder(DEFAULT_EXCLUDES + args.game_exclude)
    archive = None
    if args.game:
        entries = folder_entries(args.game, excluded)
    else:
        archive = zipfile.ZipFile(args.game_zip)
        entries = archive_entries(archive, excluded)
    entries.sort(key=lambda entry: entry[0].encode('utf-8'))
    if not any(name in ('mkxp.json', 'Game.ini') for name, _, _ in entries):
        fail('%s has neither mkxp.json nor Game.ini at its top' % (args.game or args.game_zip))
    entries, pack_assets = write_pack(args, entries, work) if args.pack_folders else (entries, {})
    if len(entries) > ZIP_MAX_ENTRIES:
        fail('the game has %d files, more than %d' % (len(entries), ZIP_MAX_ENTRIES))
    size = sum(entry[1] for entry in entries)
    say('game: %d files, %.1f MB' % (sum(1 for entry in entries if entry[2]), size / 1e6))
    if size > ZIP_MAX_SIZE * 0.95:
        fail('the game is too large for an APK (2 GB)')

    digest = hashlib.sha256()
    game_zip = os.path.join(work, 'game.zip')
    write_zip(game_zip, entries, digest)
    if archive:
        archive.close()

    version = digest.hexdigest()[:16]
    say('game version %s' % version)
    assets = {'assets/game.zip': game_zip}
    for name, content in (('game.version', version), ('game.size', str(size))):
        path = os.path.join(work, name)
        with open(path, 'w', encoding='ascii') as file:
            file.write(content + '\n')
        assets['assets/' + name] = path
    assets.update(pack_assets)
    return assets


def native_library(tools, abi, path, work):
    with open(path, 'rb') as file:
        header = file.read(20)
    if header[:4] != b'\x7fELF' or struct.unpack('<H', header[18:20])[0] != ELF_MACHINES[abi]:
        fail('%s is not a library for %s' % (path, abi))
    if not tools.strip:
        return path
    stripped = os.path.join(work, 'libmain-%s.so' % abi)
    run([tools.strip, '--strip-unneeded', '-o', stripped, path])
    return stripped


def debug_keystore(tools):
    path = os.path.join(os.path.expanduser('~'), '.android', 'debug.keystore')
    if not os.path.exists(path):
        say('creating the debug key %s' % path)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        run([tools.keytool, '-genkeypair', '-keystore', path, '-storetype', 'PKCS12', '-storepass', 'android',
             '-keypass', 'android', '-alias', 'androiddebugkey', '-keyalg', 'RSA', '-keysize', '2048',
             '-validity', '10950', '-dname', 'CN=Android Debug,O=Android,C=US'])
    return path


def parse_arguments():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--lib', action='append', required=True, metavar='ABI=FILE',
                        help='the engine (libmain.so) for an ABI; can be repeated')
    parser.add_argument('--out', required=True, metavar='FILE', help='the APK to write')
    parser.add_argument('--app-id', default='org.mkxpz.player', help='application id (default: %(default)s)')
    parser.add_argument('--label', default='mkxp-z', help='name shown under the icon (default: %(default)s)')
    parser.add_argument('--version-name', default='1.0')
    parser.add_argument('--version-code', type=int, default=1, help='must not decrease from one update to the next')
    parser.add_argument('--icon', default=os.path.join(REPOSITORY, 'assets', 'icon.png'), metavar='PNG')
    game = parser.add_mutually_exclusive_group()
    game.add_argument('--game', metavar='DIR', help='game folder to put in the APK')
    game.add_argument('--game-zip', metavar='ZIP', help='the same, already in a zip file')
    parser.add_argument('--game-exclude', action='append', default=[], metavar='PATTERN',
                        help='file or folder to leave out of the game, as well as ' + ' '.join(DEFAULT_EXCLUDES))
    parser.add_argument('--pack-folders', metavar='FILE',
                        help='list of folders of the game, one per line, to leave out of the APK and put in a second '
                             'file that the player downloads: <pack name>-<digest>.zip, next to the APK')
    parser.add_argument('--pack-name', default='game-pack', help='start of the name of this file (default: %(default)s)')
    parser.add_argument('--debuggable', action='store_true',
                        help='allow a debugger, adb run-as, and the "env" and "args" extras')
    parser.add_argument('--strip', action='store_true', help='remove the symbols of the libraries (on a copy)')
    parser.add_argument('--keystore', metavar='FILE',
                        help='signing key; needed with a game, whose saves are lost if the key changes')
    parser.add_argument('--allow-debug-key', action='store_true',
                        help='sign an APK that has a game with ~/.android/debug.keystore, as an APK without a game is')
    parser.add_argument('--ks-pass', metavar='pass:X|env:X|file:X', help='password of the keystore')
    parser.add_argument('--key-alias')
    parser.add_argument('--sdk', metavar='DIR', help='Android SDK (default: $ANDROID_HOME)')
    parser.add_argument('--ndk', metavar='DIR', help='Android NDK, for --strip (default: $ANDROID_NDK_HOME)')
    parser.add_argument('--sdl-java', metavar='DIR', help="SDL's Java sources (default: those of subprojects/SDL2-*)")
    args = parser.parse_args()

    libraries = {}
    for value in args.lib:
        abi, _, path = value.partition('=')
        if abi not in ELF_MACHINES:
            parser.error('--lib: unknown ABI "%s" (known: %s)' % (abi, ', '.join(ELF_MACHINES)))
        if abi in libraries:
            parser.error('--lib: %s given twice' % abi)
        libraries[abi] = path
    args.lib = libraries
    if not re.fullmatch(r'[A-Za-z]\w*(\.[A-Za-z]\w*)+', args.app_id, re.A):
        parser.error('--app-id: "%s" is not a valid application id' % args.app_id)
    if args.keystore and not args.ks_pass:
        parser.error('--keystore needs --ks-pass')
    if not args.keystore and (args.ks_pass or args.key_alias):
        parser.error('--ks-pass and --key-alias need --keystore')
    if (args.game or args.game_zip) and not args.keystore and not args.allow_debug_key:
        parser.error('an APK with a game needs --keystore: Android only updates an app with an APK signed by the '
                     'same key, and uninstalling it deletes the saves (--allow-debug-key for a throwaway build)')
    if args.pack_folders and not (args.game or args.game_zip):
        parser.error('--pack-folders needs a game')
    if not re.fullmatch(r'[\w.-]+', args.pack_name, re.A):
        parser.error('--pack-name: letters, digits, ".", "_" and "-" only')
    if not args.sdl_java:
        found = sorted(glob.glob(os.path.join(REPOSITORY, 'subprojects', 'SDL2-*', 'android-project', 'app', 'src', 'main', 'java')))
        if len(found) != 1:
            parser.error("found %d copies of SDL's Java sources in subprojects/: run meson setup first, or pass --sdl-java" % len(found))
        args.sdl_java = found[0]
    for path in [args.icon, args.keystore, args.game_zip, args.pack_folders] + list(libraries.values()):
        if path and not os.path.isfile(path):
            fail('no file %s' % path)
    if args.game and not os.path.isdir(args.game):
        fail('no folder %s' % args.game)
    return args


def main():
    args = parse_arguments()
    tools = Tools(args)
    output = os.path.abspath(args.out)
    os.makedirs(os.path.dirname(output), exist_ok=True)

    # Next to the output: an APK with a game can be too large for /tmp
    with tempfile.TemporaryDirectory(prefix='.build-apk-', dir=os.path.dirname(output)) as work:
        dex = compile_java(tools, args.sdl_java, work)
        apk = link_resources(tools, args, work)
        assets = pack_game(args, work) if args.game or args.game_zip else {}

        say('packing')
        with zipfile.ZipFile(apk, 'a') as archive:
            add_file(archive, 'classes.dex', dex, zipfile.ZIP_DEFLATED)
            for abi, path in args.lib.items():
                add_file(archive, 'lib/%s/libmain.so' % abi, native_library(tools, abi, path, work))
            for name, path in assets.items():
                add_file(archive, name, path)
        for path in assets.values():
            os.remove(path)
        if os.path.getsize(apk) > ZIP_MAX_SIZE:
            fail('the APK is larger than 2 GB')

        say('zipalign and apksigner')
        aligned = os.path.join(work, 'aligned.apk')
        run([tools.zipalign, '-P', '16', '-f', '4', apk, aligned])
        os.remove(apk)
        if args.keystore:
            key = ['--ks', args.keystore, '--ks-pass', args.ks_pass]
            if args.key_alias:
                key += ['--ks-key-alias', args.key_alias]
        else:
            key = ['--ks', debug_keystore(tools), '--ks-pass', 'pass:android']
        signed = os.path.join(work, 'signed.apk')
        run([tools.apksigner, 'sign'] + key + ['--v1-signing-enabled', 'false', '--v4-signing-enabled', 'false',
                                                 '--out', signed, aligned])
        os.replace(signed, output)
    say('%s: %.1f MB' % (output, os.path.getsize(output) / 1e6))
    # Two builds that must update each other show the same digest here
    for line in run([tools.apksigner, 'verify', '--print-certs', output]).splitlines():
        if 'certificate SHA-256 digest' in line:
            say('signed by ' + line.split(':', 1)[1].strip())


if __name__ == '__main__':
    main()
