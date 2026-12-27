#!/usr/bin/env python3
"""Supervised, real two-client observation of ONE disposable minimal-stack v4 world.

Requires separate explicit human approval for the two-client tier and an exported
launches.json (-PtracesTwoClients=true -PtracesObservationFixture=true). Does not
assert GUI/visual/gameplay success; review BOTH client logs and screenshots by hand.
No pack-facing JAR or full-pack launch is involved. Never run on a valued world.
"""
import argparse
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import signal
import subprocess
import sys
import time

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "qualification"))
from receipt import candidate, digest
from observation_authority import (MARKER, attributes, filesums, marker_bytes, owned_root, regular_file,
                                   require_fresh_world, validate_launch, validate_server_properties, verify_restart)

REPO = Path(__file__).resolve().parents[2]
ATTEMPTS = REPO / "build/qualification/attempts"


def stop(process, graceful=False):
    if process is None or process.poll() is not None:
        return
    if graceful and process.stdin:
        try:
            process.stdin.write(b"stop\n")
            process.stdin.flush()
            process.wait(timeout=60)
            return
        except (OSError, subprocess.TimeoutExpired):
            pass
    os.killpg(process.pid, signal.SIGTERM)
    try:
        process.wait(timeout=30)
    except subprocess.TimeoutExpired:
        os.killpg(process.pid, signal.SIGKILL)
        process.wait(timeout=10)


def launch(spec, log, stdin, restart=False):
    environment = {**spec["environment"], "TRACES_OBSERVATION_RESTART": str(restart).lower()}
    return subprocess.Popen(spec["command"], cwd=spec["cwd"], env=environment,
                            stdin=stdin, stdout=log, stderr=subprocess.STDOUT, start_new_session=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("attempt", type=Path, help="previously frozen build/qualification/attempts/UUID")
    parser.add_argument("--approval-reference", required=True, help="identify tier-specific human authorization")
    parser.add_argument("--stage", choices=["initial", "restart"], required=True)
    parser.add_argument("--seconds", type=int, default=600, help="bounded supervised observation window")
    args = parser.parse_args()
    attempt = args.attempt.absolute()
    if attempt.parent != ATTEMPTS or attempt.resolve() != attempt or not regular_file(attempt / "input.json"):
        parser.error("must use a frozen, repository-local attempt; never point at a valued world")
    frozen = json.loads((attempt / "input.json").read_text())
    if frozen["tier"] != "two-client":
        parser.error("frozen input tier is not two-client")
    if candidate(REPO)["manifestSha256"] != frozen["source"]["manifestSha256"] or digest(Path(frozen["provider"]["path"])) != frozen["provider"]["sha256"]:
        parser.error("source/provider bytes changed after freeze; create a NEW attempt")
    if args.seconds not in range(30, 3601):
        parser.error("observation seconds must be between 30 and 3600")
    output = attempt / f"{args.stage}-evidence.json"
    try:
        root = owned_root(attempt / "native", REPO)
        launch_path = root / "launches.json"
        if not regular_file(launch_path):
            raise ValueError("launch export is not a regular file")
        launch_bytes = launch_path.read_bytes()
        specs = json.loads(launch_bytes)
        launch_hash = hashlib.sha256(launch_bytes).hexdigest()
        world = root / "server/world"
        if frozen["world"] is not None and Path(frozen["world"]) != world:
            raise ValueError("world path differs from the frozen disposable world")
        server_properties = root / "server/server.properties"
        port = validate_server_properties(server_properties, "world")
        properties_hash = digest(server_properties)
        for name, directory in (("runServer", "server"), ("runClientA", "client-a"), ("runClientB", "client-b")):
            validate_launch(specs[name], root / directory, name == "runServer", root, port, two_clients=True)
        marker = root / "server" / MARKER
        expected_marker = marker_bytes(root, "world", port)
        if args.stage == "initial":
            require_fresh_world(world)
            before = {}
        else:
            prior = attempt / "initial-evidence.json"
            if not regular_file(prior) or not regular_file(marker):
                raise ValueError("restart requires initial evidence and the original fixture marker")
            with marker.open("rb") as stream:
                if stream.read(len(expected_marker) + 1) != expected_marker:
                    raise ValueError("restart marker differs from the original attempt")
            before = verify_restart(world, json.loads(prior.read_text()), launch_hash,
                                    frozen["source"]["manifestSha256"], properties_hash)
        if attributes(output) is not None or any(attributes(attempt / f"{args.stage}-{name}.log") is not None
                                                   for name in ("server", "client-a", "client-b")):
            raise ValueError("cannot overwrite stage evidence; freeze a new attempt for a rerun")
    except (OSError, ValueError, KeyError, TypeError) as error:
        parser.error(str(error))
    for name in ("runClientA", "runClientB"):
        Path(specs[name]["cwd"]).mkdir(exist_ok=True)
    if args.stage == "initial":
        with marker.open("xb") as stream:
            stream.write(expected_marker)
    receipt = {"status": "inconclusive", "stage": args.stage, "launchSha256": launch_hash,
               "scope": "two actual client processes, NOT visual or gameplay acceptance",
               "approvalReference": args.approval_reference, "sourceManifest": frozen["source"]["manifestSha256"],
               "startedUtc": datetime.now(timezone.utc).isoformat(), "world": str(world),
               "serverPropertiesSha256": properties_hash, "beforeWorldFiles": before, "clients": {}}
    server = None
    clients = []
    try:
        with (attempt / f"{args.stage}-server.log").open("x") as sl, \
             (attempt / f"{args.stage}-client-a.log").open("x") as al, \
             (attempt / f"{args.stage}-client-b.log").open("x") as bl:
            server = launch(specs["runServer"], sl, subprocess.PIPE, restart=args.stage == "restart")
            deadline = time.monotonic() + 360
            while "Done (" not in (attempt / f"{args.stage}-server.log").read_text(errors="replace"):
                if server.poll() is not None:
                    raise RuntimeError(f"server exited during startup: {server.returncode}")
                if time.monotonic() > deadline:
                    raise TimeoutError("server startup exceeded 360s")
                time.sleep(1)
            clients.append(launch(specs["runClientA"], al, subprocess.DEVNULL))
            clients.append(launch(specs["runClientB"], bl, subprocess.DEVNULL))
            end = time.monotonic() + args.seconds
            while time.monotonic() < end:
                if server.poll() is not None or any(client.poll() is not None for client in clients):
                    raise RuntimeError("server/client exited before the supervised observation window ended")
                time.sleep(1)
            receipt["status"] = "evidence_only"
    except Exception as error:
        receipt["error"] = repr(error)
        raise
    finally:
        for client in clients:
            stop(client)
        stop(server, graceful=True)
        receipt["serverExit"] = None if server is None else server.returncode
        receipt["clients"] = {
            name: {"exit": client.returncode, "log": str(attempt / f"{args.stage}-{name}.log"),
                   "screenshots": [str(path) for path in sorted((root / name / "screenshots").glob("*.png"))]}
            for name, client in zip(("client-a", "client-b"), clients)
        }
        receipt["afterWorldFiles"] = filesums(world)
        # Vanilla saves effective server settings during startup; bind restart to
        # that post-stop file, not the raw prelaunch template it may have replaced.
        try:
            if validate_server_properties(server_properties, "world") != port:
                raise ValueError("post-stop server port differs from the prepared fixture")
            receipt["afterServerPropertiesSha256"] = digest(server_properties)
        except (OSError, ValueError) as error:
            receipt.update(status="inconclusive", settingsError=str(error))
        receipt["endedUtc"] = datetime.now(timezone.utc).isoformat()
        if len(clients) != 2 or server is None or server.returncode != 0:
            receipt["status"] = "inconclusive"
        with output.open("x") as stream:
            json.dump(receipt, stream, indent=2, sort_keys=True)
            stream.write("\n")


if __name__ == "__main__":
    main()
