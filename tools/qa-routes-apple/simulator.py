"""Run the offline iPhone host on a disposable GitHub runner simulator."""
import json
import os
from pathlib import Path
import re
import shutil
import subprocess


qa = Path(__file__).resolve().parent
root = qa.parents[1]
work = Path(os.environ['RUNNER_TEMP']) / 'routes-7009'
project = work / 'RouteHost.xcodeproj'
result = work / 'Routes.xcresult'


def prepare():
    host = work / 'Host'
    source = root / 'ios/CardBal'
    schemes = project / 'xcshareddata/xcschemes'
    work.mkdir()
    schemes.mkdir(parents=True)
    (work / 'Tests').mkdir()
    (host / 'en.lproj').mkdir(parents=True)
    shutil.copyfile(qa / 'project.pbxproj.in', project / 'project.pbxproj')
    shutil.copyfile(qa / 'RouteHost.xcscheme.in', schemes / 'RouteHost.xcscheme')
    shutil.copy(qa / 'RouteUITests.swift', work / 'Tests')
    shutil.copy(qa / 'Host.swift', host)
    # No app entry point, startup services, packages, entitlements or build phases
    # from the shipping project. The views, models and decoders are unmodified.
    for path in source.rglob('*.swift'):
        if path.name not in ('CardBalApp.swift', 'AirCrashReports.swift'):
            shutil.copy(path, host)
    detail = (host / 'NFCUtils.swift').read_text()
    assert 'if busRoute == nil {\n                            LabeledContent("Terminal City"' in detail
    assert 'DetailRawRow(title: "Terminal City", value: details.cityDisplay, hex: details.cityID' in detail
    resources = source / 'Resources'
    shutil.copy(resources / 'en.lproj/Localizable.strings', host / 'en.lproj')
    for name in ('TUnionCityCodes.json', 'TUnionLineStations.json'):
        shutil.copy(resources / name, host)
    shutil.copy(resources / 'cardbal_transit.sqlite', work)
    shutil.copy(root / 'data/stations/routes/raw/tunion_bus_routes.tsv', work)


def simctl(*args, timeout=45):
    return subprocess.check_output(['xcrun', 'simctl', *args], timeout=timeout, text=True).strip()


def create_phone():
    available = json.loads(simctl('list', '-j'))
    runtimes = [r for r in available['runtimes'] if r['isAvailable'] and '.iOS-' in r['identifier']]
    for runtime in sorted(runtimes, key=lambda r: tuple(map(int, r['version'].split('.'))), reverse=True):
        if int(runtime['version'].split('.')[0]) < 18:
            continue
        types = runtime.get('supportedDeviceTypes') or available['devicetypes']
        choices = {d['name']: d['identifier'] for d in types if d['name'].startswith('iPhone ')
                   and not re.search('Duo|Max|Plus|Fold|mini|SE', d['name'])}
        preferred = ['iPhone 16e', 'iPhone 17e', 'iPhone 16', 'iPhone 15', 'iPhone 17', 'iPhone 18']
        for name in dict.fromkeys(preferred + list(choices)):
            if name in choices:
                print(f"Creating {name}, {runtime['name']}", flush=True)
                try:
                    return simctl('create', 'Route history', choices[name], runtime['identifier'])
                except subprocess.CalledProcessError:
                    continue
    raise SystemExit('An installed iOS 18+ runtime and compatible iPhone are required')


def export_screenshots():
    # Keep diagnostics, automatic captures and raw results outside the upload.
    attachments = work / 'attachments'
    subprocess.run(['xcrun', 'xcresulttool', 'export', 'attachments', '--path', result,
                    '--output-path', attachments], check=True, timeout=60)
    output = work / 'screenshots'
    output.mkdir()
    expected = {'01-history', '02-compact', '03-trip', '04-payment', '05-linked'}
    for test in json.loads((attachments / 'manifest.json').read_text()):
        for item in test['attachments']:
            name = item.get('suggestedHumanReadableName', '')
            match = re.match(r'routeQA-([0-9]{2}-[a-z]+)(?=[._ ]|$)', name)
            if not match or match[1] not in expected:
                continue
            data = (attachments / Path(item['exportedFileName']).name).read_bytes()
            if not data.startswith(b'\x89PNG\r\n\x1a\n'):
                raise SystemExit('Expected a PNG screenshot')
            (output / f'iphone-{match[1]}.png').write_bytes(data)
            expected.remove(match[1])
    if expected:
        raise SystemExit(f'Missing iPhone screenshots: {sorted(expected)}')


prepare()
phone = create_phone()
try:
    simctl('bootstatus', phone, '-b', timeout=180)
    subprocess.run([
        'xcodebuild', '-quiet', 'test', '-sdk', 'iphonesimulator', '-project', project, '-scheme', 'RouteHost',
        '-destination', f'platform=iOS Simulator,id={phone}', '-derivedDataPath', work / 'Derived',
        '-resultBundlePath', result, '-parallel-testing-enabled', 'NO', '-collect-test-diagnostics', 'never',
        '-testLanguage', 'en', '-testRegion', 'US', '-only-testing:RouteUITests/RouteUITests',
        'CODE_SIGNING_ALLOWED=NO', 'CODE_SIGNING_REQUIRED=NO',
    ], check=True, timeout=1200)
finally:
    for action in ('shutdown', 'delete'):
        subprocess.run(['xcrun', 'simctl', action, phone], timeout=30)
export_screenshots()
