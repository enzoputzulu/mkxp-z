#!/usr/bin/env python3
"""Write a Meson cross file for building mkxp-z with the Android NDK.

    python3 android/cross.py ABI [--ndk DIR] [--api N] [--ccache] > cross.txt

ABI is one of arm64-v8a, x86_64, armeabi-v7a, x86. The NDK directory defaults to
$ANDROID_NDK_HOME, then $ANDROID_NDK_ROOT, then $ANDROID_NDK.
"""
import argparse
import os
import shutil
import sys

ABIS = {
    # ABI: (clang triple, Meson cpu_family, Meson cpu)
    'arm64-v8a': ('aarch64-linux-android', 'aarch64', 'aarch64'),
    'x86_64': ('x86_64-linux-android', 'x86_64', 'x86_64'),
    'armeabi-v7a': ('armv7a-linux-androideabi', 'arm', 'armv7a'),
    'x86': ('i686-linux-android', 'x86', 'i686'),
}


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('abi', choices=sorted(ABIS))
    parser.add_argument('--ndk', default=os.environ.get('ANDROID_NDK_HOME') or os.environ.get('ANDROID_NDK_ROOT') or os.environ.get('ANDROID_NDK'))
    parser.add_argument('--api', type=int, default=26, help='minimum Android API level (default: 26, Android 8.0)')
    parser.add_argument('--ccache', action='store_true', help='run the compilers through ccache')
    args = parser.parse_args()

    if not args.ndk:
        sys.exit('cross.py: pass --ndk or set ANDROID_NDK_HOME')
    ndk = os.path.abspath(args.ndk)
    host_tag = {'linux': 'linux-x86_64', 'darwin': 'darwin-x86_64', 'win32': 'windows-x86_64'}[sys.platform]
    bin_dir = os.path.join(ndk, 'toolchains', 'llvm', 'prebuilt', host_tag, 'bin')
    triple, cpu_family, cpu = ABIS[args.abi]
    suffix = '.cmd' if sys.platform == 'win32' else ''
    cc = os.path.join(bin_dir, '%s%d-clang%s' % (triple, args.api, suffix))
    cxx = os.path.join(bin_dir, '%s%d-clang++%s' % (triple, args.api, suffix))
    if not os.path.exists(cc):
        sys.exit('cross.py: %s not found' % cc)
    prefix = ['ccache'] if args.ccache and shutil.which('ccache') else []

    def tool(name):
        return os.path.join(bin_dir, name + ('.exe' if sys.platform == 'win32' else ''))

    print('[binaries]')
    print('c = %r' % (prefix + [cc]))
    print('cpp = %r' % (prefix + [cxx]))
    print('ar = %r' % tool('llvm-ar'))
    print('ranlib = %r' % tool('llvm-ranlib'))
    print('strip = %r' % tool('llvm-strip'))
    print('nm = %r' % tool('llvm-nm'))
    print("cmake = 'cmake'")
    print("pkg-config = 'false'")
    print()
    print('[properties]')
    print('android_abi = %r' % args.abi)
    print('android_api = %d' % args.api)
    print('android_ndk = %r' % ndk)
    # Programs built for Android cannot run on the build machine, and no CMake subproject needs to run one
    print('cmake_use_exe_wrapper = false')
    print()
    # CMake subprojects: CMake's own Android support needs to know where the NDK is
    print('[cmake]')
    print('CMAKE_ANDROID_NDK = %r' % ndk)
    print('CMAKE_ANDROID_ARCH_ABI = %r' % args.abi)
    print("CMAKE_SYSTEM_VERSION = '%d'" % args.api)
    print("CMAKE_ANDROID_STL_TYPE = 'c++_static'")
    # Everything ends up in one shared library, so the static libraries built by CMake need position-independent code too
    print("CMAKE_POSITION_INDEPENDENT_CODE = 'ON'")
    # Variables that the NDK's own toolchain file would set, and that some CMake projects read
    print('ANDROID_NDK = %r' % ndk)
    print('ANDROID_ABI = %r' % args.abi)
    print("ANDROID_PLATFORM = 'android-%d'" % args.api)
    print("ANDROID_NATIVE_API_LEVEL = '%d'" % args.api)
    print()
    print('[host_machine]')
    print("system = 'android'")
    print('cpu_family = %r' % cpu_family)
    print('cpu = %r' % cpu)
    print("endian = 'little'")


if __name__ == '__main__':
    main()
