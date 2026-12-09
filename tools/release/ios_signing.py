"""Private, fail-closed signing checks for the GitHub iOS archive job."""

import argparse
import base64
import hashlib
import os
import plistlib
import re
import subprocess
import sys
import tempfile
from datetime import datetime, timezone
from pathlib import Path
from xml.parsers.expat import ExpatError

TEAM = "7P8CLHDH5G"
APP = "ad.neko.cardbal"
CLIP = f"{APP}.Clip"
BUNDLES = {APP: "app", CLIP: "clip"}
TEAM_ENT = "com.apple.developer.team-identifier"
ASSOCIATED = "com.apple.developer.associated-appclip-app-identifiers"
PARENT = "com.apple.developer.parent-application-identifiers"
ON_DEMAND = "com.apple.developer.on-demand-install-capable"
UUID = re.compile(r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")


class SigningError(ValueError):
    pass


def require(condition, message):
    if not condition:
        raise SigningError(message)


def run(args, message):
    result = subprocess.run(args, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    require(result.returncode == 0, message)
    return result.stdout


def qualified(bundle):
    return f"{TEAM}.{bundle}"


def validate_entitlements(entitlements, bundle, label, *, profile=False, relationship=True):
    require(isinstance(entitlements, dict), f"{label}: invalid entitlements.")
    require(entitlements.get("application-identifier") == qualified(bundle)
            and entitlements.get(TEAM_ENT) == TEAM,
            f"{label}: wrong application or team identifier.")
    require(entitlements.get("get-task-allow", None if profile else False) is False,
            f"{label}: debugger entitlement is not allowed.")
    if not relationship:
        return
    if bundle == APP:
        valid = (entitlements.get(ASSOCIATED) == [qualified(CLIP)]
                 and PARENT not in entitlements and entitlements.get(ON_DEMAND, False) is False)
    else:
        valid = (entitlements.get(PARENT) == [qualified(APP)]
                 and entitlements.get(ON_DEMAND) is True and ASSOCIATED not in entitlements)
    require(valid, f"{label}: incorrect App Clip relationship.")


def validate_profile(profile, bundle, now, *, relationship=True):
    label = f"{BUNDLES[bundle].capitalize()} profile"
    require(isinstance(profile, dict), f"{label}: invalid profile payload.")
    require(profile.get("TeamIdentifier") == [TEAM]
            and profile.get("ApplicationIdentifierPrefix") == [TEAM],
            f"{label}: wrong Kitta team or application prefix.")
    platform = profile.get("Platform")
    entitlements = profile.get("Entitlements")
    validate_entitlements(entitlements, bundle, label, profile=True, relationship=relationship)
    require(isinstance(platform, list) and "iOS" in platform
            and "ProvisionedDevices" not in profile and profile.get("ProvisionsAllDevices", False) is False
            and entitlements.get("beta-reports-active") is True,
            f"{label}: an iOS App Store profile is required.")
    expires = profile.get("ExpirationDate")
    require(isinstance(expires, datetime) and expires > now, f"{label}: profile expired or invalid expiry.")
    uuid = profile.get("UUID")
    require(isinstance(uuid, str) and UUID.fullmatch(uuid), f"{label}: invalid profile UUID.")
    certs = profile.get("DeveloperCertificates")
    require(isinstance(certs, list) and certs and all(isinstance(c, bytes) and c for c in certs),
            f"{label}: no valid distribution certificate entries.")
    return uuid, certs


def decode_input(variable, path):
    value = os.environ.get(variable)
    require(value, f"{variable} is required.")
    try:
        data = base64.b64decode(value, validate=True)
    except ValueError:
        raise SigningError(f"{variable} is not valid base64.") from None
    path.write_bytes(data)


def load_plist(data, label):
    try:
        return plistlib.loads(data)
    except (ValueError, TypeError, OverflowError, plistlib.InvalidFileException, KeyError,
            ExpatError):
        raise SigningError(f"{label}: invalid plist.") from None


def read_profile(private, bundle):
    name = BUNDLES[bundle]
    label = f"{name.capitalize()} profile"
    data = run(["security", "cms", "-D", "-i", private / f"{name}.mobileprovision"],
               f"{label}: could not decode provisioning CMS.")
    return load_plist(data, label)


def select_leaf(private, keychain, allowed):
    output = run(["security", "find-identity", "-v", "-p", "codesigning", keychain],
                 "Could not read valid identities from the temporary keychain.")
    identities = re.findall(rb'^\s*\d+\) ([A-F0-9]{40}) "Apple Distribution: [^"\r\n]+"\s*$', output, re.M)
    require(len(identities) == 1, "Expected one valid Apple Distribution identity with a private key.")
    sha1 = identities[0].decode("ascii")
    matches = {cert for cert in allowed if hashlib.sha1(cert).hexdigest().upper() == sha1}
    require(len(matches) == 1, "Parent profile does not allow the imported Apple Distribution certificate.")
    leaf = matches.pop()
    path = private / "leaf.der"
    path.write_bytes(leaf)
    subject = run(["openssl", "x509", "-in", path, "-inform", "DER", "-noout", "-checkend", "0",
                   "-subject", "-nameopt", "RFC2253"], "Distribution leaf is not a current X.509 certificate.")
    require(re.search(rb'(?:subject=\s*|,)OU=' + TEAM.encode() + rb'(?:,|\r?$)', subject, re.M)
            and re.search(rb'(?:subject=\s*|,)CN=Apple Distribution: ', subject),
            "Distribution leaf is not an Apple Distribution certificate for Kitta.")
    return leaf, sha1


def configure(private, keychain, *, validate_only):
    now = datetime.now(timezone.utc).replace(tzinfo=None)
    parent = read_profile(private, APP)
    app_uuid, app_certs = validate_profile(parent, APP, now, relationship=not validate_only)
    leaf, sha1 = select_leaf(private, keychain, app_certs)
    if validate_only:
        print(f"Parent profile matches imported Apple Distribution leaf (public SHA-256): "
              f"{hashlib.sha256(leaf).hexdigest().upper()}", flush=True)
    decode_input("IOS_CLIP_PROVISION_PROFILE_BASE64", private / "clip.mobileprovision")
    if validate_only:
        # An existing parent profile can predate the Clip registration. It may
        # identify the leaf for renewal, but cannot authorize an archive.
        validate_entitlements(parent["Entitlements"], APP, "App profile", profile=True)
    clip_uuid, clip_certs = validate_profile(read_profile(private, CLIP), CLIP, now)
    require(app_uuid.upper() != clip_uuid.upper(), "App and Clip profiles must have distinct UUIDs.")
    require(leaf in clip_certs, "Clip profile does not allow the imported Apple Distribution certificate.")
    for role, uuid in [("app", app_uuid), ("clip", clip_uuid)]:
        (private / f"{role}.uuid").write_text(uuid)
    (private / "identity").write_text(sha1)
    (private / "ExportOptions.plist").write_bytes(plistlib.dumps({
        "method": "app-store-connect", "destination": "export", "teamID": TEAM,
        "signingStyle": "manual", "signingCertificate": sha1,
        "provisioningProfiles": {APP: app_uuid, CLIP: clip_uuid},
        "manageAppVersionAndBuildNumber": False, "testFlightInternalTestingOnly": False,
        "iCloudContainerEnvironment": "Production", "uploadSymbols": True,
    }))


def verify_bundle(private, bundle, identifier, version, build, stage):
    label = f"{stage} {BUNDLES[identifier]}"
    require(bundle.is_dir() and not bundle.is_symlink(), f"{label}: missing app bundle.")
    info = load_plist((bundle / "Info.plist").read_bytes(), label)
    require(isinstance(info, dict) and info.get("CFBundleIdentifier") == identifier
            and info.get("CFBundleShortVersionString") == version and info.get("CFBundleVersion") == build,
            f"{label}: incorrect bundle ID, version or build number.")
    embedded = bundle / "embedded.mobileprovision"
    require(embedded.is_file() and not embedded.is_symlink()
            and embedded.read_bytes() == (private / f"{BUNDLES[identifier]}.mobileprovision").read_bytes(),
            f"{label}: missing or unexpected embedded profile.")
    run(["codesign", "--verify", "--deep", "--strict", bundle], f"{label}: signature verification failed.")
    entitlements = run(["codesign", "-d", "--xml", "--entitlements", "-", bundle],
                       f"{label}: could not read signed entitlements.")
    validate_entitlements(load_plist(entitlements, label), identifier, label)
    with tempfile.TemporaryDirectory(dir=private) as tmp:
        prefix = Path(tmp) / "cert"
        run(["codesign", "-d", f"--extract-certificates={prefix}", bundle],
            f"{label}: could not read signing certificate.")
        leaf = Path(f"{prefix}0")
        require(leaf.is_file() and leaf.read_bytes() == (private / "leaf.der").read_bytes(),
                f"{label}: unexpected signing certificate.")


def verify_packaging(private, products, app, resources, version, build, stage):
    clip = app / "AppClips/CardBalClip.app"
    require(set(products.rglob("*.app")) == {app, clip} and not list(products.rglob("*.appex")),
            f"{stage}: expected exactly CardBal.app and its embedded CardBalClip.app.")
    require(not (app / "AppClips").is_symlink(), f"{stage}: unexpected AppClips directory link.")
    verify_bundle(private, app, APP, version, build, stage)
    verify_bundle(private, clip, CLIP, version, build, stage)
    # Compare the packaged config with the same build-time files the existing
    # iOS CI setup produces. Do not print any config values or their digests.
    firebase = "GoogleService-Info.plist"
    octopus = "OctopusEnquiryConfig.plist"
    for name in (firebase, octopus):
        prepared, packaged = resources / name, app / name
        require(not packaged.is_symlink() and prepared.is_file() == packaged.is_file() and (not prepared.is_file()
                or prepared.read_bytes() == packaged.read_bytes()), f"{stage}: {name} differs from CI config.")
        require(not (clip / name).exists(), f"{stage}: host configuration unexpectedly bundled in the Clip.")
    require((app / octopus).is_file(), f"{stage}: missing Octopus build configuration.")
    print(f"{stage}: App + Clip signing, relationship, version and build-time config verified.")


def verify_archive_symbols(archive, app):
    """Require the host and nested Clip's dSYMs to match the archived executables."""
    def uuids(path, label):
        output = run(["xcrun", "dwarfdump", "--uuid", path], f"Archive {label}: could not read binary UUIDs.")
        return set(re.findall(rb"^UUID: (" + UUID.pattern.encode() + rb") \(([^)]+)\) ",
                              output.upper(), re.M))

    for bundle in (app, app / "AppClips/CardBalClip.app"):
        executable = bundle.stem
        symbols = archive / "dSYMs" / f"{bundle.name}.dSYM"
        dwarf = symbols / "Contents/Resources/DWARF" / executable
        binary = bundle / executable
        require(symbols.is_dir() and not symbols.is_symlink() and dwarf.is_file()
                and not dwarf.is_symlink() and dwarf.stat().st_size > 0,
                f"Archive {executable}: missing or empty dSYM.")
        require(binary.is_file() and not binary.is_symlink(), f"Archive {executable}: missing executable.")
        expected = uuids(binary, executable)
        require(expected and expected == uuids(dwarf, executable),
                f"Archive {executable}: dSYM UUIDs do not match the executable.")
    print("Archive: CardBal and CardBalClip dSYMs verified.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("stage", choices=("prepare", "configure", "archive", "export"))
    parser.add_argument("private", type=Path)
    args = parser.parse_args()
    private = args.private
    try:
        if args.stage == "prepare":
            decode_input("IOS_CERTIFICATE_P12_BASE64", private / "distribution.p12")
            decode_input("IOS_PROVISION_PROFILE_BASE64", private / "app.mobileprovision")
        elif args.stage == "configure":
            configure(private, private / "signing.keychain-db", validate_only=os.environ["IOS_VALIDATE_ONLY"] == "true")
        else:
            if args.stage == "archive":
                archive = private / "CardBal.xcarchive"
                products = archive / "Products"
                app = products / "Applications/CardBal.app"
            else:
                products = private / "unpacked/Payload"
                app = products / "CardBal.app"
                ipa = private / "export/CardBal.ipa"
                require(set(ipa.parent.glob("*.ipa")) == {ipa}, "Export: expected exactly CardBal.ipa.")
                run(["/usr/bin/ditto", "-x", "-k", ipa, products.parent], "Export: could not unpack CardBal.ipa.")
            verify_packaging(private, products, app, Path("ios/CardBal/Resources"), os.environ["RELEASE_VERSION"],
                             os.environ["IOS_BUILD_NUMBER"], args.stage.capitalize())
            if args.stage == "archive":
                verify_archive_symbols(archive, app)
    except SigningError as error:
        print(f"iOS signing: {error}", file=sys.stderr)
        return 1
    except (OSError, KeyError):
        print(f"iOS signing: required input or tool unavailable during {args.stage}.", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
