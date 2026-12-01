#!/bin/bash
# GitHub CI only. Build and audit a signed IPA; the store upload is separate.
set +x
set -euo pipefail

: "${GITHUB_ACTIONS:?GitHub Actions is required}"
: "${RUNNER_TEMP:?RUNNER_TEMP is required}"
: "${RELEASE_VERSION:?RELEASE_VERSION is required}"
: "${IOS_BUILD_NUMBER:?IOS_BUILD_NUMBER is required}"
: "${IOS_CERTIFICATE_P12_BASE64:?IOS_CERTIFICATE_P12_BASE64 is required}"
: "${IOS_CERTIFICATE_PASSWORD:?IOS_CERTIFICATE_PASSWORD is required}"
: "${IOS_PROVISION_PROFILE_BASE64:?IOS_PROVISION_PROFILE_BASE64 is required}"
export IOS_VALIDATE_ONLY="${IOS_VALIDATE_ONLY:-false}"
case "$GITHUB_ACTIONS:$IOS_VALIDATE_ONLY" in
    true:false) : "${IOS_CLIP_PROVISION_PROFILE_BASE64:?IOS_CLIP_PROVISION_PROFILE_BASE64 is required}" ;;
    true:true) ;;
    *) echo 'Invalid CI signing mode.' >&2; exit 1 ;;
esac

root="$(cd -- "$(dirname -- "$0")/../.." && pwd)"
cd "$root"
# Refuse either stale destination, including broken symlinks. A failed `test`
# on the left of an && list is exempt from Bash's errexit.
require_clean_outputs() {
    for path in build/ios/CardBal.xcarchive build/ios/export/CardBal.ipa; do
        if [ -e "$path" ] || [ -L "$path" ]; then
            echo "iOS signing: output already exists: $path" >&2
            return 1
        fi
    done
}
if [ "$IOS_VALIDATE_ONLY" = false ]; then
    require_clean_outputs
fi
umask 077
private_dir="$(mktemp -d "$RUNNER_TEMP/cardbal-signing.XXXXXX")"
keychain="$private_dir/signing.keychain-db"
profile_dirs=("$HOME/Library/MobileDevice/Provisioning Profiles" "$HOME/Library/Developer/Xcode/UserData/Provisioning Profiles")
cleanup() {
    status=$?
    set +e
    cleanup_failed=0
    if [ -f "$private_dir/original-keychains.json" ]; then
        python3 - "$private_dir" >/dev/null 2>&1 <<'PY' || cleanup_failed=1
import json, pathlib, subprocess, sys
p = pathlib.Path(sys.argv[1])
subprocess.run(['security', 'list-keychains', '-d', 'user', '-s', *json.loads((p / 'original-keychains.json').read_text())], check=True)
PY
    fi
    if [ -f "$keychain" ]; then
        security delete-keychain "$keychain" >/dev/null 2>&1 || cleanup_failed=1
    fi
    for role in app clip; do
        [ -f "$private_dir/$role.uuid" ] || continue
        uuid="$(cat "$private_dir/$role.uuid")"
        for index in "${!profile_dirs[@]}"; do
            path="${profile_dirs[$index]}/$uuid.mobileprovision"
            backup="$private_dir/original-$role-$index"
            if [ -f "$private_dir/installed-$role-$index" ]; then
                if [ -f "$backup" ]; then
                    cp "$backup" "$path" || cleanup_failed=1
                else
                    rm -f "$path" || cleanup_failed=1
                fi
            fi
        done
    done
    if [ -f "$private_dir/preparing-config" ]; then
        rm -f ios/CardBal/Resources/{GoogleService-Info,OctopusEnquiryConfig}.plist || cleanup_failed=1
    fi
    rm -rf "$private_dir" || cleanup_failed=1
    if [ "$cleanup_failed" -ne 0 ]; then
        echo 'iOS signing: temporary signing cleanup failed.' >&2
        exit 1
    fi
    exit "$status"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

# Tool output can contain certificate hashes, profile UUIDs or configuration.
# Keep it inside the private directory; only fixed stage errors reach the log.
quiet() {
    message="$1"
    shift
    if ! "$@" >"$private_dir/tool.log" 2>&1; then
        echo "iOS signing: $message" >&2
        exit 1
    fi
}

python3 -m tools.release.ios_signing prepare "$private_dir"
unset IOS_CERTIFICATE_P12_BASE64 IOS_PROVISION_PROFILE_BASE64
quiet 'could not read the keychain search list.' python3 - "$private_dir" <<'PY'
import json, pathlib, shlex, subprocess, sys
p = pathlib.Path(sys.argv[1])
(p / 'original-keychains.json').write_text(json.dumps(shlex.split(subprocess.check_output(['security', 'list-keychains', '-d', 'user'], text=True))))
PY
keychain_password="$(python3 -c 'import secrets; print(secrets.token_urlsafe(32))')"
quiet 'could not create the temporary keychain.' security create-keychain -p "$keychain_password" "$keychain"
quiet 'could not configure the temporary keychain.' security set-keychain-settings -lut 21600 "$keychain"
quiet 'could not unlock the temporary keychain.' security unlock-keychain -p "$keychain_password" "$keychain"
quiet 'could not import the distribution identity.' security import "$private_dir/distribution.p12" -k "$keychain" -P "$IOS_CERTIFICATE_PASSWORD" -T /usr/bin/codesign -T /usr/bin/security
unset IOS_CERTIFICATE_PASSWORD
rm -f "$private_dir/distribution.p12"
# Keep the system's existing search list for Apple's intermediate certificates.
quiet 'could not activate the temporary keychain.' python3 - "$private_dir" "$keychain" <<'PY'
import json, pathlib, subprocess, sys
p = pathlib.Path(sys.argv[1])
prior = json.loads((p / 'original-keychains.json').read_text())
subprocess.run(['security', 'list-keychains', '-d', 'user', '-s', sys.argv[2], *prior], check=True)
PY
python3 -m tools.release.ios_signing configure "$private_dir"
unset IOS_CLIP_PROVISION_PROFILE_BASE64
quiet 'could not set signing key access.' security set-key-partition-list -S apple-tool:,apple: -k "$keychain_password" "$keychain"
unset keychain_password

for role in app clip; do
    uuid="$(cat "$private_dir/$role.uuid")"
    for index in "${!profile_dirs[@]}"; do
        mkdir -p "${profile_dirs[$index]}"
        path="${profile_dirs[$index]}/$uuid.mobileprovision"
        if [ -e "$path" ]; then
            cp "$path" "$private_dir/original-$role-$index"
        fi
        touch "$private_dir/installed-$role-$index"
        cp "$private_dir/$role.mobileprovision" "$path"
    done
done

# Do not overwrite any pre-existing local configuration. The clean CI checkout
# uses these same configured resources for production and signing validation.
for path in ios/CardBal/Resources/{GoogleService-Info,OctopusEnquiryConfig}.plist; do
    if [ -e "$path" ] || [ -L "$path" ]; then
        echo 'iOS signing: expected a clean checkout without generated iOS configuration.' >&2
        exit 1
    fi
done
touch "$private_dir/preparing-config"
quiet 'could not prepare iOS build-time configuration.' bash ci_scripts/ci_post_clone.sh
unset FIREBASE_GOOGLE_SERVICE_INFO_PLIST_BASE64 OCTOPUS_ENQUIRY_BASE_URL

archive="$private_dir/CardBal.xcarchive"
xcode="$(command -v xcodebuild)"
echo 'Archiving CardBal and its embedded App Clip.'
quiet 'Xcode archive failed (raw signing log withheld).' "$xcode" \
    -project CardBal.xcodeproj -scheme CardBal -configuration Release \
    -destination 'generic/platform=iOS' -archivePath "$archive" \
    -derivedDataPath "$private_dir/DerivedData" archive \
    "MARKETING_VERSION=$RELEASE_VERSION" "CURRENT_PROJECT_VERSION=$IOS_BUILD_NUMBER" \
    CARDBAL_CODE_SIGN_STYLE=Manual "CARDBAL_CODE_SIGN_IDENTITY=$(cat "$private_dir/identity")" \
    "CARDBAL_PROVISIONING_PROFILE=$(cat "$private_dir/app.uuid")" \
    "CARDBAL_CLIP_PROVISIONING_PROFILE=$(cat "$private_dir/clip.uuid")" \
    "OTHER_CODE_SIGN_FLAGS=--keychain $keychain"
python3 -m tools.release.ios_signing archive "$private_dir"

# Use the native rsync for Xcode's packaging, preserving extended attributes.
echo 'Exporting the verified archive with manual App Store signing.'
PATH="/usr/bin:/bin:/usr/sbin:/sbin:$PATH" quiet 'Xcode export failed (raw signing log withheld).' "$xcode" \
    -exportArchive -archivePath "$archive" \
    -exportOptionsPlist "$private_dir/ExportOptions.plist" -exportPath "$private_dir/export"
python3 -m tools.release.ios_signing export "$private_dir"

# Only the production path hands the audited app and dSYMs to subsequent steps.
if [ "$IOS_VALIDATE_ONLY" = false ]; then
    require_clean_outputs
    mkdir -p build/ios/export
    mv "$archive" build/ios/CardBal.xcarchive
    mv "$private_dir/export/CardBal.ipa" build/ios/export/CardBal.ipa
fi
