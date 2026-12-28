#!/usr/bin/env python3
"""Read-only evidence gate. It cannot create actors, workloads or performance samples.

Input is a JSON file matching docs/isolated-suite.md. Missing/inconsistent evidence is
INCONCLUSIVE, never a fabricated pass. 16/32 actors are always diagnostic.
"""
import argparse
import json
import math
from pathlib import Path
import re

CASES = {"dispersed-clear", "dispersed-rain", "dense-clear", "dense-rain",
         "cold-read-reconnect", "long-save"}
CANDIDATES = ("redesigned", "pre-redesign", "no-traces")
CORE = {"dispersed-clear", "dispersed-rain", "dense-clear", "dense-rain"}


def finite_number(value):
    try:
        if type(value) in (int, float) and math.isfinite(value) and value >= 0:
            return value
    except OverflowError:
        pass
    raise ValueError("metrics must be nonnegative finite numbers, not booleans")


def array(value):
    if not isinstance(value, list):
        raise ValueError("expected an explicit array")
    return value


def percentile(values, q):
    if not array(values):
        raise ValueError("missing sample values")
    return sorted(map(finite_number, values))[math.ceil(q * len(values)) - 1]


def seed_identity(value):
    if isinstance(value, str) and re.fullmatch(r"[+-]?[0-9]{1,19}", value.strip()):
        value = int(value.strip())
    if type(value) is not int or not -(2**63) <= value < 2**63:
        raise ValueError("expected a comparable signed 64-bit seed")
    return value


def hash_identity(value):
    if not isinstance(value, str) or not re.fullmatch(r"[a-fA-F0-9]{64}", value):
        raise ValueError("expected a SHA-256 evidence digest")
    return value.lower()


def path_identity(value):
    if not isinstance(value, str) or not value.strip() or "\0" in value:
        raise ValueError("expected a nonblank evidence path")
    return Path(value.strip()).resolve()


def evaluate(input_data):
    issues = []
    comparisons = []
    try:
        rows = array(input_data["runs"])
    except (TypeError, KeyError, ValueError):
        rows = []
        issues.append("missing or invalid runs array")
    selected = {}
    world_owners = {}
    reused_worlds = set()
    for row in rows:
        try:
            candidate, actors, case = row["candidate"], row["actors"], row["case"]
            if candidate not in CANDIDATES or type(actors) is not int or actors not in (8, 16, 32):
                raise ValueError("unknown candidate or actor count")
            if case not in CASES:
                raise ValueError("unknown case label")
            key = (candidate, actors, case)
            if key in selected:
                raise ValueError("duplicate attempt; preserve separate evidence and choose explicitly")
            world = path_identity(row["worldPath"])
            if world_owners.setdefault(world, candidate) != candidate:
                reused_worlds.add(world)
                issues.append(f"{candidate}/{actors}/{case}: candidate worlds must be separate across all tiers: {world}")
            selected[key] = row
        except (KeyError, TypeError, ValueError, OSError, RuntimeError) as error:
            issues.append(f"invalid run row: {error}")
    for actors, cases in ((8, CASES), (16, CORE), (32, CORE)):
        for case in sorted(cases):
            trio = [selected.get((name, actors, case)) for name in CANDIDATES]
            if any(row is None for row in trio):
                issues.append(f"{actors}/{case}: missing redesigned/pre-redesign/no-traces parallel run")
                continue
            try:
                if len({seed_identity(row.get("seed")) for row in trio}) != 1 or \
                        len({hash_identity(row.get("workloadSha256")) for row in trio}) != 1:
                    raise ValueError("mismatching inputs")
            except ValueError as error:
                issues.append(f"{actors}/{case}: seed/workload parity absent: {error}")
    healthy_notes = []
    results = []
    for (candidate, actors, case), row in sorted(selected.items()):
        failures = []
        try:
            real, synthetic = row["realClients"], row["syntheticActors"]
            if type(real) is not int or type(synthetic) is not int or not 2 <= real <= actors or \
                    synthetic != actors - real or (actors == 8 and real != 2):
                failures.append("exactly two actual clients at eight actors; all remaining actors explicitly synthetic")
            actor_ids = array(row["syntheticActorIds"])
            if any(not isinstance(value, str) or not value.strip() for value in actor_ids) or len(set(actor_ids)) != synthetic or len(actor_ids) != synthetic:
                failures.append("missing or duplicate synthetic actor identifiers")
            windows = [finite_number(row[key]) for key in ("warmupSeconds", "steadySeconds", "heapObservationSeconds")]
            if any(actual < required for actual, required in zip(windows, (600, 1200, 1800))):
                failures.append("10m warmup / 20m steady / 30m heap window incomplete")
            if row["worldSchema"] != ("v4" if candidate == "redesigned" else "v3" if candidate == "pre-redesign" else "none"):
                failures.append("candidate world schema mismatch")
            hash_identity(row["sourceManifestSha256"])
            if not isinstance(row.get("renderer"), str) or not row["renderer"].strip():
                failures.append("missing renderer evidence")
            if path_identity(row["worldPath"]) in reused_worlds:
                failures.append("world reused across candidates")
            logs = {path_identity(row[field]) for field in ("serverLog", "clientALog", "clientBLog")}
            if len(logs) != 3:
                failures.append("server, client A and client B require distinct logs")
            tps = percentile(row["tps"], 0.05)
            if finite_number(row["tpsWindowSeconds"]) != 60 or len(row["tps"]) < 20:
                failures.append("sustained TPS needs >=20 independent 60-second steady windows")
            tick_p95 = percentile(row["tickMs"], 0.95)
            tick_p99 = percentile(row["tickMs"], 0.99)
            notes = array(row["healthyDurableNoteMs"])
            note_p95 = percentile(notes, 0.95) if notes else None
            note_p99 = percentile(notes, 0.99) if notes else None
            client_frames = {key: percentile(row["clientFrameMs"][key], 0.95) for key in ("a", "b")}
            start_heap, end_heap = map(finite_number, array(row["postGcHeapMiB"]))
            if start_heap <= 0:
                failures.append("post-GC heap floors invalid")
            if actors == 8 and end_heap - start_heap > max(128, 0.10 * start_heap):
                failures.append("post-GC retained heap growth exceeds gate")
            if array(row["budgetViolations"]):
                failures.append("configured tile/record/encoded-byte/pinned/I-O budget violation")
            if array(row["outageIntervals"]):
                failures.append("healthy note window must exclude outages; use the fault tier")
            if row.get("gcBookendInLatencySamples") is not False:
                failures.append("GC bookend exclusion must be explicit false")
            if actors == 8 and candidate == "redesigned":
                if min(row["tps"]) < 19 or tick_p95 > 50 or tick_p99 > 100:
                    failures.append("eight-actor TPS/tick threshold")
                if client_frames["a"] > 50 or client_frames["b"] > 50:
                    failures.append("eight-actor per-client frame threshold")
                if note_p95 is None or note_p95 > 5000 or note_p99 > 15000:
                    failures.append("eight-actor healthy durable-note threshold or missing sample")
                if not failures:
                    healthy_notes.extend(notes)
            metrics = {"tpsP05": tps, "tickP95Ms": tick_p95, "tickP99Ms": tick_p99,
                       "noteP95Ms": note_p95, "noteP99Ms": note_p99, "clientFrameP95Ms": client_frames}
        except (KeyError, ValueError, TypeError, IndexError, OSError, RuntimeError) as error:
            failures.append(f"missing/invalid metric: {error}")
            metrics = {}
        if failures:
            issues.append(f"{candidate}/{actors}/{case}: " + "; ".join(failures))
        results.append({"candidate": candidate, "actors": actors, "case": case,
                        "status": "diagnostic" if actors != 8 else "failed_or_inconclusive" if failures else "metrics_in_bounds",
                        "metrics": metrics, "issues": failures})
    if len(healthy_notes) < 100:
        issues.append(f"eight-actor redesigned healthy notes: {len(healthy_notes)} < 100")
    for case in CASES:
        redesign = next((r for r in results if r["candidate"] == "redesigned" and r["actors"] == 8 and r["case"] == case), None)
        if not redesign or not redesign["metrics"]:
            continue
        for baseline in ("pre-redesign", "no-traces"):
            old = next((r for r in results if r["candidate"] == baseline and r["actors"] == 8 and r["case"] == case), None)
            if old and old["metrics"]:
                for field in ("tickP95Ms", "tickP99Ms"):
                    prior = old["metrics"][field]
                    if prior and redesign["metrics"][field] > prior * 1.1:
                        comparisons.append(f"{case}: {field} > 110% of {baseline}; investigate")
    # A numeric gate is only one layer; human assessment of screenshots, errors,
    # save integrity and baseline regressions is required before any overall PASS.
    return {"status": "inconclusive" if issues else "numeric_eight_actor_gate_only",
            "issues": issues, "baselineInvestigations": sorted(comparisons), "runs": results,
            "warning": "No real-client, save-integrity or full-pack acceptance is inferred. 16/32 are diagnostics."}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("evidence", type=Path)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if args.output.exists():
        parser.error("refusing to overwrite a prior assessment")
    verdict = evaluate(json.loads(args.evidence.read_text()))
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with args.output.open("x") as stream:
        json.dump(verdict, stream, indent=2, sort_keys=True)
        stream.write("\n")
    print(verdict["status"])


if __name__ == "__main__":
    main()
