# TransitICReader for Android

The native Android app uses Kotlin, Jetpack Compose, Android NFC and SQLite.
Its application ID remains `ad.neko.cardbal.android` for existing installations.

## Build and test

Install JDK 17, Python 3, Git, Android SDK Platform 36 and Android Build Tools 36.0.0.
Accept the Android SDK licenses using the SDK tools. Set `ANDROID_HOME` to your
SDK directory, or set `sdk.dir` in the ignored `local.properties` file.

From this directory:

```sh
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

With an Android emulator running, exercise transaction scrolling, raw-record
dialogs and system Back navigation through the Compose UI:

```sh
./gradlew :app:connectedDebugAndroidTest
```

The navigation tests load a synthetic card into the separate development wallet.
The top-level navigation tests require an emulator; detail gesture tests also
run on a connected device.

On Windows, use `gradlew.bat`. Select JDK 17 through `JAVA_HOME` if another Java
version is the default. The checked-in Gradle 8.11.1 wrapper verifies its
download using the pinned distribution checksum.

The debug APK is generated at `app/build/outputs/apk/debug/app-debug.apk`.
For an optional arm64-only APK, add `-Pcardbal.abiSplit=true`. Python defaults to
`python3`; select another executable with `-Ptransitic.python=/path/to/python`.

Release builds are shrunk, optimized and obfuscated by R8, with unused resources
removed; the rules are in `app/proguard-rules.pro`, and each build writes
`app/build/outputs/mapping/release/mapping.txt` for reading its crash stacks.
Keep that file for every build that ships. To install and try the R8 build without
the upload key, build `minifiedCheck`, the release build signed with the debug key:

```sh
./gradlew :app:assembleMinifiedCheck
```

To run the instrumented tests against it, first trace what the tests call in the
app, then build and run them on the R8 build:

```sh
./gradlew :app:traceAndroidTestReferences
./gradlew -Pcardbal.minifiedAndroidTest=true :app:connectedMinifiedCheckAndroidTest
```

## Shared station sources

`prepareStationAssets`, a dependency of `preBuild`, invokes the repository's
shared CSV build through `../scripts/build_cross_platform_station_assets.py`.
`../data/stations/card-stations.lock.json` pins the public CSV catalog, and
`../data/boundaries` contains shared geographic inputs. The first build resolves
that pinned catalog into the ignored `.external` cache. This builds the same
station sources used by iPhone and does not maintain a separate Android station
database or modify the iOS resource directory. Set `CARDBAL_STATIONS_SOURCE` to
an explicit local catalog checkout when testing a station contribution; the
asset task rebuilds whenever that override is set.

Generated Android assets live under `app/build/generated/stationAssets`.
Intermediate portable exports live under `app/build/generated/portableStationAssets`.
Neither directory belongs in Git. The Android package consumes:

- `JPStationCodes.csv`
- `JPBusCodes.csv`
- `jp_stations.sqlite`
- `tunion_stations.sqlite`
- `cardbal_transit.sqlite`
- `KOTRISTransportModes.json`
- `manifest.json`

The build verifies that these files exist and that no unused station exports
are packaged. `src/main/assets` is not a second source of station data.
Artwork is maintained under `src/main/res`; text uses the device's own font.

## Interface

The app keeps Android navigation and controls but follows the iPhone app's
hierarchy. Colours are fixed in `ui/CardBalTheme.kt` rather than taken from the
wallpaper. **Cards** is one animated stack: opening a card brings it to the front,
and **Reorder Cards** sets the order by hand. A record opens on what it means;
its raw bytes are one step further, under **Raw Data**. Deleting a record affects
only the app, so a rescan adds it back if the card still holds it.

**Cities** follows the iPhone app's rules for placing records in cities and
provinces (`data/CityAtlas.kt`) and draws the boundaries bundled in
`cardbal_transit.sqlite` without loading map tiles. It covers mainland China,
Hong Kong, Japan, South Korea and Mongolia; the iPhone app's Singapore map is not
included. Windows at least 600 dp wide use a navigation rail, and wide landscape
windows show a card's history beside the stack.

## System backup

`res/xml/data_extraction_rules.xml` and `res/xml/backup_rules.xml` limit Android's
own backup to the wallet database, imported card faces and settings. The unpacked
station databases are left out because they exceed the 25 MB cloud backup limit.

## CardBal backups

Importing a CardBal backup merges a card that is already saved. Every record of both
copies is kept, and the newer reading supplies the balance and details. The saved card
keeps its name, look and place; the backup fills in what was never set. A record deleted
from the wallet returns if the imported backup still has it.

## NFC scope

On **Scan**, choose **NFC type** before presenting a card. **All Protocols** polls
A, B and F as before. **FeliCa only** polls F; **ISO 14443 only** polls A and B,
including supported MIFARE cards. The choice applies to the next discovery, not to
saved cards. Lift the card before changing the type and tap it again afterwards.
If the reader is idle, tap the card area or NFC chip to start. The selection lasts
until you change it or start a fresh app session. It cannot separate two services
that use the same radio technology or add support for an unsupported card.

A Suica or PASMO in Apple Wallet can be read on Android. Open it in Wallet, authenticate,
and hold the device still. It answers NFC-A with its payment cards first, so when a phone
or watch (four-byte random UID starting `08`) yields no supported card under **All
Protocols**, the reader polls FeliCa alone up to four times over about six seconds,
switching the radio off briefly between attempts. After a read it waits until the device
is lifted before polling everything again.

A FeliCa card is first asked which systems it has, and only those are tried. If it does
not say, or none of them can be read, every supported system is polled as before.

The app implements the same card-format decoders as iPhone, including the
additional Japanese FeliCa profiles, U-Money, City Union, CEPAS, named Calypso
networks, Opal, HSL/Waltti, older Clipper and ORCA. See the
[card capability matrix](../docs/decoding/capabilities.md). Recognition, readable balance and decoded
history are separate capabilities; a successful application selection does not
establish that every card version exposes all records.

Snapper+ balances and history use NZD cents and New Zealand time; paired raw
records survive rescans and iPhone/Android backup imports. KMT FeliCa balances
use whole IDR, with optional printable serial and raw history retained. KMT
history timestamps are not decoded because the epoch is unverified. See the
[card format notes](../docs/decoding/cards.md#snapper-and-kmt).

The unit tests use synthetic NFC frames and APDUs. They cover KS X 6924 balance
commands, guarded KROCAP configuration-DF resolution, malformed responses and
FeliCa system changes, alongside iPhone-backup compatibility. Real NFC needs a
physical device and card; unit tests do not establish hardware compatibility.
See [adding or changing a card reader](../docs/development/card-readers.md) for
format, platform and validation requirements.

## Optional private signing

Debug builds use Android's standard local debug signing. No release key is
included. With no upload-key configuration, release builds remain unsigned.
Maintainers may provide all four existing signing values through environment
variables or the ignored `local.properties` file:

- `CARDBAL_UPLOAD_STORE_FILE`
- `CARDBAL_UPLOAD_STORE_PASSWORD`
- `CARDBAL_UPLOAD_KEY_ALIAS`
- `CARDBAL_UPLOAD_KEY_PASSWORD`

Keep keystores outside the checkout. Do not commit `local.properties`, `local/`,
SDK paths, passwords, keystores, caches, APKs, bundles or build output.

## Manual store workflows

Run [Google Play internal](../.github/workflows/play-internal.yml) on `master`
to test, build and upload a signed AAB to Google Play **internal testing**.
The optional marketing version defaults to the matching app project versions.
Android version codes count UTC minutes since 1 January 2020, assigned when
the build job starts. The separate [TestFlight workflow](../.github/workflows/testflight.yml)
handles iOS uploads independently.
The standalone Android helper accepts version codes from 1 through 2100000000.

The separate [Submit for review workflow](../.github/workflows/submit-review.yml) selects the
latest existing TestFlight and Play internal builds, checks their marketing
versions agree, then submits those builds for App Review/production. It does
not rebuild or upload binaries. Play selection uses the greatest numeric
version code and requires a single completed internal release with a numeric
marketing-version name. It fails on ambiguous metadata, a changed selection,
an unfinished production release, or an equal/newer production build. Play
review and managed publishing settings still determine when an accepted edit
becomes public. Both store steps use existing configured listings and their
review information; they do not create a new store listing. Choose Android
alone when iOS has already been submitted. Release notes default to the
committed JSON for the selected version; see the [release guide](../docs/development/releases.md).

Maintainers configure `GOOGLE_PLAY_SERVICE_ACCOUNT_JSON` as a GitHub secret for
the existing app's Play Developer API access, and the upload signing values
above through the workflow's secret configuration. No credentials belong in
the checkout. The service account needs permissions to inspect releases and
release to testing/production for `ad.neko.cardbal.android`. Review the
[official API setup](https://developers.google.com/android-publisher/getting_started)
when granting access.

The Gradle version overrides used by the workflow can also build a local unsigned AAB
when no upload signing values are configured:

```sh
./gradlew :app:bundleRelease -Ptransitic.versionName=1.2.3 -Ptransitic.versionCode=1234
```

The Play helper can inspect the internal selection without committing an edit:

```sh
python3 -m pip install -r tools/requirements-play.txt
python3 tools/play_release.py inspect-latest-internal --metadata-out /tmp/play-internal.json
python3 -m unittest discover -s tools/tests -v
```

It reads the secret environment variable or `--service-account-file` pointing
outside the checkout. JSON output includes only the package, track, marketing
version, numeric version code and operation result. Upload also sends the
bundle's R8 `mapping.txt` in the same edit, so Play Console shows readable crash
and ANR stacks, and records both files' SHA-256. Promotion rechecks the
workflow's expected version and code inside its own edit, and reuses the
existing bundle, release notes and update priority. It does not change the
internal track.

The helper uses the official
[bundle upload](https://developers.google.com/android-publisher/api-ref/rest/v3/edits.bundles/upload),
[deobfuscation file upload](https://developers.google.com/android-publisher/api-ref/rest/v3/edits.deobfuscationfiles/upload),
[track update](https://developers.google.com/android-publisher/api-ref/rest/v3/edits.tracks/update)
and [edit commit](https://developers.google.com/android-publisher/api-ref/rest/v3/edits/commit)
APIs. It commits with `changesInReviewBehavior=ERROR_IF_IN_REVIEW`, so another
active review causes a failure rather than being cancelled. There is no
automatic retry that changes that review policy.
