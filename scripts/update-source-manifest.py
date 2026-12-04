#!/usr/bin/env python3
"""Regenerate the SOURCE.json manifest for a pinned client core.

The manifest pins every source input (per-file SHA-256) plus the snapshot
hash consumed by scripts/build-*.py, which refuse to build when any file
differs or is missing. Run this after touching any file under the pinned
source tree and commit the manifest together with the source.

Usage:
    python scripts/update-source-manifest.py --core freeturn --version 4.2.8 \
        [--desc "what changed in the snapshot"]

--version may differ from the pinned one: the matching *-core.properties
is bumped in the same run so the two can never drift apart.
sourceBaseCommit is preserved (informational: the upstream base of the
snapshot) - set it by hand if the snapshot is rebased onto a new upstream.
"""
import argparse
import hashlib
import json
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent


def properties(path: Path) -> dict:
    return dict(line.split("=", 1) for line in path.read_text(encoding="utf-8").splitlines()
                if line.strip() and not line.startswith("#"))


def sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def manifest_for(source: Path) -> list:
    files = []
    for path in sorted(p for p in source.rglob("*") if p.is_file()):
        rel = path.relative_to(source).as_posix()
        # Not build inputs: the manifest itself and the pinned-build README.
        if rel in ("SOURCE.json", "README.android.md"):
            continue
        files.append({"path": rel, "sha256": sha256(path)})
    return files


def verify(source: Path, manifest: dict, version: str, toolchain: str) -> None:
    """Mirror the checks in scripts/build-*.py so a bad manifest never ships."""
    if manifest["coreVersion"] != version or manifest["goToolchain"] != toolchain:
        raise SystemExit("manifest version/toolchain differs from the pinned configuration")
    snapshot = hashlib.sha256(
        "".join(f["sha256"] + "  " + f["path"] + "\n" for f in manifest["files"]).encode()
    ).hexdigest()
    if snapshot != manifest["sourceSnapshotSha256"]:
        raise SystemExit("manifest snapshot checksum mismatch")
    listed = {f["path"] for f in manifest["files"]}
    on_disk = {p.relative_to(source).as_posix() for p in source.rglob("*") if p.is_file()}
    if on_disk != listed | {"SOURCE.json", "README.android.md"}:
        raise SystemExit("manifest and source tree disagree: "
                         + ", ".join(sorted(on_disk ^ (listed | {"SOURCE.json", "README.android.md"}))))


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--core", required=True, choices=["freeturn", "raw"])
    parser.add_argument("--version", help="new core version (bumps the properties file too)")
    parser.add_argument("--desc", help="new snapshot description (default: keep the previous one)")
    args = parser.parse_args()

    properties_file = ROOT / (args.core + "-core.properties")
    config = properties(properties_file)
    version = args.version or config["version"]
    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+(?:-[0-9A-Za-z.-]+)?", version):
        raise SystemExit("core version must be a semantic version")
    if args.version and args.version != config["version"]:
        lines = properties_file.read_text(encoding="utf-8").splitlines()
        bumped = [line if not line.startswith("version=") else "version=" + version for line in lines]
        properties_file.write_text("\n".join(bumped) + "\n", encoding="utf-8")
        print(properties_file.name + ": version " + config["version"] + " -> " + version)

    source = (ROOT / config["source"]).resolve()
    manifest_path = source / "SOURCE.json"
    old = json.loads(manifest_path.read_text(encoding="utf-8"))
    files = manifest_for(source)

    new = {
        "coreVersion": version,
        "goToolchain": config["toolchain"],
        "sourceBaseCommit": old["sourceBaseCommit"],
        "sourceRepository": old["sourceRepository"],
        "sourceSnapshotSha256": "",  # filled below
        "previousSourceSnapshotSha256": old["sourceSnapshotSha256"],
        "description": args.desc or old["description"],
        "files": files,
    }
    new["sourceSnapshotSha256"] = hashlib.sha256(
        "".join(f["sha256"] + "  " + f["path"] + "\n" for f in files).encode()
    ).hexdigest()
    verify(source, new, version, config["toolchain"])
    manifest_path.write_text(json.dumps(new, indent=2) + "\n", encoding="utf-8")

    old_map = {f["path"]: f["sha256"] for f in old["files"]}
    new_map = {f["path"]: f["sha256"] for f in files}
    added = sorted(set(new_map) - set(old_map))
    removed = sorted(set(old_map) - set(new_map))
    changed = sorted(p for p in set(old_map) & set(new_map) if old_map[p] != new_map[p])
    print(str(manifest_path.relative_to(ROOT)) + ": " + str(len(files)) + " files, "
          + new["sourceSnapshotSha256"][:16] + "...")
    for group, label in ((added, "added"), (removed, "removed"), (changed, "changed")):
        for path in group:
            print("  " + label + ": " + path)
    if not (added or removed or changed) and old["sourceSnapshotSha256"] == new["sourceSnapshotSha256"]:
        print("  (no content changes)")


if __name__ == "__main__":
    main()
