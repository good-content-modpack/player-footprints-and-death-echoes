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
from receipt import atomic_new_json, candidate, digest
from observation_authority import (MARKER, capture_screenshot_baseline, filesums, marker_bytes, owned_root, regular_file,
                                   require_fresh_world, reserve_stage, retain_stage_screenshots, validate_launch,
                                   validate_server_properties, verify_restart)

REPO = Path(__file__).resolve().parents[2]
ATTEMPTS = REPO / "build/qualification/attempts"


def stop(process, graceful=False):
    if process is None or process.poll() is not None:
        return False
    if graceful and process.stdin:
        try:
            process.stdin.write(b"stop\n")
            process.stdin.flush()
            return process.wait(timeout=60) == 0
        except (OSError, subprocess.TimeoutExpired):
            pass
    try:
        os.killpg(process.pid, signal.SIGTERM)
        process.wait(timeout=30)
    except subprocess.TimeoutExpired:
        try:
            os.killpg(process.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
        process.wait(timeout=10)
    except ProcessLookupError:
        process.wait(timeout=10)
    return False


def launch(spec, log, stdin, restart=False):
    environment = {**spec["environment"], "TRACES_OBSERVATION_RESTART": str(restart).lower()}
    return subprocess.Popen(spec["command"], cwd=spec["cwd"], env=environment,
                            stdin=stdin, stdout=log, stderr=subprocess.STDOUT, start_new_session=True)


def launch_clients(specs, logs, retained):
    for name, log in zip(("runClientA", "runClientB"), logs):
        retained.append(launch(specs[name], log, subprocess.DEVNULL))


def observe_window(processes, seconds, clock=time.monotonic, sleep=time.sleep):
    end = clock() + seconds
    while True:
        remaining = end - clock()
        if any(process.poll() is not None for process in processes):
            raise RuntimeError("server/client exited before the supervised observation boundary")
        if remaining <= 0:
            return
        sleep(min(1, remaining))


def cleanup_processes(server, clients):
    errors = []
    for client in clients:
        try:
            stop(client)
        except (OSError, subprocess.TimeoutExpired) as error:
            errors.append(repr(error))
    try:
        clean = stop(server, graceful=True)
    except (OSError, subprocess.TimeoutExpired) as error:
        errors.append(repr(error))
        clean = False
    return clean, errors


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
    if not args.approval_reference.strip():
        parser.error("human approval reference must not be blank")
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
        for name, directory in (("runServerTwoClients", "server"), ("runClientA", "client-a"), ("runClientB", "client-b")):
            validate_launch(specs[name], root / directory, directory == "server", root, port, two_clients=True)
        marker = root / "server" / MARKER
        expected_marker = marker_bytes(root, "world", port)
        initial_receipt_hash = None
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
            prior_bytes = prior.read_bytes()
            before = verify_restart(world, json.loads(prior_bytes), launch_hash,
                                    frozen["source"]["manifestSha256"], properties_hash)
            initial_receipt_hash = hashlib.sha256(prior_bytes).hexdigest()
        names = ("client-a", "client-b")
        shots_before = {name: capture_screenshot_baseline(root / name / "screenshots") for name in names}
        artifacts = [output, *(attempt / f"{args.stage}-{name}.log" for name in ("server", *names)),
                     *(attempt / f"{args.stage}-{name}-screenshots" for name in names)]
        reserve_stage(attempt / f"{args.stage}.reserved", artifacts)
    except (OSError, ValueError, KeyError, TypeError) as error:
        parser.error(str(error))
    receipt = {"status": "inconclusive", "stage": args.stage, "launchSha256": launch_hash,
               "scope": "two actual client processes, NOT visual or gameplay acceptance",
               "approvalReference": args.approval_reference.strip(), "sourceManifest": frozen["source"]["manifestSha256"],
               "startedUtc": datetime.now(timezone.utc).isoformat(), "world": str(world),
               "serverPropertiesSha256": properties_hash, "beforeWorldFiles": before, "clients": {},
               "initialEvidenceSha256": initial_receipt_hash}
    server = None
    clients = []
    try:
        for name in ("runClientA", "runClientB"):
            Path(specs[name]["cwd"]).mkdir(exist_ok=True)
        if args.stage == "initial":
            with marker.open("xb") as stream:
                stream.write(expected_marker)
        with (attempt / f"{args.stage}-server.log").open("x") as sl, \
             (attempt / f"{args.stage}-client-a.log").open("x") as al, \
             (attempt / f"{args.stage}-client-b.log").open("x") as bl:
            server = launch(specs["runServerTwoClients"], sl, subprocess.PIPE, restart=args.stage == "restart")
            deadline = time.monotonic() + 360
            while "Done (" not in (attempt / f"{args.stage}-server.log").read_text(errors="replace"):
                if server.poll() is not None:
                    raise RuntimeError(f"server exited during startup: {server.returncode}")
                if time.monotonic() > deadline:
                    raise TimeoutError("server startup exceeded 360s")
                time.sleep(1)
            launch_clients(specs, (al, bl), clients)
            observe_window([server, *clients], args.seconds)
            receipt["status"] = "evidence_only"
    except Exception as error:
        receipt["error"] = repr(error)
        raise
    finally:
        clean, cleanup_errors = cleanup_processes(server, clients)
        receipt["serverExit"] = None if server is None else server.returncode
        receipt["cleanShutdown"] = clean
        if cleanup_errors:
            receipt.update(status="inconclusive", cleanupErrors=cleanup_errors)
        for name, client in zip(names, clients):
            row = {"exit": client.returncode, "log": str(attempt / f"{args.stage}-{name}.log"), "screenshots": []}
            receipt["clients"][name] = row
            try:
                row["screenshots"] = retain_stage_screenshots(root / name / "screenshots", shots_before[name],
                                                             attempt / f"{args.stage}-{name}-screenshots")
            except (OSError, ValueError) as error:
                receipt.update(status="inconclusive")
                row["screenshotError"] = str(error)
        if clean:
            try:
                receipt["afterWorldFiles"] = filesums(world)
            except (OSError, ValueError) as error:
                receipt.update(status="inconclusive", worldEvidenceError=str(error))
        # Vanilla saves effective server settings during startup; bind restart to
        # that post-stop file, not the raw prelaunch template it may have replaced.
        try:
            if validate_server_properties(server_properties, "world") != port:
                raise ValueError("post-stop server port differs from the prepared fixture")
            receipt["afterServerPropertiesSha256"] = digest(server_properties)
        except (OSError, ValueError) as error:
            receipt.update(status="inconclusive", settingsError=str(error))
        receipt["endedUtc"] = datetime.now(timezone.utc).isoformat()
        if len(clients) != 2 or not clean or not receipt.get("afterWorldFiles"):
            receipt["status"] = "inconclusive"
        atomic_new_json(output, receipt)


if __name__ == "__main__":
    main()
