#!/usr/bin/env python3
"""Regression tests for repository-wide version synchronization rules."""

from __future__ import annotations

import copy
import hashlib
import io
import json
import re
import stat
import subprocess
import sys
import tarfile
import tempfile
import unittest
import zipfile
from pathlib import Path
from typing import Any, Mapping
from unittest import mock

PROJECT_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(PROJECT_ROOT / "scripts" / "internal" / "python"))

from wasmline_tools import toolchain_lock
from wasmline_tools import versions as sync_version
from wasmline_tools.aot import catalog, lock, metadata, profiles
from wasmline_tools.aot import sync as aot_sync
from wasmline_tools.support import text as text_support
from wasmline_tools.version_rules import apply_rules, file_specs, wasmtime_code


class LockedReleaseClient:
    """Reconstructs GitHub release responses from checked-in lock data."""

    def __init__(self, lock: Mapping[str, Any]) -> None:
        self.releases: dict[str, dict[str, Any]] = {}
        tools = lock["tools"]
        for tool in tools:
            assets = [
                {
                    "id": asset["assetId"],
                    "name": asset["archiveName"],
                    "size": asset["size"],
                    "updated_at": asset["updatedAt"],
                    "browser_download_url": asset["downloadUrl"],
                    "digest": "sha256:" + asset["sha256"],
                }
                for asset in tool["assets"]
            ]
            self.releases[tool["repository"]] = {
                "id": tool["releaseId"],
                "tag_name": tool["releaseTag"],
                "draft": False,
                "assets": assets,
            }

    def get_release(self, repository: str, tag: str) -> Mapping[str, Any]:
        release = copy.deepcopy(self.releases[repository])
        if release["tag_name"] != tag:
            raise AssertionError(f"Unexpected release tag for {repository}: {tag}")
        return release


class FixedAotMetadataResolver:
    """Returns deterministic metadata for one synthetic fork distribution."""

    def __init__(self, distribution: str) -> None:
        self.distribution = distribution
        self.requested: list[str] = []

    def resolve(self, distribution_version: str) -> metadata.ResolvedAotDistribution:
        self.requested.append(distribution_version)
        if distribution_version != self.distribution:
            raise AssertionError(f"Unexpected AOT distribution: {distribution_version}")
        assets = []
        for build_host in metadata.AOT_COMPILER_BUILD_HOSTS:
            extension = "zip" if build_host.endswith("windows") else "tar.gz"
            archive_format = "ZIP" if extension == "zip" else "TAR_GZ"
            asset_id = f"wasmtime-v{distribution_version}-{build_host}"
            archive_name = f"{asset_id}.{extension}"
            assets.append(
                {
                    "buildHost": build_host,
                    "distribution": "FULL",
                    "archiveFormat": archive_format,
                    "assetId": asset_id,
                    "archiveName": archive_name,
                    "downloadUrls": [
                        f"https://example.invalid/v{distribution_version}/{archive_name}"
                    ],
                    "archiveSha256": hashlib.sha256(archive_name.encode()).hexdigest(),
                    "archiveSize": 1024,
                    "executableRelativePath": (
                        f"{asset_id}/wasmtime.exe"
                        if build_host.endswith("windows")
                        else f"{asset_id}/wasmtime"
                    ),
                    "executableSha256": hashlib.sha256(asset_id.encode()).hexdigest(),
                }
            )
        return metadata.ResolvedAotDistribution(
            source_revision="b" * 40,
            compiler_assets=tuple(assets),
        )


def native_library_version_example(version: str) -> str:
    """Representative coordinates, Maven paths, and platform artifact names."""
    coordinates = tuple(
        f'implementation("io.github.crowforkotlin:{module}:{version}")'
        for module in ("wasmline", "wasmline-loader", "wasmline-engine-pulley", "wasmline-engine-cranelift")
    )
    artifacts = tuple(
        f"wasmline-engine-pulley-jvm-{version}{suffix}"
        for suffix in (
            ".jar",
            ".module",
            "-linux-x86_64.jar",
            "-linux-aarch64.jar",
            "-darwin-aarch64.jar",
            "-darwin-x86_64.jar",
            "-windows-x86_64.jar",
            "-linux-x86_64",
        )
    )
    return "\n".join(
        (
            *coordinates,
            *artifacts,
            f"~/.m2/repository/io/github/crowforkotlin/wasmline-engine-pulley-jvm/{version}/",
            f'"version": "{version}"',
        )
    )


class SyncVersionTest(unittest.TestCase):
    """Checks that the manifest and all managed version targets stay aligned."""

    @staticmethod
    def render_managed_files(versions: dict[str, str]) -> dict[str, str]:
        """Applies all rules for each path in declaration order."""
        rendered: dict[str, str] = {}
        for spec in file_specs():
            path = sync_version.PROJECT_ROOT / spec.path
            rendered.setdefault(spec.path, path.read_text(encoding="utf-8"))
            rendered[spec.path] = apply_rules(rendered[spec.path], spec, versions)
        return rendered

    def test_all_managed_files_exist(self) -> None:
        """Every rule must point to a source or documentation file."""
        self.assertTrue(sync_version.MANIFEST_PATH.is_file())
        self.assertEqual(sync_version.PROJECT_ROOT / "versions.json", sync_version.MANIFEST_PATH)
        self.assertFalse((sync_version.PROJECT_ROOT / "scripts" / "versions.json").exists())
        self.assertTrue((sync_version.PROJECT_ROOT / "scripts/wasmline").is_file())
        for spec in file_specs():
            self.assertTrue(
                (sync_version.PROJECT_ROOT / spec.path).is_file(),
                msg=f"Missing managed file: {spec.path}",
            )

    def test_active_wasmtime_versions_appear_only_in_managed_files(self) -> None:
        """The active runtime and release versions must not leak into independent fixtures."""
        versions = dict(sync_version.load_manifest()["versions"])
        active_version = versions["wasmtime_version"]
        result = subprocess.run(
            ["git", "grep", "-l", "-F", active_version, "--", "."],
            cwd=sync_version.PROJECT_ROOT,
            check=False,
            capture_output=True,
            text=True,
        )
        self.assertIn(result.returncode, (0, 1), msg=result.stderr)

        versions["wasmtime_version"] = "99.8.7"
        versions["wasmtime_release_version"] = "99.8.7.6"
        rendered = self.render_managed_files(versions)
        managed_paths = {
            path
            for path, content in rendered.items()
            if content != (sync_version.PROJECT_ROOT / path).read_text(encoding="utf-8")
        }
        manifest_path = sync_version.MANIFEST_PATH.relative_to(sync_version.PROJECT_ROOT).as_posix()
        lock_path = toolchain_lock.LOCK_PATH.relative_to(sync_version.PROJECT_ROOT).as_posix()
        aot_lock_path = catalog.AOT_LOCK_PATH.relative_to(sync_version.PROJECT_ROOT).as_posix()
        public_catalog_path = catalog.PUBLIC_CATALOG_PATH.relative_to(
            sync_version.PROJECT_ROOT
        ).as_posix()
        packaged_public_catalog_path = catalog.PACKAGED_PUBLIC_CATALOG_PATH.relative_to(
            sync_version.PROJECT_ROOT
        ).as_posix()
        aot_compatibility_reference_path = ".agents/skills/wasmline/references/aot-compatibility.md"
        self.assertNotIn(aot_compatibility_reference_path, rendered)
        allowed_paths = managed_paths | {
            manifest_path,
            lock_path,
            aot_lock_path,
            public_catalog_path,
            packaged_public_catalog_path,
            aot_compatibility_reference_path,
        }
        unexpected_paths = sorted(set(result.stdout.splitlines()) - allowed_paths)

        self.assertEqual(
            [],
            unexpected_paths,
            msg=(
                "The active Wasmtime version is duplicated outside version-managed files: "
                + ", ".join(unexpected_paths)
            ),
        )

    def test_rules_render_all_project_versions(self) -> None:
        """Synthetic values must reach project, sample, CLI, and docs targets."""
        versions = {
            "wasmline_version": "9.8.7",
            "sample_plugin_version": "6.5.4",
            "wasmtime_version": "99.8.7",
            "wasmtime_release_version": "99.8.7.6",
            "wasm_tools_version": "8.7.6",
            "wit_bindgen_version": "7.6.5",
            "kotlin_version": "9.9.9",
            "ktlint_version": "7.6.5",
            "ktlint_sha256": "0" * 64,
            "dokka_version": "8.8.8",
            "kotlin_min_version": "9.8.0-RC1",
            "agp_version": "9.9.9",
            "gradle_version": "8.8.8",
            "zig_version": "9.9.9",
            "jbr_version": "99",
        }

        rendered = self.render_managed_files(versions)
        rendered_paths = {
            path
            for path, updated in rendered.items()
            if updated != (sync_version.PROJECT_ROOT / path).read_text(encoding="utf-8")
        }

        expected_paths = {
            "wasmline-plugin-test/build.gradle.kts",
            "gradle/gradle-daemon-jvm.properties",
            "samples/multiplatform-app/plugins/kotlin-service/build.gradle.kts",
            "gradle/libs.versions.toml",
            "fumadocs/content/docs/installation.mdx",
            "fumadocs/content/docs/installation.zh.mdx",
            "fumadocs/content/docs/(reference)/(repository-development)/building-from-source.mdx",
            "fumadocs/content/docs/(reference)/(repository-development)/building-from-source.zh.mdx",
            "fumadocs/content/docs/(reference)/(repository-development)/(runtime)/architecture.mdx",
            "fumadocs/content/docs/(reference)/(repository-development)/(runtime)/architecture.zh.mdx",
            "fumadocs/content/docs/(reference)/(repository-development)/(plugin)/component-service.mdx",
            "fumadocs/content/docs/(reference)/(repository-development)/(plugin)/component-service.zh.mdx",
            "samples/multiplatform-app/run-ios.sh",
            "wasmline-build-logic/app/src/main/kotlin/wasmline.engine.gradle.kts",
            ".github/workflows/release.yml",
        }
        self.assertTrue(expected_paths.issubset(rendered_paths))

    def test_manifest_has_all_required_keys(self) -> None:
        """The manifest must contain every version consumed by the rules."""
        manifest = sync_version.load_manifest()["versions"]
        for key in sync_version.REQUIRED_KEYS:
            self.assertIn(key, manifest)

    def test_synthetic_values_update_newly_managed_targets(self) -> None:
        """New runtime, sample, guide, and synchronizer targets use the right keys."""
        versions = {
            "wasmline_version": "9.8.7",
            "sample_plugin_version": "6.5.4",
            "wasmtime_version": "99.8.7",
            "wasmtime_release_version": "99.8.7.6",
            "wasm_tools_version": "8.7.6",
            "wit_bindgen_version": "7.6.5",
            "kotlin_version": "9.9.9",
            "ktlint_version": "7.6.5",
            "ktlint_sha256": "0" * 64,
            "dokka_version": "8.8.8",
            "kotlin_min_version": "9.8.0-RC1",
            "agp_version": "9.9.9",
            "gradle_version": "8.8.8",
            "zig_version": "9.9.9",
            "jbr_version": "99",
        }

        expected_fragments = {
            "gradle/libs.versions.toml": 'dokka = "8.8.8"',
            "gradle/wrapper/gradle-wrapper.properties": "gradle-8.8.8-bin.zip",
            "samples/minimal-raw-export/gradle/wrapper/gradle-wrapper.properties":
                "gradle-8.8.8-bin.zip",
            "samples/minimal-service/gradle/wrapper/gradle-wrapper.properties":
                "gradle-8.8.8-bin.zip",
            ".agents/skills/wasmline/references/development-guide.md": "The pre-check also reports Zig 9.9.9",
            "wasmline-build-logic/app/src/main/kotlin/wasmline.engine.gradle.kts":
                "JavaLanguageVersion.of(99)",
            "samples/multiplatform-app/run-ios.sh": "v99.8.7.6",
            "gradle/gradle-daemon-jvm.properties": "toolchainVersion=99",
            "samples/multiplatform-app/sample-apps/multiplatform/desktopApp/build.gradle.kts":
                "JavaLanguageVersion.of(99)",
            "samples/multiplatform-app/sample-apps/multiplatform/shared/src/desktopMain/Requirement.md":
                "JBR 99",
            "wasmline/src/jvmTest/kotlin/crow/wasmline/test/wasmtime/NativeWasmtimeIntegrationTest.kt":
                'assertEquals("99.8.7", capabilities.wasmtimeVersion)',
            "wasmline-cli/src/test/kotlin/crow/wasmline/cli/ComponentCliIntegrationTest.kt":
                'File(compileRoot, "cli-compile-6.5.4")',
            "samples/multiplatform-app/plugins/component-package/README.md":
                "wasmline/output/crow.wasmline.component.fixture-6.5.4/",
            "ROADMAP.md": "Wasmtime C-API integration (Wasmline Wasmtime 99.8.7)",
            "ROADMAP_zh.md": "Wasmtime C-API 集成（Wasmline Wasmtime 99.8.7）",
        }

        rendered = self.render_managed_files(versions)
        for path, fragment in expected_fragments.items():
            self.assertIn(fragment, rendered[path], msg=f"Missing rendered value in {path}")

    def test_sample_versions_update_manifests_selectors_and_output_paths(self) -> None:
        """Sample manifests and consumers stay synchronized."""
        versions = {
            "wasmline_version": "9.8.7",
            "sample_plugin_version": "6.5.4",
            "wasmtime_version": "99.8.7",
            "wasmtime_release_version": "99.8.7.6",
            "wasm_tools_version": "8.7.6",
            "wit_bindgen_version": "7.6.5",
            "kotlin_version": "9.9.9",
            "ktlint_version": "7.6.5",
            "ktlint_sha256": "0" * 64,
            "dokka_version": "8.8.8",
            "kotlin_min_version": "9.8.0-RC1",
            "agp_version": "9.9.9",
            "gradle_version": "8.8.8",
            "zig_version": "9.9.9",
            "jbr_version": "99",
        }
        rendered = self.render_managed_files(versions)

        manifest_paths = (
            "samples/multiplatform-app/plugins/kotlin-service/build.gradle.kts",
            "samples/multiplatform-app/plugins/raw-export/build.gradle.kts",
            "samples/multiplatform-app/plugins/kotlin-component-service/build.gradle.kts",
            "samples/multiplatform-app/plugins/kotlin-component-export/build.gradle.kts",
            "samples/multiplatform-app/plugins/component-package/build.gradle.kts",
        )
        for path in manifest_paths:
            self.assertIn('version = "6.5.4"', rendered[path], msg=path)

        output_paths = (
            "samples/multiplatform-app/sample-apps/android/build.gradle.kts",
            "samples/multiplatform-app/sample-apps/application/build.gradle.kts",
            "samples/multiplatform-app/sample-apps/multiplatform/androidApp/build.gradle.kts",
            "samples/multiplatform-app/sample-apps/multiplatform/desktopApp/build.gradle.kts",
            "samples/multiplatform-app/sample-apps/multiplatform/webApp/build.gradle.kts",
            "samples/multiplatform-app/README.md",
            "samples/multiplatform-app/sample-apps/README.md",
            "samples/multiplatform-app/plugins/component-package/README.md",
        )
        for path in output_paths:
            self.assertIn("wasmline/output/", rendered[path], msg=path)
            self.assertIn("-6.5.4", rendered[path], msg=path)

    def test_rules_compose_for_files_with_multiple_version_families(self) -> None:
        """JBR and project version rules must update the same file together."""
        versions = {
            "wasmline_version": "9.8.7",
            "sample_plugin_version": "6.5.4",
            "wasmtime_version": "99.8.7",
            "wasmtime_release_version": "99.8.7.6",
            "wasm_tools_version": "8.7.6",
            "wit_bindgen_version": "7.6.5",
            "kotlin_version": "9.9.9",
            "ktlint_version": "7.6.5",
            "ktlint_sha256": "0" * 64,
            "dokka_version": "8.8.8",
            "kotlin_min_version": "9.8.0-RC1",
            "agp_version": "9.9.9",
            "gradle_version": "8.8.8",
            "zig_version": "9.9.9",
            "jbr_version": "99",
        }
        rendered = self.render_managed_files(versions)

        plugin_test = rendered["wasmline-plugin-test/build.gradle.kts"]
        self.assertIn("JavaLanguageVersion.of(99)", plugin_test)
        self.assertIn('val testPluginVersion = "6.5.4"', plugin_test)
        self.assertIn(
            'version = "6.5.4"',
            rendered["samples/multiplatform-app/plugins/kotlin-service/build.gradle.kts"],
        )
        self.assertIn(
            "wasmline-engine-pulley-jvm-9.8.7.jar",
            rendered["docs/native-library-loading.md"],
        )

    def test_native_library_versions_preserve_artifacts_across_repeated_syncs(self) -> None:
        """Alpha/beta replacements retain classifiers and remain unchanged on a second sync."""
        spec = next(spec for spec in file_specs() if spec.path == "docs/native-library-loading.md")
        for previous in ("12.3.4", "12.3.4-alpha5", "12.3.4-beta1"):
            for target in ("9.8.7-alpha5", "9.8.7-beta2", "9.8.7"):
                with self.subTest(previous=previous, target=target):
                    versions = {"wasmline_version": target}
                    once = apply_rules(native_library_version_example(previous), spec, versions)
                    twice = apply_rules(once, spec, versions)
                    self.assertEqual(native_library_version_example(target), once)
                    self.assertEqual(once, twice)

    def test_native_library_versions_recover_repeated_prerelease_suffixes(self) -> None:
        """The next sync removes suffixes accumulated by the previous numeric-only rule."""
        spec = next(spec for spec in file_specs() if spec.path == "docs/native-library-loading.md")
        for previous in (
            "12.3.4-beta1-beta1",
            "12.3.4-beta1-beta1-beta1",
            "12.3.4-alpha5-alpha5",
            "12.3.4-alpha5-beta1",
        ):
            for target in ("9.8.7-beta2", "9.8.7"):
                with self.subTest(previous=previous, target=target):
                    rendered = apply_rules(
                        native_library_version_example(previous),
                        spec,
                        {"wasmline_version": target},
                    )
                    self.assertEqual(native_library_version_example(target), rendered)

    def test_toolchain_versions_update_external_component_tooling(self) -> None:
        """Toolchain versions must reach external build checks and guidance."""
        versions = {
            "wasmline_version": "9.8.7",
            "sample_plugin_version": "6.5.4",
            "wasmtime_version": "99.8.7",
            "wasmtime_release_version": "99.8.7.6",
            "wasm_tools_version": "8.7.6",
            "wit_bindgen_version": "7.6.5",
            "kotlin_version": "9.9.9",
            "ktlint_version": "7.6.5",
            "ktlint_sha256": "0" * 64,
            "dokka_version": "8.8.8",
            "kotlin_min_version": "9.8.0-RC1",
            "agp_version": "9.9.9",
            "gradle_version": "8.8.8",
            "zig_version": "9.9.9",
            "jbr_version": "99",
        }
        rendered = self.render_managed_files(versions)

        for fixture in ("c-component-service", "cpp-component-service"):
            build_script = f"samples/multiplatform-app/plugins/{fixture}/build.sh"
            self.assertIn('WIT_BINDGEN_VERSION="7.6.5"', rendered[build_script])
            self.assertIn('WASM_TOOLS_VERSION="8.7.6"', rendered[build_script])

    def test_component_tool_versions_do_not_rewrite_kotlin_sources(self) -> None:
        """Component CLI tool upgrades must not modify Kotlin source files."""
        versions = dict(sync_version.load_manifest()["versions"])
        versions["wasm_tools_version"] = "8.7.6"
        versions["wit_bindgen_version"] = "7.6.5"

        rendered = self.render_managed_files(versions)
        changed_kotlin = sorted(
            path
            for path, content in rendered.items()
            if path.endswith(".kt")
            and content != (sync_version.PROJECT_ROOT / path).read_text(encoding="utf-8")
        )

        self.assertEqual([], changed_kotlin)

    def test_checked_in_toolchain_lock_matches_manifest(self) -> None:
        """The packaged lock must derive from the current manifest versions."""
        versions = sync_version.load_manifest()["versions"]
        lock = toolchain_lock.load_lock()
        toolchain_lock.validate_lock(lock, versions)

    def test_manifest_contains_only_scalar_versions(self) -> None:
        """The version manifest must not contain the AOT catalog database."""
        manifest = sync_version.load_manifest()
        self.assertEqual({"versions"}, set(manifest))
        self.assertNotIn("aotCompatibility", manifest)

    def test_checked_in_aot_compatibility_lock_matches_public_catalog(self) -> None:
        """The generated AOT lock must exactly match the standalone catalog."""
        source = catalog.load_public_catalog()
        versions = sync_version.load_manifest()["versions"]
        expected = lock.render_lock(source, versions)

        self.assertEqual(expected, lock.load_lock())

    def test_aot_sync_and_check_use_the_standard_console_labels(self) -> None:
        """AOT maintenance commands use Console output and distinguish check mode."""
        with mock.patch.object(sys, "stdout", new_callable=io.StringIO) as stdout:
            self.assertEqual(0, aot_sync.sync_aot())
            self.assertEqual(0, aot_sync.check_aot())

        lines = stdout.getvalue().splitlines()
        self.assertEqual(2, len(lines))
        self.assertIn("OK", lines[0])
        self.assertIn("AOT sync", lines[0])
        self.assertIn("OK", lines[1])
        self.assertIn("AOT check", lines[1])

    def test_public_aot_catalog_matches_packaged_resource_and_versions(self) -> None:
        """The public catalog and packaged resource must be byte-identical."""
        source = catalog.load_public_catalog()
        versions = sync_version.load_manifest()["versions"]
        expected = catalog.render_public_catalog_text(source, versions)
        self.assertEqual(expected.encode("utf-8"), catalog.PUBLIC_CATALOG_PATH.read_bytes())
        self.assertEqual(
            catalog.PUBLIC_CATALOG_PATH.read_bytes(),
            catalog.PACKAGED_PUBLIC_CATALOG_PATH.read_bytes(),
        )

    def test_public_catalog_excludes_internal_profile_bindings(self) -> None:
        """The public catalog exposes generations without compiler or profile identities."""
        public = json.loads(catalog.PUBLIC_CATALOG_PATH.read_text(encoding="utf-8"))
        self.assertNotIn("profiles", public)
        self.assertNotIn("profileIdsByBackend", public["ranges"][0])

    def test_aot_release_history_is_append_only(self) -> None:
        """Published range records cannot be changed or removed during synchronization."""
        previous = lock.load_lock()
        generated = copy.deepcopy(previous)
        generated["releaseCatalog"]["ranges"][0]["wasmtimeDistributionVersion"] = "49.0.0.1"

        with self.assertRaisesRegex(
            catalog.AotCompatibilityError,
            "cannot be modified",
        ):
            lock.validate_append_only(previous, generated)

        generated = copy.deepcopy(previous)
        generated["releaseCatalog"]["currentWasmlineVersion"] = "0.9.0"
        with self.assertRaisesRegex(
            catalog.AotCompatibilityError,
            "current Wasmline version cannot move backward",
        ):
            lock.validate_append_only(previous, generated)

        generated = copy.deepcopy(previous)
        generated["releaseCatalog"]["ranges"][0]["aotGeneration"] = 2
        with self.assertRaisesRegex(
            catalog.AotCompatibilityError,
            "cannot be modified",
        ):
            lock.validate_append_only(previous, generated)

    def test_aot_source_rejects_generation_gaps_and_unknown_backends(self) -> None:
        """Generation numbering and backend names remain structurally complete."""
        source = copy.deepcopy(catalog.load_public_catalog())
        source["ranges"][0]["aotGeneration"] = 2
        with self.assertRaisesRegex(catalog.AotCompatibilityError, "without gaps"):
            catalog.validate_source(source, sync_version.load_manifest()["versions"])

        source = copy.deepcopy(catalog.load_public_catalog())
        source["ranges"][0]["changedBackends"].append("EXTRA")
        with self.assertRaisesRegex(catalog.AotCompatibilityError, "unknown backend"):
            catalog.validate_source(source, sync_version.load_manifest()["versions"])

        source = copy.deepcopy(catalog.load_public_catalog())
        source["ranges"][0]["changedBackends"].reverse()
        with self.assertRaisesRegex(catalog.AotCompatibilityError, "canonical backend order"):
            catalog.validate_source(source, sync_version.load_manifest()["versions"])

    def test_aot_sync_initializes_beta_history_and_preserves_it_on_promotion(self) -> None:
        """An initial beta can generate complete bindings and keep them in stable."""
        source = {
            "schemaVersion": 1,
            "currentWasmlineVersion": "12.3.4-beta1",
            "minimumSupportedWasmlineVersion": "12.3.4-beta1",
            "ranges": [
                {
                    "fromWasmlineVersion": "12.3.4-beta1",
                    "aotGeneration": 1,
                    "wasmtimeDistributionVersion": "5.6.7.2",
                    "changedBackends": ["CRANELIFT", "PULLEY"],
                }
            ],
        }
        versions = dict(sync_version.load_manifest()["versions"])
        versions.update(
            wasmline_version="12.3.4-beta1",
            wasmtime_version="5.6.7",
            wasmtime_release_version="5.6.7.2",
        )
        resolver = FixedAotMetadataResolver("5.6.7.2")
        resolved_metadata = aot_sync.prepare_metadata_for_catalog(source, {}, resolver)
        generated = lock.render_lock(source, versions, resolved_metadata)
        lock.validate_lock_against_source(generated, source, versions)

        self.assertEqual(["5.6.7.2"], resolver.requested)
        self.assertEqual(2, len(generated["profiles"]))
        self.assertEqual(5, len(generated["compilerAssets"]))
        self.assertEqual(10, len(generated["profileCompilerBindings"]))
        self.assertEqual(
            {"12.3.4-beta1"},
            {profile["introducedInWasmlineVersion"] for profile in generated["profiles"]},
        )
        self.assertEqual("12.3.4-beta1", generated["releaseCatalog"]["currentWasmlineVersion"])
        self.assertEqual("12.3.4-beta1", generated["releaseCatalog"]["minimumSupportedWasmlineVersion"])
        self.assertEqual("12.3.4-beta1", generated["releaseCatalog"]["ranges"][0]["fromWasmlineVersion"])

        stable_source = copy.deepcopy(source)
        stable_source["currentWasmlineVersion"] = "12.3.4"
        stable_versions = dict(versions, wasmline_version="12.3.4")
        stable_metadata = aot_sync.prepare_metadata_for_catalog(stable_source, generated, None)
        stable = lock.render_lock(stable_source, stable_versions, stable_metadata)
        lock.validate_lock_against_source(stable, stable_source, stable_versions)
        lock.validate_append_only(generated, stable)
        self.assertEqual(generated["releaseCatalog"]["ranges"], stable["releaseCatalog"]["ranges"])
        for key in ("profiles", "compilerAssets", "profileCompilerBindings", "currentDefaultProfileIdsByBackend"):
            self.assertEqual(generated[key], stable[key])

    def test_aot_sync_resolves_metadata_for_a_new_distribution(self) -> None:
        """A new generation obtains detailed metadata without expanding versions.json."""
        source = copy.deepcopy(catalog.load_public_catalog())
        source["currentWasmlineVersion"] = "1.1.0"
        next_generation = source["ranges"][-1]["aotGeneration"] + 1
        source["ranges"].append(
            {
                "fromWasmlineVersion": "1.1.0",
                "aotGeneration": next_generation,
                "wasmtimeDistributionVersion": "49.0.0.1",
                "changedBackends": ["CRANELIFT", "PULLEY"],
            }
        )
        versions = dict(sync_version.load_manifest()["versions"])
        versions["wasmline_version"] = "1.1.0"
        versions["wasmtime_version"] = "49.0.0"
        versions["wasmtime_release_version"] = "49.0.0.1"
        previous = lock.load_lock()
        resolver = FixedAotMetadataResolver("49.0.0.1")

        metadata = aot_sync.prepare_metadata_for_catalog(source, previous, resolver)
        generated = lock.render_lock(source, versions, metadata)
        lock.validate_lock_against_source(generated, source, versions)
        lock.validate_append_only(previous, generated)

        self.assertEqual(["49.0.0.1"], resolver.requested)
        self.assertEqual(len(previous["profiles"]) + 2, len(generated["profiles"]))
        self.assertEqual(len(previous["compilerAssets"]) + 5, len(generated["compilerAssets"]))
        self.assertEqual(
            len(previous["profileCompilerBindings"]) + 10,
            len(generated["profileCompilerBindings"]),
        )
        self.assertEqual(next_generation, generated["releaseCatalog"]["ranges"][-1]["aotGeneration"])

    def test_aot_sync_reuses_one_backend_for_a_new_generation(self) -> None:
        """A generation can replace one backend profile without duplicating the other."""
        source = copy.deepcopy(catalog.load_public_catalog())
        source["currentWasmlineVersion"] = "1.1.0"
        current_distribution = source["ranges"][-1]["wasmtimeDistributionVersion"]
        next_generation = source["ranges"][-1]["aotGeneration"] + 1
        source["ranges"].append(
            {
                "fromWasmlineVersion": "1.1.0",
                "aotGeneration": next_generation,
                "wasmtimeDistributionVersion": current_distribution,
                "changedBackends": ["CRANELIFT"],
            }
        )
        versions = dict(sync_version.load_manifest()["versions"])
        versions["wasmline_version"] = "1.1.0"
        previous = lock.load_lock()
        previous_range = previous["releaseCatalog"]["ranges"][-1]

        with mock.patch.dict(
            profiles.CURRENT_ENGINE_CONFIGURATION_PROFILES,
            {
                "CRANELIFT": (
                    profiles.CURRENT_ENGINE_CONFIGURATION_PROFILES["CRANELIFT"]
                    + ";synthetic-profile-change=y"
                )
            },
        ):
            metadata = aot_sync.prepare_metadata_for_catalog(
                source,
                previous,
                resolver=None,
            )
            generated = lock.render_lock(source, versions, metadata)
            lock.validate_lock_against_source(generated, source, versions)
            lock.validate_append_only(previous, generated)

        current_range = generated["releaseCatalog"]["ranges"][-1]
        self.assertNotEqual(
            previous_range["profileIdsByBackend"]["CRANELIFT"],
            current_range["profileIdsByBackend"]["CRANELIFT"],
        )
        self.assertEqual(
            previous_range["profileIdsByBackend"]["PULLEY"],
            current_range["profileIdsByBackend"]["PULLEY"],
        )
        self.assertEqual(len(previous["profiles"]) + 1, len(generated["profiles"]))
        self.assertEqual(len(previous["compilerAssets"]), len(generated["compilerAssets"]))
        self.assertEqual(
            len(previous["profileCompilerBindings"]) + 5,
            len(generated["profileCompilerBindings"]),
        )

    def test_aot_sync_rejects_an_unmarked_backend_contract_change(self) -> None:
        """A backend contract change must be declared by changedBackends."""
        source = copy.deepcopy(catalog.load_public_catalog())
        source["currentWasmlineVersion"] = "1.1.0"
        current_distribution = source["ranges"][-1]["wasmtimeDistributionVersion"]
        source["ranges"].append(
            {
                "fromWasmlineVersion": "1.1.0",
                "aotGeneration": 2,
                "wasmtimeDistributionVersion": current_distribution,
                "changedBackends": ["PULLEY"],
            }
        )

        with (
            mock.patch.dict(
                profiles.CURRENT_ENGINE_CONFIGURATION_PROFILES,
                {
                    "CRANELIFT": (
                        profiles.CURRENT_ENGINE_CONFIGURATION_PROFILES["CRANELIFT"]
                        + ";synthetic-profile-change=y"
                    )
                },
            ),
            self.assertRaisesRegex(
                catalog.AotCompatibilityError,
                "does not mark that backend as changed",
            ),
        ):
            aot_sync.prepare_metadata_for_catalog(
                source,
                lock.load_lock(),
                resolver=None,
            )

    def test_aot_sync_rejects_a_declared_backend_without_identity_change(self) -> None:
        """changedBackends cannot create a generation when its profile ID is unchanged."""
        source = copy.deepcopy(catalog.load_public_catalog())
        source["currentWasmlineVersion"] = "1.1.0"
        current_distribution = source["ranges"][-1]["wasmtimeDistributionVersion"]
        next_generation = source["ranges"][-1]["aotGeneration"] + 1
        source["ranges"].append(
            {
                "fromWasmlineVersion": "1.1.0",
                "aotGeneration": next_generation,
                "wasmtimeDistributionVersion": current_distribution,
                "changedBackends": ["CRANELIFT"],
            }
        )
        versions = dict(sync_version.load_manifest()["versions"])
        versions["wasmline_version"] = "1.1.0"
        metadata = aot_sync.prepare_metadata_for_catalog(
            source,
            lock.load_lock(),
            resolver=None,
        )

        with self.assertRaisesRegex(
            catalog.AotCompatibilityError,
            "changedBackends does not match detailed profile metadata",
        ):
            lock.render_lock(source, versions, metadata)

    def test_github_aot_metadata_resolver_verifies_full_archives(self) -> None:
        """Fork release metadata maps five full archives to verified executables."""
        distribution = "49.0.0.1"
        tag = f"v{distribution}"
        checksum_url = f"https://github.com/crowforkotlin/wasmtime/releases/download/{tag}/SHA256SUMS"
        response_bytes: dict[str, bytes] = {}
        executable_bytes: dict[str, bytes] = {}
        archive_bytes: dict[str, bytes] = {}
        release_assets: list[dict[str, Any]] = [
            {
                "name": "SHA256SUMS",
                "browser_download_url": checksum_url,
                "size": 1,
            }
        ]

        for build_host in metadata.AOT_COMPILER_BUILD_HOSTS:
            asset_id = f"wasmtime-v{distribution}-{build_host}"
            executable_name = "wasmtime.exe" if build_host.endswith("windows") else "wasmtime"
            executable_path = f"{asset_id}/{executable_name}"
            executable = f"verified executable for {build_host}".encode()
            buffer = io.BytesIO()
            if build_host.endswith("windows"):
                with zipfile.ZipFile(buffer, mode="w", compression=zipfile.ZIP_DEFLATED) as archive:
                    archive.writestr(executable_path, executable)
                extension = "zip"
            else:
                with tarfile.open(fileobj=buffer, mode="w:gz") as archive:
                    member = tarfile.TarInfo(executable_path)
                    member.size = len(executable)
                    archive.addfile(member, io.BytesIO(executable))
                extension = "tar.gz"
            archive_name = f"{asset_id}.{extension}"
            download_url = (
                f"https://github.com/crowforkotlin/wasmtime/releases/download/{tag}/{archive_name}"
            )
            content = buffer.getvalue()
            executable_bytes[build_host] = executable
            archive_bytes[build_host] = content
            response_bytes[download_url] = content
            release_assets.append(
                {
                    "name": archive_name,
                    "browser_download_url": download_url,
                    "size": len(content),
                }
            )

        checksums = "".join(
            f"{hashlib.sha256(archive_bytes[host]).hexdigest()}  "
            f"wasmtime-v{distribution}-{host}.{'zip' if host.endswith('windows') else 'tar.gz'}\n"
            for host in metadata.AOT_COMPILER_BUILD_HOSTS
        )
        response_bytes[checksum_url] = checksums.encode()
        release_url = f"{metadata.WASMTIME_API_ROOT}/releases/tags/{tag}"
        commit_url = f"{metadata.WASMTIME_API_ROOT}/commits/{tag}"
        response_bytes[release_url] = json.dumps(
            {
                "tag_name": tag,
                "draft": False,
                "prerelease": False,
                "assets": release_assets,
            }
        ).encode()
        response_bytes[commit_url] = json.dumps({"sha": "c" * 40}).encode()
        resolver = metadata.GitHubAotMetadataResolver(jobs=3, token="test-token")

        with mock.patch.object(
            resolver,
            "_open",
            side_effect=lambda url: io.BytesIO(response_bytes[url]),
        ):
            resolved = resolver.resolve(distribution)

        self.assertEqual("c" * 40, resolved.source_revision)
        self.assertEqual(
            set(metadata.AOT_COMPILER_BUILD_HOSTS),
            {asset["buildHost"] for asset in resolved.compiler_assets},
        )
        for asset in resolved.compiler_assets:
            build_host = asset["buildHost"]
            self.assertEqual(
                hashlib.sha256(archive_bytes[build_host]).hexdigest(),
                asset["archiveSha256"],
            )
            self.assertEqual(
                hashlib.sha256(executable_bytes[build_host]).hexdigest(),
                asset["executableSha256"],
            )
            self.assertEqual("FULL", asset["distribution"])

    def test_github_aot_metadata_token_is_limited_to_the_api_origin(self) -> None:
        """GitHub credentials must not be forwarded to release asset URLs."""
        resolver = metadata.GitHubAotMetadataResolver(token="test-token")
        opener = mock.Mock()
        opener.open.return_value = object()

        with mock.patch.object(metadata, "origin_scoped_opener", return_value=opener):
            resolver._open(f"{metadata.WASMTIME_API_ROOT}/commits/v49.0.0.1")
            api_request = opener.open.call_args.args[0]
            self.assertEqual("Bearer test-token", api_request.get_header("Authorization"))

            resolver._open(
                "https://github.com/crowforkotlin/wasmtime/releases/download/"
                "v49.0.0.1/wasmtime-v49.0.0.1-x86_64-linux.tar.gz"
            )
            asset_request = opener.open.call_args.args[0]
            self.assertIsNone(asset_request.get_header("Authorization"))

    def test_cross_origin_redirect_drops_the_authorization_header(self) -> None:
        """A redirect to another origin must not receive the GitHub token."""
        from wasmline_tools.support.http import OriginScopedRedirectHandler, same_origin

        self.assertTrue(same_origin("https://api.github.com/a", "https://api.github.com/b"))
        self.assertFalse(same_origin("https://api.github.com/a", "https://objects.invalid/b"))
        self.assertFalse(same_origin("https://api.github.com/a", "https://api.github.com:8443/b"))
        self.assertFalse(same_origin("https://api.github.com/a", "http://api.github.com/b"))

        class Request:
            def __init__(self, url: str, headers: dict[str, str]) -> None:
                self.full_url = url
                self.headers = headers

            def has_header(self, name: str) -> bool:
                return name in self.headers

        handler = OriginScopedRedirectHandler()
        redirected = handler.redirect_request(
            type("Request", (), {
                "full_url": "https://api.github.com/repos/a",
                "headers": {"Authorization": "Bearer t"},
                "has_header": lambda self, name: name in self.headers,
                "get_header": lambda self, name: self.headers.get(name),
                "header_items": lambda self: list(self.headers.items()),
                "unredirected_hdrs": {},
                "data": None,
                "origin_req_host": "api.github.com",
                "unverifiable": False,
                "method": "GET",
                "type": "https",
                "host": "api.github.com",
                "get_method": lambda self: "GET",
                "has_proxy": lambda self: False,
                "add_unredirected_header": lambda self, name, value: self.headers.__setitem__(name, value),
                "remove_header": lambda self, name: self.headers.pop(name, None),
            })(),
            None,
            302,
            "Found",
            {"location": "https://objects.invalid/b"},
            "https://objects.invalid/b",
        )
        self.assertIsNotNone(redirected)
        self.assertIsNone(redirected.get_header("Authorization"))

    def test_github_aot_metadata_rejects_malformed_asset_urls(self) -> None:
        """Malformed release asset URLs produce the stable resolver error type."""
        with self.assertRaises(metadata.AotMetadataResolutionError):
            metadata.GitHubAotMetadataResolver._required_https_url(
                {"browser_download_url": "https://["},
                "invalid-asset",
            )

    def test_aot_check_does_not_resolve_missing_metadata(self) -> None:
        """Offline validation reports missing generated metadata without network access."""
        source = copy.deepcopy(catalog.load_public_catalog())
        source["currentWasmlineVersion"] = "1.1.0"
        source["ranges"].append(
            {
                "fromWasmlineVersion": "1.1.0",
                "aotGeneration": 2,
                "wasmtimeDistributionVersion": "49.0.0.1",
                "changedBackends": ["CRANELIFT", "PULLEY"],
            }
        )

        with self.assertRaisesRegex(catalog.AotCompatibilityError, "aot sync"):
            aot_sync.prepare_metadata_for_catalog(
                source,
                lock.load_lock(),
                resolver=None,
            )

    def test_python_profile_descriptor_matches_frozen_kotlin_options(self) -> None:
        """Repository synchronization and the AOT compiler use one profile descriptor."""
        kotlin_path = (
            PROJECT_ROOT
            / "wasmline-plugin-core/src/main/kotlin"
            / "crow/wasmline/plugin/core/aot/WasmlineAotCompileOptions.kt"
        )
        kotlin = kotlin_path.read_text(encoding="utf-8")
        match = re.search(
            r"const val FROZEN_DESCRIPTOR: String =(?P<body>.*?)\n\s*}\n}",
            kotlin,
            flags=re.DOTALL,
        )
        self.assertIsNotNone(match)
        descriptor = "".join(re.findall(r'"([^"]*)"', match.group("body")))

        self.assertEqual(
            {descriptor},
            set(profiles.CURRENT_ENGINE_CONFIGURATION_PROFILES.values()),
        )
        self.assertIn(
            f"val schemaVersion: Int = {profiles.CURRENT_COMPILE_PROFILE_SCHEMA_VERSION}",
            kotlin,
        )

    def test_native_build_identity_uses_format_stable_profile_macros(self) -> None:
        """Generated profile macros must remain stable under clang-format."""
        source = catalog.load_public_catalog()
        versions = sync_version.load_manifest()["versions"]
        rendered = lock.render_native_build_identity(source, versions)
        defaults = lock.load_lock()["currentDefaultProfileIdsByBackend"]

        for backend in profiles.BACKENDS:
            self.assertIn(
                f'#define WASMLINE_{backend}_AOT_COMPATIBILITY_PROFILE_ID "{defaults[backend]}"',
                rendered,
            )

    def test_aot_catalog_contains_only_published_distributions(self) -> None:
        """Every catalogued distribution is finished and bound to a full compiler asset."""
        source = catalog.load_public_catalog()
        detail = lock.load_lock()
        versions = sync_version.load_manifest()["versions"]
        active_distribution = versions["wasmtime_release_version"]

        self.assertEqual(
            active_distribution,
            source["ranges"][-1]["wasmtimeDistributionVersion"],
        )
        catalogued = {item["wasmtimeDistributionVersion"] for item in source["ranges"]}
        self.assertEqual(
            catalogued,
            {item["wasmtimeDistributionVersion"] for item in detail["profiles"]},
        )
        build_hosts = {item["buildHost"] for item in detail["profileCompilerBindings"]}
        self.assertEqual(5, len(build_hosts))
        for profile in detail["profiles"]:
            bound_hosts = {
                item["buildHost"]
                for item in detail["profileCompilerBindings"]
                if item["profileId"] == profile["id"]
            }
            self.assertEqual(build_hosts, bound_hosts, msg=profile["id"])
        self.assertTrue(
            all(item["distribution"] == "FULL" for item in detail["compilerAssets"]),
            msg="Every catalogued compiler asset must ship the compile command.",
        )
        self.assertEqual(2 * len(source["ranges"]), len(detail["profiles"]))
        self.assertEqual(5 * len(source["ranges"]), len(detail["compilerAssets"]))
        self.assertEqual(10 * len(source["ranges"]), len(detail["profileCompilerBindings"]))

    def test_aot_catalog_rejects_runtime_only_compiler_distribution(self) -> None:
        """AOT catalog assets must contain the Wasmtime compile command."""
        source = catalog.load_public_catalog()
        versions = sync_version.load_manifest()["versions"]
        generated = lock.render_lock(source, versions)
        generated["compilerAssets"][0]["distribution"] = "MINIMAL"

        with self.assertRaisesRegex(
            catalog.AotCompatibilityError,
            "FULL Wasmtime distribution",
        ):
            lock.validate_lock_against_source(generated, source, versions)

    def test_aot_catalog_rejects_historical_profile_mutation(self) -> None:
        """Synchronization must not rewrite a profile that appeared in an earlier lock."""
        previous = lock.load_lock()
        generated = copy.deepcopy(previous)
        generated["profiles"][0]["wasmtimeSourceRevision"] = "0" * 40

        with self.assertRaisesRegex(
            catalog.AotCompatibilityError,
            "cannot be modified",
        ):
            lock.validate_append_only(previous, generated)

    def test_aot_catalog_allows_new_records_and_additional_mirrors(self) -> None:
        """Append-only updates may add records and equivalent download mirrors."""
        previous = lock.load_lock()
        generated = copy.deepcopy(previous)
        generated["compilerAssets"][0]["downloadUrls"].append(
            "https://mirror.example.invalid/wasmtime-compiler"
        )
        generated["profiles"].append(
            {"id": "sha256:" + "f" * 64, "artifactBackend": "PULLEY"}
        )

        lock.validate_append_only(previous, generated)

    def test_toolchain_lock_generation_is_deterministic(self) -> None:
        """Equivalent release metadata must reproduce the checked-in lock."""
        versions = sync_version.load_manifest()["versions"]
        lock = toolchain_lock.load_lock()
        client = LockedReleaseClient(lock)

        self.assertEqual(lock, toolchain_lock.generate_lock(versions, client))

    def test_upstream_verification_rejects_changed_digest(self) -> None:
        """An upstream digest change must not be accepted automatically."""
        versions = sync_version.load_manifest()["versions"]
        lock = toolchain_lock.load_lock()
        client = LockedReleaseClient(lock)
        client.releases["crowforkotlin/wit-bindgen"]["assets"][0]["digest"] = (
            "sha256:" + "0" * 64
        )

        with self.assertRaises(toolchain_lock.ToolchainLockError):
            toolchain_lock.verify_upstream(lock, versions, client)

    def test_manual_toolchain_version_change_refreshes_lock(self) -> None:
        """Normal synchronization must refresh a lock that trails the manifest."""
        versions = dict(sync_version.load_manifest()["versions"])
        versions["wasmtime_version"] = "49.0.0"
        refreshed_lock = {"refreshed": True}

        with mock.patch.object(
            toolchain_lock,
            "generate_lock",
            return_value=refreshed_lock,
        ) as generate_lock:
            result = sync_version.load_or_refresh_toolchain_lock(
                versions,
                set(),
                allow_refresh=True,
            )

        self.assertIs(refreshed_lock, result)
        generate_lock.assert_called_once_with(versions)

    def test_check_mode_rejects_stale_toolchain_lock(self) -> None:
        """Check mode must report version drift without network access."""
        versions = dict(sync_version.load_manifest()["versions"])
        versions["wasmtime_version"] = "49.0.0"

        with mock.patch.object(toolchain_lock, "generate_lock") as generate_lock:
            with self.assertRaises(toolchain_lock.ToolchainLockVersionMismatchError):
                sync_version.load_or_refresh_toolchain_lock(
                    versions,
                    set(),
                    allow_refresh=False,
                )

        generate_lock.assert_not_called()

    def test_invalid_stale_toolchain_lock_is_not_replaced(self) -> None:
        """Automatic refresh must not conceal invalid checked-in metadata."""
        versions = dict(sync_version.load_manifest()["versions"])
        versions["wasmtime_version"] = "49.0.0"
        invalid_lock = copy.deepcopy(toolchain_lock.load_lock())
        invalid_lock["tools"][0]["assets"][0]["sha256"] = "invalid"

        with (
            mock.patch.object(toolchain_lock, "load_lock", return_value=invalid_lock),
            mock.patch.object(toolchain_lock, "generate_lock") as generate_lock,
            self.assertRaises(toolchain_lock.ToolchainLockError),
        ):
            sync_version.load_or_refresh_toolchain_lock(
                versions,
                set(),
                allow_refresh=True,
            )

        generate_lock.assert_not_called()

    def test_parse_updates_rejects_unknown_keys(self) -> None:
        """Typos in --set must fail instead of creating an unsynchronized key."""
        with self.assertRaises(SystemExit):
            sync_version.parse_updates(["wasmline_verison=1.2.3"])

    def test_parse_updates_rejects_invalid_version_shapes(self) -> None:
        """Malformed values must not create a partially synchronized manifest."""
        with self.assertRaises(SystemExit):
            sync_version.parse_updates(["wasmtime_version=49.0"])
        with self.assertRaises(SystemExit):
            sync_version.parse_updates(["jbr_version=21.0"])
        with self.assertRaises(SystemExit):
            sync_version.parse_updates(["wasmtime_version=49.10.2"])
        with self.assertRaises(SystemExit):
            sync_version.parse_updates(["wasmtime_version=49.0.0.12"])
        with self.assertRaises(SystemExit):
            sync_version.parse_updates(["wasmtime_release_version=49.0.0"])
        with self.assertRaises(SystemExit):
            sync_version.parse_updates(["wasmtime_release_version=49.0.0.0"])
        with self.assertRaises(SystemExit):
            sync_version.parse_updates(["ktlint_version=1.8.0-RC1"])
        with self.assertRaises(SystemExit):
            sync_version.parse_updates(["ktlint_sha256=not-a-sha256"])
        with self.assertRaises(SystemExit):
            sync_version.parse_updates(["ktlint_sha256=" + "A" * 64])
        self.assertEqual(
            {"ktlint_sha256": "a" * 64},
            sync_version.parse_updates(["ktlint_sha256=" + "a" * 64]),
        )

    def test_wasmtime_release_must_match_runtime_version(self) -> None:
        versions = dict(sync_version.load_manifest()["versions"])
        versions["wasmtime_release_version"] = "49.0.0.1"
        with self.assertRaisesRegex(SystemExit, "must use wasmtime_version"):
            sync_version.validate_versions(versions)

    def test_parse_updates_accepts_prerelease_versions(self) -> None:
        """Kotlin prerelease versions used by the repository remain valid."""
        updates = sync_version.parse_updates(["kotlin_min_version=2.3.0-RC2"])
        self.assertEqual("2.3.0-RC2", updates["kotlin_min_version"])

    def test_parse_latest_ktlint_release_accepts_only_stable_tags(self) -> None:
        """Only stable semantic release tags may become the formatter pin."""
        self.assertEqual(
            "1.8.0",
            sync_version.parse_latest_ktlint_release(
                {"tag_name": "1.8.0", "draft": False, "prerelease": False}
            ),
        )
        for payload in (
            {"tag_name": "1.8.1-RC1", "draft": False, "prerelease": True},
            {"tag_name": "release-1.8.1", "draft": False, "prerelease": False},
            {"tag_name": "1.8.1"},
            {"draft": False, "prerelease": False},
        ):
            with self.assertRaises(sync_version.KtlintReleaseError):
                sync_version.parse_latest_ktlint_release(payload)

    def test_check_ktlint_latest_reports_an_available_upgrade(self) -> None:
        """The check command reports a newer release and returns failure for CI."""
        with (
            mock.patch.object(sync_version, "latest_ktlint_version", return_value="1.8.1"),
            mock.patch.object(sys, "stdout", new_callable=io.StringIO) as stdout,
        ):
            result = sync_version.check_ktlint_latest({"ktlint_version": "1.8.0"})

        self.assertEqual(1, result)
        self.assertIn("1.8.0 -> 1.8.1", stdout.getvalue())
        self.assertIn("versions update-ktlint", stdout.getvalue())

    def test_parse_ktlint_release_sha256_extracts_asset_digest(self) -> None:
        """The ktlint asset SHA-256 digest must be extracted and validated."""
        digest = "a" * 64
        self.assertEqual(
            digest,
            sync_version.parse_ktlint_release_sha256(
                {"assets": [{"name": "ktlint", "digest": f"sha256:{digest}"}]}
            ),
        )
        for payload in (
            {},
            {"assets": []},
            {"assets": [{"name": "ktlint", "digest": "sha256:short"}]},
            {"assets": [{"name": "other", "digest": f"sha256:{digest}"}]},
        ):
            with self.assertRaises(sync_version.KtlintReleaseError):
                sync_version.parse_ktlint_release_sha256(payload)

    def test_update_ktlint_synchronizes_the_manifest(self) -> None:
        """The update operation passes the discovered release and digest into synchronization."""
        digest = "a" * 64
        with (
            mock.patch.object(sync_version, "latest_ktlint_release", return_value=("1.8.1", digest)),
            mock.patch.object(sync_version, "synchronize", return_value=0) as synchronize,
        ):
            result = sync_version.update_ktlint()

        self.assertEqual(0, result)
        self.assertEqual({"ktlint_version": "1.8.1", "ktlint_sha256": digest}, synchronize.call_args.args[0])

    def test_atomic_write_preserves_file_mode(self) -> None:
        """Atomic replacement must retain executable permissions."""
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "managed.sh"
            path.write_text("before\n", encoding="utf-8")
            path.chmod(0o755)

            text_support.write_text_atomic(path, "after\n")

            self.assertEqual("after\n", path.read_text(encoding="utf-8"))
            self.assertEqual(0o755, stat.S_IMODE(path.stat().st_mode))

    def test_public_entry_point_lists_versions(self) -> None:
        """The public command must resolve the internal version implementation."""
        result = subprocess.run(
            [str(sync_version.PROJECT_ROOT / "scripts" / "wasmline"), "versions", "list"],
            cwd=sync_version.PROJECT_ROOT,
            check=False,
            capture_output=True,
            text=True,
        )
        self.assertEqual(0, result.returncode, msg=result.stderr)
        self.assertIn("wasmline_version=", result.stdout)

    def test_wasmtime_code_ignores_semver_metadata(self) -> None:
        """Wasmtime tag encoding uses the numeric core of a valid semantic version."""
        self.assertEqual(1234, wasmtime_code("12.3.4-rc1"))
        self.assertEqual(1234, wasmtime_code("12.3.4+build1"))


if __name__ == "__main__":
    unittest.main()
