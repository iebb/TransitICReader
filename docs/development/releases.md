# Store workflows

## GitHub downloads

The [Release](../../.github/workflows/release.yml) workflow publishes the macOS
app and the Android APKs of a version in one GitHub release, tagged
`v<version>`. It runs on every push to `master`, after each successful
[Google Play internal](../../.github/workflows/play-internal.yml) upload
(Android only), and by hand from **Actions**, where `platform` picks both, macOS
or Android. A cheap plan job for each platform decides whether that download is
due; ordinary pushes finish there.

The version-bump push builds the macOS app and the git-signed APK; the
Play-signed APK follows once Play internal has the version. Whichever download
is ready first creates `v<version>` and tags its commit; later ones are added
to that release. `tools/release/github_release.py` then rewrites the release
notes, one section per platform present, and a single `SHA256SUMS.txt`
covering every download. Published downloads are never replaced: a download
already on the release is skipped, or a manual run naming one platform fails
when it has nothing new. Versions up to 2.6.3 were published under separate
`macos-v<version>` and `android-v<version>` tags, which also count as released.

Release notes files are optional. Without `macos-<version>.md`, the macOS
section uses the store notes in `<version>.json` and the Mac requirements;
without either, it states only the requirements and the download.

## macOS download

The macOS plan stops if the repository version already has a macOS download,
otherwise it starts the build. Releasing a new macOS version is therefore: bump
the app version and push. The build produces a universal Mac Catalyst
app, signs it with Developer ID, submits it for Apple notarization, staples the accepted ticket and publishes
`CardBal-<version>-macOS.zip` in `v<version>`. The marketing version comes from
the existing app projects. A failed build is retried by the next push because
the release has no macOS download yet.

Signing comes from the `MACOS_SIGNING_BUNDLE_BASE64` repository secret: an
encrypted bundle (scrypt and AES-256-GCM) holding the Developer ID Application
G2 private key, certificate, certificate ID and `MAC_CATALYST_APP_DIRECT`
profile. It is decrypted with `MACOS_SIGNING_BUNDLE_PASSWORD`, falling back to
`IOS_CERTIFICATE_PASSWORD`. Only the Account Holder can create Developer ID
certificates, so App Store Connect API keys cannot bootstrap one; create the
certificate in the developer portal from a locally generated CSR, then build
the bundle with `encrypt_bundle` from `tools/release/macos_signing.py`. If the
bundle has a certificate but no profile, the workflow creates the profile with
the team API key. Each run retains the encrypted bundle as a private Actions
artifact.

Only the app ZIP and checksum are attached to the public release. API keys,
private signing keys, provisioning profiles and the encrypted signing backup
are excluded. iOS and Android store uploads remain separate workflows.

## Android download

Each release has up to two APKs:

- `CardBal-<version>-android.apk`, Play-signed: the universal APK Google Play
  generated from the latest internal build and signed with the Play app-signing
  key, the same key Play installs carry. It updates a Play install and the
  reverse, with the same version code. The workflow checks with `apksigner` that
  its certificate is the one Play reports.
- `CardBal-<version>-android-git-signed.apk`, git-signed: built by the workflow
  from the release commit with `-Pcardbal.gitSigned=true` and signed with the
  upload key. That property adds the `.gs` application ID suffix
  (`ad.neko.cardbal.android.gs`) and the label "CardBal (GitHub)", so it installs
  beside the Play app, with its own data, instead of replacing it. It uses Play's
  version name and code when Play internal already has the version; otherwise
  its code is the build minute, like the store workflows'. Firebase's
  configuration covers only the Play package,
  so this build has no `google-services.json` and no analytics. The workflow
  checks that its certificate is the upload key's.

Both packages and versions are checked with `aapt2` before they are added to
`v<version>`. The Android section of the notes ends with a short note on which
APK to choose.

The Android plan builds the git-signed APK whenever the version has none, with
or without a Play build. It adds the Play-signed APK when the release lacks it
and the latest Play internal build is this version; if Play cannot be read, the
git-signed APK is still released. Releasing is therefore: bump the app version
and push for the git-signed APK, then run Google Play internal to add the
Play-signed one. Play generates the universal APK a few minutes after an
upload, so the download is retried for up to ten minutes. Run the workflow by
hand for Android with **dry run** to build and verify the APKs as an Actions
artifact without publishing. The
service account needs Play Console access to download generated APKs. Notes come
from `docs/release-notes/android-<version>.md`, otherwise from the store notes
in `docs/release-notes/<version>.json`.

## iOS and Android stores

Three manually triggered store workflows run from **Actions** on `master`.
Pushing a commit does not upload or submit an app.

## TestFlight and Google Play internal

Run [TestFlight](../../.github/workflows/testflight.yml) for iOS or
[Google Play internal](../../.github/workflows/play-internal.yml) for Android.
The optional `version` input defaults to the marketing version in the app
projects. Both project versions must agree. Each workflow tests, builds, signs
and uploads only its own platform, then saves the signed package as an artifact.
Apple may still be processing a build after the TestFlight workflow finishes.

The TestFlight job signs both `ad.neko.cardbal` and its embedded
`ad.neko.cardbal.Clip` under Kitta. Each needs its own iOS App Store profile,
with the exact App Clip association and the same Apple Distribution leaf
as the existing iOS CI identity. The job audits both bundles in the archive
and IPA, and checks matching dSYMs for the app and Clip, before retaining
either output or uploading to TestFlight.

For the approved 2.8.0 signing check, dispatch TestFlight on
`clip-signing-4952` with `validate_only: true` and explicit `version: 2.8.0`.
Only an authorized release maintainer should review and protect that branch,
set `IOS_SIGNING_VALIDATION_SHA` to the exact reviewed commit, and dispatch it.
Use a fresh dispatch each time; GitHub reruns of a validation are blocked. Clear
the variable when finished. The SHA pin is a dispatch guard, not a substitute
for protecting access to repository workflow secrets. Validation uses a read-only
GitHub token, a separate concurrency group, and the same build-time config and
signing checks. It never contacts App Store Connect, commits, or uploads
anything (including artifacts). It logs only the
imported leaf's **public SHA-256 certificate fingerprint** after confirming the
parent profile allows it. If the Clip secret is still missing, it stops there
without archiving. Production uploads remain `master`-only.

The iOS build runs on GitHub's `xcode-27` runner image with Xcode 27.2
selected. iPhone Duo's full-screen layouts need the iOS 27.1 SDK or later; an
app built with an older SDK runs in a compatibility window on the Duo, and the
Duo-specific layout code is compiled out (`#if compiler(>=6.4)`).

iOS build numbers are simple counters: the TestFlight workflow reads the builds
already in App Store Connect and uses one above the highest plain number (53,
then 54, ...). Older dotted numbers, such as the timestamp builds 2495.1.8 and
2495.3.4 uploaded for 2.5.0, are ignored. Apple only requires a higher number
within one marketing version, so 2.5.1 (54) is accepted after 2.5.0
(2495.3.4); a new dotted number is never needed. Android version codes are
assigned when the build job starts, as minutes since 1 January 2020 UTC, because
Google Play requires every code to be higher than all earlier ones. The three
workflows share the `cardbal-stores` concurrency group, so test uploads and
submissions cannot overlap, and a later run sees the earlier upload. iOS and
Android build numbers need not match.

## Submit for review

After testing the uploads, run
[Submit for review](../../.github/workflows/submit-review.yml). Choose `both`,
`ios` or `android`. It selects the latest eligible, processed iOS TestFlight
build and/or the highest completed Google Play internal version code. When
submitting both platforms, their marketing versions must match. The selected
build ID and version code are checked again before submission.

The workflow submits the existing iOS binary to App Review with automatic
release after approval, and promotes the existing Android internal bundle to
the production track for Google's review and publishing process. It does not
rebuild or upload binaries. Store changes are separate transactions: inspect
the saved result artifact and store consoles if only one submission succeeds,
then rerun for the remaining platform.

Release notes default to `docs/release-notes/<selected version>.json`, a JSON
object mapping App Store locale names to What's New text. The optional
`release_notes` workflow input overrides that file. Include each existing iOS
locale when its saved notes are empty. Play currently uses only `en-US`, mapped
from the `en-GB` text. Keep that text within Play's 500-character limit.
When no override or matching file exists, saved store notes are retained.

The helper validates review contact, sign-in, export-compliance and listing
requirements. It preserves existing metadata. If a lower editable App Store
draft exists, it updates that draft's version number to the selected build's
version, then validates it again before submission. Active review submissions
are never replaced. Missing metadata must be completed in App Store Connect.
When adding iPad support, prepare the required iPad screenshot set on the draft
before submitting; existing iPhone screenshots do not cover that device family.

All workflows restrict store jobs to `master`. An accepted upload, a review
submission, store approval and public availability are distinct states.

## GitHub configuration

The store credentials are GitHub Actions repository secrets, available only to
the manual store jobs. The public CI workflow does not reference them.

| Secret | Used for |
| --- | --- |
| `ASC_KEY_ID`, `ASC_PRIVATE_KEY` | App Store Connect authentication; private key is PEM text |
| `ASC_ISSUER_ID` | Required for a team API key; unused for an individual key |
| `IOS_CERTIFICATE_P12_BASE64`, `IOS_CERTIFICATE_PASSWORD` | Matching Apple Distribution identity |
| `MACOS_SIGNING_BUNDLE_BASE64`, `MACOS_SIGNING_BUNDLE_PASSWORD` | Encrypted Developer ID identity and Mac Catalyst profile for the macOS release |
| `IOS_PROVISION_PROFILE_BASE64` | CardBal App Store provisioning profile |
| `IOS_CLIP_PROVISION_PROFILE_BASE64` | Distinct CardBal App Clip App Store profile; exposed only to the iOS archive step |
| `FIREBASE_GOOGLE_SERVICE_INFO_PLIST_BASE64` | Optional existing iOS Firebase configuration |
| `FIREBASE_GOOGLE_SERVICES_JSON_BASE64` | Optional Android Firebase configuration (base64 of `google-services.json`) |
| `ANDROID_UPLOAD_KEYSTORE_BASE64` | Existing Android upload keystore |
| `CARDBAL_UPLOAD_STORE_PASSWORD`, `CARDBAL_UPLOAD_KEY_ALIAS`, `CARDBAL_UPLOAD_KEY_PASSWORD` | Android upload-key signing |
| `GOOGLE_PLAY_SERVICE_ACCOUNT_JSON` | Google Play Publisher service-account JSON; also downloads the Play-signed APK for GitHub releases |

The repository variable `ASC_APP_ID` identifies the existing CardBal App Store
record. Set `ASC_KEY_TYPE` to `individual` for a user API key; its default is
`team`. Both TestFlight and Submit for review use these GitHub Actions
credentials directly. They do not use Xcode Cloud.

Apple team keys grant access to every app. For a CardBal-only key, use an
individual key generated by an App Manager user whose app access includes only
CardBal. An Account Holder's individual key does not provide that restriction.
Create the restricted user before generating its key. Store the key ID and PEM
in this repository's `ASC_KEY_ID` and `ASC_PRIVATE_KEY` secrets, then set
`ASC_KEY_TYPE=individual`. A key's display name does not limit its app access.
Before installing it, verify that the new key's app list contains only CardBal.
Move the downloaded key to `~/.appstoreconnect/private_keys/AuthKey_<KEY_ID>.p8`
with file mode `600`; keep the directory private. Apple permits only one
download, so retain that local copy outside the repository.

App and team identifiers remain those configured in the app projects.
Renew the Apple Distribution certificate and both iOS profiles before expiry,
and replace the corresponding secrets together when the certificate changes. Private keys, passwords and service-account JSON must
remain outside Git. Temporary signing keychains, profiles and credential files
are removed after use.

## Validation

```sh
actionlint .github/workflows/testflight.yml .github/workflows/play-internal.yml .github/workflows/submit-review.yml .github/workflows/release.yml
python3 -m unittest discover -s tests -t .
python3 -m unittest discover -s android/tools/tests -v
```

The helpers can inspect store state without committing a release:

```sh
python3 -m tools.release.review select --platforms both --output build/review/selection.json
python3 android/tools/play_release.py inspect-latest-internal
```

These commands need their documented credentials and pinned Python dependencies.
Do not invoke `submit`, `upload-internal` or `promote-latest-to-production` while
validating a workflow unless an actual store change is intended.

References: [Apple build uploads](https://developer.apple.com/help/app-store-connect/manage-builds/upload-builds/),
[Apple API key access](https://developer.apple.com/help/app-store-connect/get-started/app-store-connect-api/),
[Apple API tokens](https://developer.apple.com/documentation/appstoreconnectapi/generating-tokens-for-api-requests),
[Apple version metadata inheritance](https://developer.apple.com/help/app-store-connect/update-your-app/create-a-new-version/),
[Google Play edits](https://developers.google.com/android-publisher/edits),
[GitHub secrets](https://docs.github.com/en/actions/how-tos/write-workflows/choose-what-workflows-do/use-secrets).
