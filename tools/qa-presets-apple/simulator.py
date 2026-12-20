"""One disposable simulator at a time; reuse DerivedData, never app state."""
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys


work = Path(os.environ['RUNNER_TEMP']) / 'presets-7009'
family = sys.argv[1]
phone = family == 'iPhone'
result = work / f'{family}.xcresult'


def simctl(*args, timeout=45):
    return subprocess.check_output(['xcrun', 'simctl', *args], timeout=timeout, text=True).strip()


def create():
    available = json.loads(simctl('list', '-j'))
    runtimes = [r for r in available['runtimes'] if r['isAvailable'] and '.iOS-' in r['identifier']]
    preferred = (['iPhone 16e', 'iPhone 17e', 'iPhone 16', 'iPhone 15', 'iPhone 17', 'iPhone 18']
                 if phone else ['iPad (A16)', 'iPad Air 11-inch (M3)', 'iPad Air 11-inch (M4)'])
    for runtime in sorted(runtimes, key=lambda r: tuple(map(int, r['version'].split('.'))), reverse=True):
        if int(runtime['version'].split('.')[0]) < 18:
            continue
        types = runtime.get('supportedDeviceTypes') or available['devicetypes']
        choices = {d['name']: d['identifier'] for d in types if d['name'].startswith(family)
                   and not re.search('Duo|Max|Plus|Fold', d['name'])}
        for name in dict.fromkeys(preferred + list(choices)):
            if name not in choices:
                continue
            print(f"Creating {name}, {runtime['name']}", flush=True)
            try:
                return simctl('create', f'Preset QA {name}', choices[name], runtime['identifier'])
            except subprocess.CalledProcessError:
                continue  # Some installed device profiles need a newer runtime.
    raise SystemExit(f'No compatible {family} device type / runtime pair')


def screenshots():
    # Don't upload the result bundle, XCTest's diagnostics or automatic captures.
    out = work / f'{family}-attachments'
    subprocess.run(['xcrun', 'xcresulttool', 'export', 'attachments', '--path', result,
                    '--output-path', out], check=True, timeout=60)
    expected = {'01-open', '02-filtered'}
    if phone:
        expected.update({'03-gallery', '04-retained', '05-cleared', '06-empty', '07-selected', '08-reopened',
                         '09-octopus', '10-japanese'})
    for test in json.loads((out / 'manifest.json').read_text()):
        for file in test['attachments']:
            match = re.match(r'presetQA-([0-9]{2}-[a-z]+)', file.get('suggestedHumanReadableName', ''))
            if not match or match[1] not in expected | {'99-failure'}:
                continue
            data = (out / Path(file['exportedFileName']).name).read_bytes()
            if not data.startswith(b'\x89PNG\r\n\x1a\n'):
                raise SystemExit(f'Expected PNG: {match[1]}')
            (work / 'screenshots' / f'{family}-{match[1]}.png').write_bytes(data)
            expected.discard(match[1])
    if expected:
        raise SystemExit(f'{family}: missing screenshots {sorted(expected)}')


free = shutil.disk_usage(work).free // 1024**3
print(f'Free disk before {family}: {free} GiB', flush=True)
if free < 5:
    raise SystemExit('Not enough disk for DerivedData and a fresh simulator')

udid = create()
try:
    simctl('bootstatus', udid, '-b', timeout=150)
    tests = ['testCompact', 'testAdultDesignTitles', 'testNarrowJapanesePicker'] if phone else ['testTablet']
    run = subprocess.run([
        'xcodebuild', '-quiet', 'test', '-sdk', 'iphonesimulator', '-project', work / 'PresetHost.xcodeproj',
        '-scheme', 'PresetHost', '-destination', f'platform=iOS Simulator,id={udid}',
        '-derivedDataPath', work / 'Derived', '-resultBundlePath', result,
        '-parallel-testing-enabled', 'NO', '-collect-test-diagnostics', 'never',
        '-testLanguage', 'en', '-testRegion', 'US', *[f'-only-testing:PresetUITests/PresetUITests/{test}' for test in tests],
        'CODE_SIGNING_ALLOWED=NO', 'CODE_SIGNING_REQUIRED=NO',
    ], timeout=1080)
finally:
    try:
        if (result / 'Info.plist').is_file():
            screenshots()
    finally:
        for action in ('shutdown', 'delete'):
            try:
                subprocess.run(['xcrun', 'simctl', action, udid], timeout=150, check=True)
            except subprocess.TimeoutExpired:
                # The request can still complete in CoreSimulator after the CLI timed out.
                devices = json.loads(simctl('list', 'devices', '-j'))['devices']
                state = next((d['state'] for group in devices.values() for d in group if d['udid'] == udid), None)
                if state is not None and (action == 'delete' or state != 'Shutdown'):
                    subprocess.run(['xcrun', 'simctl', action, udid], timeout=90, check=True)

if not result.is_dir():
    raise SystemExit('Missing XCTest result bundle')
sys.exit(run.returncode)
