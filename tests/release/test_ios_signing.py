"""Synthetic profiles and mocked Apple tools; no credentials or store calls."""

import base64
import contextlib
import copy
import hashlib
import io
import os
import plistlib
import shutil
import subprocess
import sys
from datetime import datetime, timedelta
from pathlib import Path
import tempfile
import unittest
from unittest import mock

from tools.release import ios_signing as signing

ROOT = Path(__file__).resolve().parents[2]
NOW = datetime(2040, 1, 1)
APP_UUID = "11111111-2222-4444-8888-aaaaaaaaaaaa"
CLIP_UUID = "22222222-2222-4444-8888-bbbbbbbbbbbb"
LEAF = b"mock distribution leaf, not a real certificate"
OTHER = b"different mock distribution leaf"
SHA1 = hashlib.sha1(LEAF).hexdigest().upper()
SHA256 = hashlib.sha256(LEAF).hexdigest().upper()


def profile(bundle, cert=LEAF):
    entitlements = {
        "application-identifier": signing.qualified(bundle), signing.TEAM_ENT: signing.TEAM,
        "get-task-allow": False, "beta-reports-active": True,
    }
    if bundle == signing.APP:
        entitlements[signing.ASSOCIATED] = [signing.qualified(signing.CLIP)]
    else:
        entitlements.update({signing.PARENT: [signing.qualified(signing.APP)], signing.ON_DEMAND: True})
    return {
        "UUID": APP_UUID if bundle == signing.APP else CLIP_UUID,
        "TeamIdentifier": [signing.TEAM], "ApplicationIdentifierPrefix": [signing.TEAM],
        "Platform": ["iOS"], "ExpirationDate": NOW + timedelta(days=5),
        "Entitlements": entitlements, "DeveloperCertificates": [cert],
    }


class Profiles(unittest.TestCase):
    def test_accepts_only_exact_distribution_profiles(self):
        for bundle, uuid in ((signing.APP, APP_UUID), (signing.CLIP, CLIP_UUID)):
            self.assertEqual(signing.validate_profile(profile(bundle), bundle, NOW), (uuid, [LEAF]))
        app = profile(signing.APP)
        for patch in (
            {"TeamIdentifier": ["WRONG"]}, {"ApplicationIdentifierPrefix": ["WRONG"]},
            {"Platform": ["OSX"]}, {"ProvisionedDevices": []}, {"ProvisionsAllDevices": True},
            {"ExpirationDate": NOW}, {"ExpirationDate": "future"}, {"DeveloperCertificates": []},
            {"UUID": "../../should-not-be-used"},
        ):
            with self.subTest(keys=patch.keys()), self.assertRaises(signing.SigningError):
                signing.validate_profile(app | patch, signing.APP, NOW)
        for patch in (
            {"get-task-allow": True}, {"beta-reports-active": False}, {signing.TEAM_ENT: "wrong"},
            {"application-identifier": signing.qualified("ad.neko.*")}, {signing.ASSOCIATED: []},
            {signing.ASSOCIATED: [signing.qualified(signing.CLIP), "other"]},
        ):
            with self.subTest(keys=patch.keys()), self.assertRaises(signing.SigningError):
                signing.validate_profile(app | {"Entitlements": app["Entitlements"] | patch}, signing.APP, NOW)
        clip = profile(signing.CLIP)
        for patch in ({signing.PARENT: [signing.qualified(signing.CLIP)]}, {signing.ON_DEMAND: False},
                      {signing.PARENT: [signing.qualified(signing.APP), "other"]}):
            with self.subTest(keys=patch.keys()), self.assertRaises(signing.SigningError):
                signing.validate_profile(clip | {"Entitlements": clip["Entitlements"] | patch}, signing.CLIP, NOW)
        with self.assertRaises(signing.SigningError):
            signing.validate_profile(clip, signing.APP, NOW)

    def test_malformed_plist_and_base64_errors_are_generic(self):
        with self.assertRaisesRegex(signing.SigningError, "invalid plist"):
            signing.load_plist(b"<?xml version='1.0'?><plist><dict>canary", "Mock profile")
        with tempfile.TemporaryDirectory() as tmp, mock.patch.dict(os.environ, {"TEST_KEY": "!sensitive-not-base64"}):
            with self.assertRaisesRegex(signing.SigningError, r"^TEST_KEY is not valid base64\.$"):
                signing.decode_input("TEST_KEY", Path(tmp) / "test")


class Configure(unittest.TestCase):
    def setUp(self):
        tmp = self.enterContext(tempfile.TemporaryDirectory())
        self.private = Path(tmp)
        self.keychain = self.private / "signing.keychain-db"
        self.profiles = {bundle: profile(bundle) for bundle in signing.BUNDLES}
        self.identity = f'  1) {SHA1} "Apple Distribution: Fixture (7P8CLHDH5G)"\n     1 valid identities found\n'.encode()
        self.subject = b"subject=CN=Apple Distribution: Fixture,OU=7P8CLHDH5G,O=Fixture,C=US\n"
        self.out = self.enterContext(contextlib.redirect_stdout(io.StringIO()))
        self.enterContext(mock.patch.object(signing, "run", side_effect=self.apple_tools))
        self.enterContext(mock.patch.dict(os.environ, {"IOS_CLIP_PROVISION_PROFILE_BASE64": base64.b64encode(b"clip CMS fixture").decode()}))

    def apple_tools(self, args, message):
        if args[:3] == ["security", "cms", "-D"]:
            bundle = signing.APP if args[-1].name == "app.mobileprovision" else signing.CLIP
            return plistlib.dumps(self.profiles[bundle])
        if args[:2] == ["security", "find-identity"]:
            self.assertEqual(args[-1], self.keychain)
            return self.identity
        if args[:2] == ["openssl", "x509"]:
            self.assertIn("-checkend", args)
            self.assertEqual((self.private / "leaf.der").read_bytes(), LEAF)
            return self.subject
        self.fail(f"Unhandled mock operation {args[:2]}")

    def configure(self, validate_only=False):
        signing.configure(self.private, self.keychain, validate_only=validate_only)

    def test_manual_export_pins_two_distinct_profiles_and_one_leaf(self):
        self.configure()
        options = plistlib.loads((self.private / "ExportOptions.plist").read_bytes())
        self.assertEqual(options["provisioningProfiles"], {signing.APP: APP_UUID, signing.CLIP: CLIP_UUID})
        self.assertEqual(options["signingCertificate"], SHA1)
        self.assertEqual(options["method"], "app-store-connect")
        self.assertIs(options["manageAppVersionAndBuildNumber"], False)
        self.assertIs(options["testFlightInternalTestingOnly"], False)
        self.assertEqual(options["iCloudContainerEnvironment"], "Production")
        self.assertEqual(self.out.getvalue(), "")

    def test_absent_clip_stops_after_parent_diagnostic(self):
        os.environ.pop("IOS_CLIP_PROVISION_PROFILE_BASE64")
        with self.assertRaisesRegex(signing.SigningError, "IOS_CLIP_PROVISION_PROFILE_BASE64 is required"):
            self.configure(validate_only=True)
        self.assertEqual(self.out.getvalue().splitlines(), [
            "Parent profile matches imported Apple Distribution leaf (public SHA-256): " + SHA256,
        ])
        for file in ("app.uuid", "clip.uuid", "clip.mobileprovision", "ExportOptions.plist"):
            self.assertFalse((self.private / file).exists())

    def test_old_parent_can_only_identify_the_leaf_never_authorize_archive(self):
        del self.profiles[signing.APP]["Entitlements"][signing.ASSOCIATED]
        with self.assertRaisesRegex(signing.SigningError, "incorrect App Clip relationship"):
            self.configure(validate_only=True)
        self.assertIn(SHA256, self.out.getvalue())
        self.assertFalse((self.private / "ExportOptions.plist").exists())

    def test_parent_mismatch_never_prints_a_fingerprint(self):
        self.profiles[signing.APP]["DeveloperCertificates"] = [OTHER]
        with self.assertRaisesRegex(signing.SigningError, "Parent profile does not allow"):
            self.configure(validate_only=True)
        self.assertEqual(self.out.getvalue(), "")

    def test_non_kitta_and_missing_valid_identity_fail(self):
        self.subject = self.subject.replace(signing.TEAM.encode(), b"WRONGTEAM")
        with self.assertRaisesRegex(signing.SigningError, "for Kitta"):
            self.configure()
        self.identity = b"0 valid identities found"
        with self.assertRaisesRegex(signing.SigningError, "Expected one valid Apple Distribution identity"):
            self.configure()

    def test_clip_must_allow_the_same_leaf_and_have_distinct_uuid(self):
        self.profiles[signing.CLIP]["DeveloperCertificates"] = [OTHER]
        with self.assertRaisesRegex(signing.SigningError, "Clip profile does not allow"):
            self.configure()
        self.profiles[signing.CLIP]["DeveloperCertificates"] = [LEAF]
        self.profiles[signing.CLIP]["UUID"] = APP_UUID.upper()
        with self.assertRaisesRegex(signing.SigningError, "distinct UUIDs"):
            self.configure()


class PackageAudit(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.resources = self.root / "Resources"
        self.resources.mkdir()
        self.products = self.root / "Products"
        self.app = self.products / "Applications/CardBal.app"
        self.clip = self.app / "AppClips/CardBalClip.app"
        self.clip.mkdir(parents=True)
        self.properties = {self.app: (signing.APP, LEAF), self.clip: (signing.CLIP, LEAF)}
        (self.root / "leaf.der").write_bytes(LEAF)
        for path, (identifier, _) in self.properties.items():
            (path / "Info.plist").write_bytes(plistlib.dumps({"CFBundleIdentifier": identifier,
                "CFBundleShortVersionString": "2.8.0", "CFBundleVersion": "1"}))
            payload = (identifier + " synthetic CMS").encode()
            (path / "embedded.mobileprovision").write_bytes(payload)
            (self.root / f"{signing.BUNDLES[identifier]}.mobileprovision").write_bytes(payload)
        self.entitlements = {path: copy.copy(profile(identifier)["Entitlements"])
                             for path, (identifier, _) in self.properties.items()}
        for name in ("OctopusEnquiryConfig.plist", "GoogleService-Info.plist"):
            (self.resources / name).write_bytes(b"synthetic config")
            (self.app / name).write_bytes(b"synthetic config")
        self.enterContext(contextlib.redirect_stdout(io.StringIO()))
        self.enterContext(mock.patch.object(signing, "run", side_effect=self.codesign))

    def codesign(self, args, message):
        path = args[-1]
        if args[:4] == ["codesign", "--verify", "--deep", "--strict"]:
            return b""
        if args[:5] == ["codesign", "-d", "--xml", "--entitlements", "-"]:
            return plistlib.dumps(self.entitlements[path])
        if args[2].startswith("--extract-certificates="):
            Path(args[2].split("=", 1)[1] + "0").write_bytes(self.properties[path][1])
            return b""
        self.fail("Unexpected signing command")

    def audit(self, stage="Archive"):
        signing.verify_packaging(self.root, self.products, self.app, self.resources, "2.8.0", "1", stage)

    def test_both_stages_require_exactly_the_embedded_bundles(self):
        self.audit()
        self.audit("Export")
        extra = self.products / "Extra.app"
        extra.mkdir()
        with self.assertRaisesRegex(signing.SigningError, "expected exactly"):
            self.audit()
        extra.rmdir()
        self.clip.rename(self.app / "MovedClip.app")
        with self.assertRaisesRegex(signing.SigningError, "expected exactly"):
            self.audit("Export")

    def test_export_rejects_substituted_profile_and_leaf(self):
        (self.clip / "embedded.mobileprovision").write_bytes((self.app / "embedded.mobileprovision").read_bytes())
        with self.assertRaisesRegex(signing.SigningError, "unexpected embedded profile"):
            self.audit("Export")
        (self.clip / "embedded.mobileprovision").write_bytes((self.root / "clip.mobileprovision").read_bytes())
        self.properties[self.clip] = (signing.CLIP, OTHER)
        with self.assertRaisesRegex(signing.SigningError, "unexpected signing certificate"):
            self.audit("Export")

    def test_signed_clip_relationship_and_config_checked(self):
        self.entitlements[self.clip][signing.PARENT] = []
        with self.assertRaisesRegex(signing.SigningError, "incorrect App Clip relationship"):
            self.audit()
        self.entitlements[self.clip] = profile(signing.CLIP)["Entitlements"]
        (self.app / "GoogleService-Info.plist").unlink()
        with self.assertRaisesRegex(signing.SigningError, "differs from CI config"):
            self.audit()


class ArchiveSymbols(unittest.TestCase):
    def setUp(self):
        self.archive = Path(self.enterContext(tempfile.TemporaryDirectory())) / "CardBal.xcarchive"
        self.app = self.archive / "Products/Applications/CardBal.app"
        self.clip = self.app / "AppClips/CardBalClip.app"
        self.clip.mkdir(parents=True)
        self.outputs = {}
        self.dwarfs = {}
        for bundle, uuid in ((self.app, APP_UUID), (self.clip, CLIP_UUID)):
            binary = bundle / bundle.stem
            dwarf = self.archive / "dSYMs" / f"{bundle.name}.dSYM/Contents/Resources/DWARF" / bundle.stem
            dwarf.parent.mkdir(parents=True)
            for path in (binary, dwarf):
                path.write_bytes(b"mock Mach-O bytes")
                self.outputs[path] = f"UUID: {uuid} (arm64) {path}\n".encode()
            self.dwarfs[bundle.stem] = dwarf
        self.enterContext(contextlib.redirect_stdout(io.StringIO()))
        self.enterContext(mock.patch.object(signing, "run", side_effect=self.dwarfdump))

    def dwarfdump(self, args, message):
        self.assertEqual(args[:3], ["xcrun", "dwarfdump", "--uuid"])
        return self.outputs[args[-1]]

    def test_requires_both_dsyms(self):
        signing.verify_archive_symbols(self.archive, self.app)
        for name, dwarf in self.dwarfs.items():
            with self.subTest(name=name):
                dwarf.unlink()
                with self.assertRaisesRegex(signing.SigningError, f"{name}: missing or empty dSYM"):
                    signing.verify_archive_symbols(self.archive, self.app)
                dwarf.write_bytes(b"")
                with self.assertRaisesRegex(signing.SigningError, f"{name}: missing or empty dSYM"):
                    signing.verify_archive_symbols(self.archive, self.app)
                dwarf.write_bytes(b"mock Mach-O bytes")

    def test_rejects_wrong_dsym_identity(self):
        self.outputs[self.dwarfs["CardBalClip"]] = f"UUID: {APP_UUID} (arm64) wrong.app.dSYM\n".encode()
        with self.assertRaisesRegex(signing.SigningError, "CardBalClip: dSYM UUIDs do not match"):
            signing.verify_archive_symbols(self.archive, self.app)


class CIContract(unittest.TestCase):
    def test_either_existing_output_stops_before_touching_signing_inputs(self):
        root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        (root / "tools/release").mkdir(parents=True)
        (root / "private").mkdir()
        (root / "build/ios/export").mkdir(parents=True)
        shutil.copyfile(ROOT / "tools/release/ios_archive.sh", root / "tools/release/ios_archive.sh")
        env = {"PATH": "/usr/bin:/bin", "GITHUB_ACTIONS": "true", "RUNNER_TEMP": str(root / "private"),
               "RELEASE_VERSION": "2.8.0", "IOS_BUILD_NUMBER": "1", "IOS_VALIDATE_ONLY": "false",
               "IOS_CERTIFICATE_PASSWORD": "mock", "IOS_CERTIFICATE_P12_BASE64": "mock",
               "IOS_PROVISION_PROFILE_BASE64": "mock", "IOS_CLIP_PROVISION_PROFILE_BASE64": "mock"}
        for relative in ("build/ios/CardBal.xcarchive", "build/ios/export/CardBal.ipa"):
            path = root / relative
            for symlink in (False, True):
                with self.subTest(path=relative, symlink=symlink):
                    if symlink:
                        path.symlink_to(root / "nonexistent-output")
                    else:
                        path.write_bytes(b"pre-existing output")
                    result = subprocess.run(["bash", "tools/release/ios_archive.sh"], cwd=root, env=env,
                                            capture_output=True, text=True)
                    self.assertEqual(result.returncode, 1, result.stderr)
                    self.assertIn(f"output already exists: {relative}", result.stderr)
                    self.assertEqual(list((root / "private").iterdir()), [])
                    self.assertTrue(path.is_symlink() if symlink else path.read_bytes() == b"pre-existing output")
                    path.unlink()

    def test_missing_clip_real_shell_stops_without_build_and_cleans_up(self):
        root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        (root / "tools/release").mkdir(parents=True)
        for name in ("ios_archive.sh", "ios_signing.py"):
            shutil.copyfile(ROOT / "tools/release" / name, root / "tools/release" / name)
        for name in ("bin", "home", "private"):
            (root / name).mkdir()
        stub = f"""#!{sys.executable}
import os, sys
from pathlib import Path
name = Path(sys.argv[0]).name
args = sys.argv[1:]
with open(os.environ["FAKE_TRACE"], "a") as trace:
    trace.write(name + " " + args[0] + "\\n")
if name == "security":
    if args[0] == "list-keychains" and "-s" not in args:
        print('"/fixture/login.keychain-db"')
    elif args[0] == "create-keychain":
        Path(args[-1]).touch()
    elif args[0] == "cms":
        sys.stdout.buffer.write(Path(args[-1]).read_bytes())
    elif args[0] == "find-identity":
        print('  1) {SHA1} "Apple Distribution: Fixture (7P8CLHDH5G)"')
    elif args[0] == "import":
        print("simulated-tool-output-must-not-leak")
elif name == "openssl":
    print("subject=CN=Apple Distribution: Fixture,OU=7P8CLHDH5G,O=Fixture,C=US")
else:
    sys.exit(99)
"""
        for name in ("security", "openssl", "xcodebuild"):
            path = root / "bin" / name
            path.write_text(stub)
            path.chmod(0o700)
        env = {"PATH": f"{root / 'bin'}:{Path(sys.executable).parent}:/usr/bin:/bin", "HOME": str(root / "home"),
               "GITHUB_ACTIONS": "true", "RUNNER_TEMP": str(root / "private"), "RELEASE_VERSION": "2.8.0",
               "IOS_BUILD_NUMBER": "1", "IOS_VALIDATE_ONLY": "true", "FAKE_TRACE": str(root / "trace"),
               "IOS_CERTIFICATE_PASSWORD": "synthetic-password",
               "IOS_CERTIFICATE_P12_BASE64": base64.b64encode(b"synthetic-P12").decode(),
               "IOS_PROVISION_PROFILE_BASE64": base64.b64encode(plistlib.dumps(profile(signing.APP))).decode()}
        result = subprocess.run(["bash", "tools/release/ios_archive.sh"], cwd=root, env=env,
                                capture_output=True, text=True)
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn(SHA256, result.stdout)
        self.assertIn("IOS_CLIP_PROVISION_PROFILE_BASE64 is required", result.stderr)
        for canary in (SHA1, APP_UUID, "synthetic-password", "simulated-tool-output-must-not-leak"):
            self.assertNotIn(canary, result.stdout + result.stderr)
        commands = (root / "trace").read_text()
        self.assertIn("security find-identity", commands)
        self.assertIn("security delete-keychain", commands)
        self.assertNotIn("xcodebuild", commands)
        self.assertFalse((root / "build").exists())
        self.assertEqual(list((root / "private").iterdir()), [])
        self.assertEqual(list((root / "home").iterdir()), [])

    def test_dispatch_gates_and_secret_scope(self):
        workflow = (ROOT / ".github/workflows/testflight.yml").read_text()
        self.assertIn("permissions:\n  contents: write", workflow)
        self.assertIn("concurrency:\n  group: cardbal-stores\n  cancel-in-progress: false", workflow)
        self.assertIn("if: github.ref == 'refs/heads/master' || github.ref == 'refs/heads/release/ios-2.8.2'", workflow)
        bump = workflow.split("name: Bump closed version in repository", 1)[1].split("\n      - ", 1)[0]
        self.assertIn("if: github.ref == 'refs/heads/master' && steps.build.outputs.version_bumped == 'true'", bump)
        self.assertIn("git push origin HEAD:master", bump)
        self.assertEqual(workflow.count("git push"), 1)
        self.assertIn("--allow-bump", workflow)
        self.assertEqual(workflow.count("secrets.IOS_CLIP_PROVISION_PROFILE_BASE64"), 1)
        self.assertEqual(workflow.count("secrets.IOS_VALIDATION_PARENT_PROFILE_BASE64"), 1)
        self.assertNotIn("secrets.IOS_PROVISION_PROFILE_BASE64", workflow)
        steps = workflow.split("\n      - ")
        names = [step.split("\n", 1)[0] for step in steps]
        archive_index = names.index("name: Archive and export signed iOS app")
        archive = steps[archive_index]
        self.assertIn("IOS_VALIDATE_ONLY: 'false'", archive)
        self.assertIn("IOS_PROVISION_PROFILE_BASE64: ${{ secrets.IOS_VALIDATION_PARENT_PROFILE_BASE64 }}", archive)
        self.assertIn("IOS_CLIP_PROVISION_PROFILE_BASE64: ${{ secrets.IOS_CLIP_PROVISION_PROFILE_BASE64 }}", archive)
        self.assertIn("IOS_BUILD_NUMBER: ${{ steps.build.outputs.ios_build }}", archive)
        self.assertIn("run: bash tools/release/ios_archive.sh", archive)
        # The station catalog is compiled and tests pass before signing starts.
        for earlier in ("run: xcodebuild -version", "name: Compile pinned station catalog",
                        "name: Test shared tools and Swift readers"):
            self.assertLess(names.index(earlier), archive_index)
        later = workflow.split("name: Archive and export signed iOS app", 1)[1]
        self.assertLess(later.index("uses: actions/upload-artifact"), later.index("name: Upload to TestFlight"))
        self.assertIn("build/ios/export/CardBal.ipa\n            build/ios/CardBal.xcarchive/dSYMs\n"
                      "          if-no-files-found: error", later)
        self.assertTrue(workflow.rstrip().endswith(
            "name: Remove local iOS build outputs\n        if: ${{ always() }}\n        run: rm -rf -- build/ios"))

    def test_script_audits_before_staging_and_keeps_config_out_of_xcode_env(self):
        script = (ROOT / "tools/release/ios_archive.sh").read_text()
        sequence = ["ios_signing configure", "unset IOS_CLIP_PROVISION_PROFILE_BASE64",
                    "bash ci_scripts/ci_post_clone.sh", "unset FIREBASE_GOOGLE_SERVICE_INFO_PLIST_BASE64 OCTOPUS_ENQUIRY_BASE_URL",
                    'CARDBAL_PROVISIONING_PROFILE=', 'CARDBAL_CLIP_PROVISIONING_PROFILE=',
                    "ios_signing archive", "-exportArchive", "ios_signing export",
                    '# Only the production path', 'mv "$private_dir/export/CardBal.ipa"']
        offsets = [script.index(item) for item in sequence]
        self.assertEqual(offsets, sorted(offsets))
        project = (ROOT / "CardBal.xcodeproj/project.pbxproj").read_text()
        self.assertIn('"PROVISIONING_PROFILE_SPECIFIER[sdk=iphoneos*]" = "$(CARDBAL_CLIP_PROVISIONING_PROFILE)";', project)
        self.assertIn('PROVISIONING_PROFILE_SPECIFIER = "$(CARDBAL_PROVISIONING_PROFILE)";', project)
