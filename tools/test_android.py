#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Build and run the test-only APK against loopback Protect on an ADB-connected Android 26+.

Requires JDK, Android platform/build-tools 35, adb, ffmpeg and openssl. No Gradle,
Kiosk Satellite package, private credentials, microphone permission or real hardware required.
"""
import argparse
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'tests/android'))
from mock_protect import Fixture


def run(*args, **kwargs):
    return subprocess.run([str(a) for a in args], check=True, **kwargs)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', help='ADB device serial (required when multiple devices are connected)')
    parser.add_argument('--build-only', action='store_true', help='Compile the standalone test APK without using a device')
    parser.add_argument('--soak', action='store_true', help='Run 15 playback cycles and record closed-process PSS/thread samples')
    options = parser.parse_args()
    sdk = Path(os.environ.get('ANDROID_HOME', os.environ.get('ANDROID_SDK_ROOT', str(Path.home() / 'android-sdk'))))
    android = sdk / 'platforms/android-35/android.jar'
    bt = sdk / 'build-tools/35.0.0'
    java = os.environ.get('JAVA_HOME')
    def jtool(name): return Path(java) / 'bin' / name if java else name
    adb = [sdk / 'platform-tools/adb'] + (['-s', options.serial] if options.serial else [])
    dest = ROOT / 'build/android-integration'
    dest.mkdir(parents=True, exist_ok=True)
    apk = dest / 'protect-integration-test.apk'
    with tempfile.TemporaryDirectory(prefix='protect-android-') as name:
        work = Path(name)
        classes, dex = work / 'classes', work / 'dex'
        classes.mkdir(); dex.mkdir()
        sources = [p for folder in ('sdk/src', 'src', 'tests/android/src') for p in sorted((ROOT / folder).rglob('*.java'))]
        run(jtool('javac'), '--release', '8', '-cp', android, '-d', classes, *sources)
        run(bt / 'd8', '--min-api', '26', '--lib', android, '--output', dex, *sorted(classes.rglob('*.class')))
        unsigned, aligned = work / 'unsigned.apk', work / 'aligned.apk'
        run(bt / 'aapt2', 'link', '-I', android, '--manifest', ROOT / 'tests/android/AndroidManifest.xml', '-o', unsigned)
        with zipfile.ZipFile(unsigned, 'a', zipfile.ZIP_DEFLATED) as archive:
            for path in sorted(dex.glob('classes*.dex')):
                archive.write(path, path.name)
        run(bt / 'zipalign', '-f', '4', unsigned, aligned)
        store = work / 'debug-test-only.jks'
        run(jtool('keytool'), '-genkeypair', '-keystore', store, '-storepass', 'test-only', '-keypass', 'test-only',
            '-alias', 'test', '-keyalg', 'RSA', '-keysize', '2048', '-validity', '2', '-dname', 'CN=Protect test only', '-noprompt')
        run(bt / 'apksigner', 'sign', '--ks', store, '--ks-pass', 'pass:test-only', '--key-pass', 'pass:test-only', '--out', apk, aligned)
        run(bt / 'apksigner', 'verify', apk)
        print(f'Test APK: {apk}', flush=True)
        if options.build_only:
            return
        run(*adb, 'get-state', timeout=15)
        # Distinct package; never uninstall or replace the production Kiosk app.
        package = 'net.protectsatellite.test'
        # Do not silently uninstall an existing test package on a developer's device.
        existing = run(*adb, 'shell', 'pm', 'list', 'packages', package, stdout=subprocess.PIPE, text=True, timeout=15).stdout
        if 'package:' in existing:
            raise SystemExit(f'{package} already exists; uninstall the previous TEST APK explicitly and rerun.')
        run(*adb, 'install', apk, timeout=90)
        forwards = []
        try:
            with Fixture(work) as fixture:
                for port in (fixture.api_port, fixture.rtsp_port, fixture.control_port):
                    # No destination may override an existing adb reverse mapping.
                    mapping = f'tcp:{port}'
                    run(*adb, 'reverse', '--no-rebind', mapping, mapping, timeout=15)
                    forwards.append(mapping)
                process = subprocess.run([str(a) for a in (*adb, 'shell', 'am', 'instrument', '-w', '-r', '-e', 'apiPort', fixture.api_port,
                    '-e', 'controlPort', fixture.control_port, '-e', 'pin', fixture.pin,
                    '-e', 'streamPort', fixture.rtsp_port, '-e', 'streamPin', fixture.stream_pin,
                    *(['-e', 'soak', 'true'] if options.soak else []),
                    f'{package}/net.protectsatellite.AndroidIntegrationTest')], stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                    text=True, timeout=360 if options.soak else 240)
                print(process.stdout, flush=True)
                (dest / 'instrumentation.log').write_text(process.stdout)
                # am instrument can return exit 0 even if the test fails; require explicit success and code -1.
                if process.returncode or 'PASS_ANDROID_INTEGRATION:' not in process.stdout or 'INSTRUMENTATION_CODE: -1' not in process.stdout or 'FAIL_ANDROID_INTEGRATION' in process.stdout:
                    raise SystemExit('Android integration test did not pass')
                if options.soak and process.stdout.count('SOAK_SAMPLE ') != 13:
                    raise SystemExit('Incomplete soak diagnostics (expected baseline plus 12 samples)')
                if fixture.errors or fixture.talk_requests:
                    raise SystemExit(f'Unexpected mock server errors/talkback: {fixture.errors}; requests={fixture.talk_requests}')
                print(f'PASS: fixture recorded {fixture.state()} (plays, active, talk requests, API requests)', flush=True)
        finally:
            for mapping in forwards:
                subprocess.run([*map(str, adb), 'reverse', '--remove', mapping], check=False, timeout=15)
            subprocess.run([*map(str, adb), 'uninstall', package], check=False, timeout=30)


if __name__ == '__main__':
    main()
