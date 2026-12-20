"""Make a throwaway simulator project, without packages or app startup services."""
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess


qa = Path(__file__).resolve().parent
root = qa.parents[1]
source = root / 'ios/CardBal'
work = Path(os.environ['RUNNER_TEMP']) / 'presets-7009'
host = work / 'Host'
project = work / 'PresetHost.xcodeproj'
schemes = project / 'xcshareddata/xcschemes'
work.mkdir()
host.mkdir()
(work / 'screenshots').mkdir()
(work / 'Tests').mkdir()
schemes.mkdir(parents=True)
shutil.copyfile(qa / 'project.pbxproj.in', project / 'project.pbxproj')
shutil.copyfile(qa / 'PresetHost.xcscheme.in', schemes / 'PresetHost.xcscheme')
shutil.copyfile(qa / 'PresetUITests.swift', work / 'Tests/PresetUITests.swift')

# The host lives in the same file as the private sheet; the picker, its search,
# the wallet, its DEBUG simulator sample path and the image loader stay intact.
for path in source.rglob('*.swift'):
    if path.name in ('CardBalApp.swift', 'AirCrashReports.swift'):
        continue
    text = path.read_text()
    if path.name == 'SavedCardDetailView.swift':
        text += '\n' + (qa / 'Host.swift').read_text()
    if path.name == 'RemoteCardFaceCatalog.swift':
        # Opening the real sheet always forces a refresh. Give even that code
        # path zero network destinations, not a URL that might be reachable.
        text, count = re.subn(r'    static let baseURLs = \[\n.*?\n    \]',
                              '    static let baseURLs: [URL] = []', text, flags=re.S)
        if count != 1:
            raise SystemExit('Unable to isolate the catalog from network access')
    (host / path.name).write_text(text)

shutil.copytree(source / 'Assets.xcassets', host / 'Assets.xcassets',
                ignore=shutil.ignore_patterns('AppIcon.icon'))
for language in ('en', 'ja'):
    strings = Path(f'{language}.lproj/Localizable.strings')
    (host / strings).parent.mkdir()
    shutil.copyfile(source / 'Resources' / strings, host / strings)

# Invented, initially color-only, with no payload, identifier, trips or money.
blue = {'red': 0.19, 'green': 0.38, 'blue': 0.73}
card = dict(id='fixture', cardFamily='Suica', isUsingImage=False, color=blue,
            markerColor=blue, markerOuterColor=blue, markerShape='circle', design='classic',
            imageFaceEnhancer='none', autoImageTextColors=False, technology='',
            identifierLabel='', rawIdentifierValue='', identifierValue='', scannedAt=0,
            rawTransactions=[], rawTransitHistory=[], resultFields=[])
(host / 'Synthetic.json').write_text(json.dumps(dict(version=1, cards=[card], faceAssets={})))

# Leave EZL unpublished to exercise the bundle-only path alongside cached tiles.
# Use the bundled and lettered Suica design variants from this repo.
cards = []
for family, title in [('jp/pasmo', 'PASMO'), ('jp/suica', 'Suica'),
                      ('jp/icoca', 'ICOCA'), ('kr/tmoney', 'T-money')]:
    asset = family.split('/')[1]
    variants = [('default', source / f'Assets.xcassets/{asset}.imageset/{asset}.png')]
    if asset == 'suica':
        variants.append(('text', root / 'design/cards/jp-ic/suica.png'))
    designs = []
    for design_id, png in variants:
        token = f"remote.{family.replace('/', '.')}.{design_id}.png"
        data = png.read_bytes()
        (host / token).write_bytes(data)
        design = dict(id=design_id, file=token, sha256=hashlib.sha256(data).hexdigest(), bytes=len(data))
        if design_id == 'default':
            design['bundledAsset'] = asset
        else:
            design['name'] = {'en': 'With text: Suica'}
        designs.append(design)
    cards.append(dict(id=family, name={'en': title}, match={'families': [title.lower()]}, designs=designs))

# Only the CI host downloads these two public assets, pinned to the published
# manifest. The simulator uses the same offline cache as for the bundled PNGs.
revision = '541529fae988b4394169b0ba4b1ff6f4c30c97ae'
adult = []
for variant, title, size, digest in [
    ('default', 'Standard Adult', 8287, '15f95656c513f37846882c380672fe5d958bb5d745d6f099623751d82fa2a89f'),
    ('text', 'With text: Standard Adult', 10629, '833c32a11b9defcf62602487525139f96ea1e057f0aad2458d49f4f8b7a6e047'),
]:
    path = f'faces/hk/octopus/{variant}.png'
    url = f'https://raw.githubusercontent.com/iebb/card-faces/{revision}/{path}'
    data = subprocess.check_output(['curl', '-q', '-fsS', '--retry', '2', '--max-time', '20', url], timeout=75)
    if len(data) != size or hashlib.sha256(data).hexdigest() != digest:
        raise SystemExit(f'Published PNG mismatch: {path}')
    (host / f'remote.hk.octopus.{variant}.png').write_bytes(data)
    adult.append(dict(id=variant, name={'en': title}, file=path, sha256=digest, bytes=size))
cards.append(dict(id='hk/octopus', name={'en': 'Octopus'}, city={'en': 'Hong Kong'},
                  match={'families': ['octopus']}, designs=adult))
(host / 'manifest.json').write_text(json.dumps(dict(schemaVersion=2, cards=cards)))

runtimes = json.loads(subprocess.check_output(['xcrun', 'simctl', 'list', 'runtimes', '-j']))['runtimes']
if not any(r['isAvailable'] and '.iOS-' in r['identifier'] and int(r['version'].split('.')[0]) >= 18
           for r in runtimes):
    if shutil.disk_usage(work).free < 20 * 1024**3:
        raise SystemExit('No installed iOS runtime and insufficient space to download one')
    subprocess.run(['xcodebuild', '-downloadPlatform', 'iOS'], check=True, timeout=600)
