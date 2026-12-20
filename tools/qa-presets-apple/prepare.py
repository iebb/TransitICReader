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
(host / 'en.lproj').mkdir()
shutil.copyfile(source / 'Resources/en.lproj/Localizable.strings', host / 'en.lproj/Localizable.strings')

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
# Neither setup nor the simulator fetches any images.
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
(host / 'manifest.json').write_text(json.dumps(dict(schemaVersion=2, cards=cards)))

runtimes = json.loads(subprocess.check_output(['xcrun', 'simctl', 'list', 'runtimes', '-j']))['runtimes']
if not any(r['isAvailable'] and '.iOS-' in r['identifier'] and int(r['version'].split('.')[0]) >= 18
           for r in runtimes):
    if shutil.disk_usage(work).free < 20 * 1024**3:
        raise SystemExit('No installed iOS runtime and insufficient space to download one')
    subprocess.run(['xcodebuild', '-downloadPlatform', 'iOS'], check=True, timeout=600)
