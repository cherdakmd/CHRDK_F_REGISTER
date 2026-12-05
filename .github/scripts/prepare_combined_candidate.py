#!/usr/bin/env python3
"""Build a verified, explicitly non-release Core + Fishing rehearsal from existing JARs.

Never creates a tag, publishes, deploys, or packages the unfinished web forum.
The caller must run all tests first; this script only validates artifacts.
"""
from __future__ import annotations

import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import sys
import tempfile

from pack_release import pack
from release_spec import archive_name
from verify_fishing_bundle import verify_bundle
from verify_release import INDEPENDENT_MODULES, STANDALONE_MODULES, expected_plugins, verify

RC = re.compile(r"\d+\.\d+\.\d+-rc\.[1-9]\d*\Z")
SHA = re.compile(r"[0-9a-f]{40}\Z")


def prepare(root: Path, output: Path, version: str, commit: str) -> Path:
    root, output = Path(root), Path(output)
    if not RC.fullmatch(version) or not SHA.fullmatch(commit):
        raise ValueError("requires a numbered RC and full lowercase commit SHA")
    if output.exists() or output.is_symlink():
        raise ValueError("candidate destination must not already exist")
    modules = re.findall(r"^include\s+['\"]([^'\"]+)['\"]", (root / "settings.gradle").read_text(), re.M)
    if len(modules) != len(set(modules)) or "fishing" in modules or "vk" in modules or "max" in modules:
        raise ValueError("duplicate or unexpected module in root build")
    # Match the same module policy as the full release verifier; independently
    # versioned plugins are not candidates for the equal-version rehearsal ZIP.
    modules = [m for m in modules if m not in INDEPENDENT_MODULES and m not in STANDALONE_MODULES]
    names = [archive_name(root, module) for module in ["core", *modules]] + ["chrdk-fishing"]
    if len(set(names)) != len(names):
        raise ValueError("duplicate candidate archive name")
    expected = expected_plugins(root) | {"CHRDK_Fishing"}
    if len(expected) != len(names):
        raise ValueError("duplicate candidate plugin name")
    sources = [root / ("build/libs" if module == "core" else f"{module}/build/libs") / f"{name}-{version}.jar"
               for module, name in zip(["core", *modules, "fishing"], names)]
    for source in sources:
        if source.is_symlink() or not source.is_file():
            raise ValueError(f"missing or unsafe JAR: {source}")

    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".combined-candidate-", dir=output.parent) as tmp:
        stage = Path(tmp) / "candidate"
        plugins = stage / "plugins"
        plugins.mkdir(parents=True)
        for source in sources:
            shutil.copyfile(source, plugins / source.name)
        (plugins / "ОБНОВЛЕНИЕ.txt").write_text(
            f"CHRDK {version} — ТОЛЬКО ИЗОЛИРОВАННЫЙ ТЕСТ, НЕ РЕЛИЗ.\n"
            f"Коммит: {commit}. Не устанавливать на рабочий сервер.\n"
            "Включены Core, игровые модули и экспериментальная Fishing; веб/форум не включены.\n"
            "VK/MAX сняты; прежний VK-фактор больше не проверяется.\n"
            "Нужны согласованный backup, проверки миграций и отдельный staging gate.\n",
            encoding="utf-8",
        )
        verify(plugins, version, expected)
        verify_bundle(plugins, version)
        archive = stage / f"chrdk-plugins-with-fishing-{version}-NOT-RELEASE.zip"
        pack(plugins, version, archive, expected)
        manifest = {
            "kind": "experimental-not-release",
            "commit": commit,
            "version": version,
            "plugins": {name: hashlib.sha256((plugins / name).read_bytes()).hexdigest()
                        for name in sorted(p.name for p in plugins.glob("*.jar"))},
            "archive_sha256": hashlib.sha256(archive.read_bytes()).hexdigest(),
            "forum": "not-included-not-ready",
        }
        (stage / "manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2, sort_keys=True) + "\n", encoding="utf-8")
        # Publish only the validated ZIP and manifest to the local output directory.
        shutil.rmtree(plugins)
        os.replace(stage, output)
    return output / archive.name


def main() -> None:
    if len(sys.argv) != 4:
        raise SystemExit("Usage: prepare_combined_candidate.py <rc-version> <full-commit-sha> <new-output-directory>")
    print(prepare(Path.cwd(), Path(sys.argv[3]), sys.argv[1], sys.argv[2]))


if __name__ == "__main__":
    main()
