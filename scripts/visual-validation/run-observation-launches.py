#!/usr/bin/env python3
"""Run prepared ForgeGradle commands on a fresh owned fixture; this is NOT pack/release acceptance."""
import argparse
import json
import os
from pathlib import Path
import signal
import subprocess
import time

from observation_authority import (MARKER, attributes, marker_bytes, owned_root, regular_file, require_fresh_world,
                                   validate_launch, validate_server_properties)

REPO = Path(__file__).resolve().parents[2]


def terminate(process, graceful=False):
    if process is None or process.poll() is not None:
        return
    if graceful and process.stdin:
        try:
            process.stdin.write(b"stop\n")
            process.stdin.flush()
            process.wait(timeout=60)
            return
        except (BrokenPipeError, OSError, subprocess.TimeoutExpired):
            pass
    os.killpg(process.pid, signal.SIGTERM)
    try:
        process.wait(timeout=30)
    except subprocess.TimeoutExpired:
        os.killpg(process.pid, signal.SIGKILL)
        process.wait(timeout=10)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", type=Path)
    args = parser.parse_args()
    try:
        root = owned_root(args.root, REPO)
        launch_path = root / "launches.json"
        if not regular_file(launch_path):
            raise ValueError("launch export is not a regular file")
        specs = json.loads(launch_path.read_text())
        server_dir = root / "server"
        world_name = "observation-fixture"
        port = validate_server_properties(server_dir / "server.properties", world_name)
        validate_launch(specs["runServer"], server_dir, True, root, port)
        validate_launch(specs["runClient"], root / "client", False, root, port)
        require_fresh_world(server_dir / world_name)
        if any(attributes(root / name) is not None for name in ("server-native.log", "client-native.log", "native-observation.json")):
            raise ValueError("refusing to overwrite native evidence")
    except (OSError, ValueError, KeyError, TypeError) as error:
        parser.error(str(error))
    (root / "client").mkdir(exist_ok=True)
    with (server_dir / MARKER).open("xb") as marker:
        marker.write(marker_bytes(root, world_name, port))
    server = client = None
    receipt = {"status": "failed", "scope": "targeted seeded multiplayer rendering, not full acceptance"}
    try:
        with (root / "server-native.log").open("xb") as server_log, (root / "client-native.log").open("xb") as client_log:
            spec = specs["runServer"]
            server = subprocess.Popen(spec["command"], cwd=spec["cwd"], env=spec["environment"],
                                      stdin=subprocess.PIPE, stdout=server_log, stderr=subprocess.STDOUT, start_new_session=True)
            deadline = time.monotonic() + 180
            while "Done (" not in (root / "server-native.log").read_text(errors="replace"):
                if server.poll() is not None:
                    raise RuntimeError(f"server exited during startup: {server.returncode}")
                if time.monotonic() >= deadline:
                    raise TimeoutError("dedicated server startup exceeded 180 seconds")
                time.sleep(1)
            spec = specs["runClient"]
            client = subprocess.Popen(spec["command"], cwd=spec["cwd"], env=spec["environment"],
                                      stdin=subprocess.DEVNULL, stdout=client_log, stderr=subprocess.STDOUT, start_new_session=True)
            client.wait(timeout=300)
            receipt["clientExit"] = client.returncode
            text = (root / "client-native.log").read_text(errors="replace")
            required = ["anonymous-hint", "alice", "bob", "unknown", "own", "hidden-hud", "gui-scale-3"]
            images = [root / "client/screenshots" / f"observation-{name}.png" for name in required]
            if client.returncode != 0 or "TRACE_OBSERVATION_FIXTURE client_complete" not in text:
                raise RuntimeError("client did not complete the observation fixture")
            if not all(path.is_file() for path in images):
                raise RuntimeError("missing one or more rendered screenshots")
            receipt.update(status="partial_pass", screenshots=[str(path) for path in images])
    except Exception as error:
        receipt["error"] = str(error)
        raise
    finally:
        terminate(client)
        terminate(server, graceful=True)
        receipt["serverExit"] = None if server is None else server.returncode
        if receipt["status"] == "partial_pass" and receipt["serverExit"] != 0:
            receipt.update(status="failed", error="dedicated server did not shut down cleanly")
        with (root / "native-observation.json").open("x") as evidence:
            evidence.write(json.dumps(receipt, indent=2) + "\n")
    if receipt["status"] != "partial_pass":
        raise RuntimeError(receipt.get("error", "observation did not complete"))


if __name__ == "__main__":
    main()
