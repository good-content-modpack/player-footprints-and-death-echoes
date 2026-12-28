#!/usr/bin/env python3
"""Pure evidence helpers for the one attempt-owned shader config and installed ZIP."""
import argparse
import hashlib
import json
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "qualification"))
from receipt import atomic_new_json
from observation_authority import literal_properties

PACK = "ComplementaryReimagined_r5.8.1.zip"
EXPECTED = "bc0eb8c1ac515f9f83e97fd2b0e05abcf95e49e200d1b04699e68d8c24ee22d7"


def evidence_file(path):
    if path.is_symlink() or not path.is_file():
        raise ValueError(f"expected a regular shader input: {path}")
    sha = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            sha.update(block)
    return {"path": str(path), "sha256": sha.hexdigest()}


def snapshot(run, expected=EXPECTED):
    files = {"shaderZip": run / "shaderpacks" / PACK, "oculusConfig": run / "config/oculus.properties",
             "clientOptions": run / "options.txt"}
    result = {key: evidence_file(path) for key, path in files.items()}
    if result["shaderZip"]["sha256"] != expected:
        raise ValueError("installed shader ZIP does not match the pinned archive")
    properties = literal_properties(files["oculusConfig"])
    if properties.get("shaderPack") != PACK or properties.get("enableShaders") != "true":
        raise ValueError("installed Oculus config does not enable the exact pinned shader")
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("run", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--before", type=Path)
    parser.add_argument("--deps", type=Path)
    args = parser.parse_args()
    actual = snapshot(args.run)
    if args.before is None:
        atomic_new_json(args.output, actual)
        return
    before = json.loads(args.before.read_text())
    if before["shaderZip"] != actual["shaderZip"]:
        raise ValueError("installed shader bytes changed after launch")
    dependencies = json.loads(args.deps.read_text()) if args.deps else {}
    result = {**dependencies, "shaderPack": {"name": PACK, "sha256": actual["shaderZip"]["sha256"]},
              "shadersEnabled": True, "preparedRuntimeFiles": before, "finalRuntimeFiles": actual}
    atomic_new_json(args.output, result)


if __name__ == "__main__":
    main()
