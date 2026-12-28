#!/usr/bin/env python3
"""Encode dependency inputs only. Does not fetch, install or launch anything."""
import json
from pathlib import Path
import sys


def dependency_receipt(reference_pack, shader_name, shader_digest):
    return {
        "minimalRuntimeMods": [
            {"name": "Embeddium", "version": "0.3.31+mc1.20.1", "sha1": "bb2fa8f3e493af16af9160d049f96c614a1faf2f"},
            {"name": "Oculus", "version": "mc1.20.1-1.8.0", "sha1": "984f774e71790deaec674c7587bd24e0711871b2"},
        ],
        "shaderPack": {"name": shader_name, "sha256": shader_digest},
        "shadersEnabled": True,
        "referencePack": str(reference_pack),
    }


if __name__ == "__main__":
    output, reference, shader, digest = sys.argv[1:]
    Path(output).write_text(json.dumps(dependency_receipt(reference, shader, digest), indent=2) + "\n", encoding="utf-8")
