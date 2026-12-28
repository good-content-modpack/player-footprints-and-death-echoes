"""Unrun source tests for the offline numeric assessor; included in verifyNativeSetup."""
import importlib.util
from pathlib import Path
import unittest

path = Path(__file__).parent / "qualification/assess_performance.py"
spec = importlib.util.spec_from_file_location("assess_performance", path)
assessor = importlib.util.module_from_spec(spec)
spec.loader.exec_module(assessor)


class QualificationAssessorTest(unittest.TestCase):
    @staticmethod
    def row(candidate="redesigned", actors=8, case="dense-clear"):
        prefix = f"/example/{candidate}/{actors}/{case}"
        return {"candidate": candidate, "actors": actors, "case": case, "seed": 0, "workloadSha256": "a" * 64,
                "sourceManifestSha256": "b" * 64, "worldSchema": {"redesigned": "v4", "pre-redesign": "v3", "no-traces": "none"}[candidate],
                "worldPath": prefix + "/world", "serverLog": prefix + "/server.log", "clientALog": prefix + "/a.log",
                "clientBLog": prefix + "/b.log", "renderer": "test", "realClients": 2, "syntheticActors": actors - 2,
                "syntheticActorIds": [str(i) for i in range(actors - 2)], "warmupSeconds": 600, "steadySeconds": 1200,
                "heapObservationSeconds": 1800, "tpsWindowSeconds": 60, "tps": [20] * 20, "tickMs": [10],
                "healthyDurableNoteMs": [100] * 20, "clientFrameMs": {"a": [8], "b": [9]}, "postGcHeapMiB": [400, 420],
                "budgetViolations": [], "outageIntervals": [], "gcBookendInLatencySamples": False}

    def test_full_normal_and_diagnostic_parity_accepts_zero_but_not_blank_inputs(self):
        rows = [self.row(candidate, actors, case) for actors in (8, 16, 32)
                for case in (assessor.CASES if actors == 8 else assessor.CORE) for candidate in assessor.CANDIDATES]
        self.assertEqual("numeric_eight_actor_gate_only", assessor.evaluate({"runs": rows})["status"])
        missing_diagnostic = [row for row in rows if (row["candidate"], row["actors"], row["case"]) != ("pre-redesign", 32, "dense-rain")]
        self.assertTrue(any("32/dense-rain: missing" in issue for issue in assessor.evaluate({"runs": missing_diagnostic})["issues"]))
        for row in rows:
            if row["actors"] == 16 and row["case"] == "dense-clear":
                row.update(seed="  ", workloadSha256="  ")
        self.assertTrue(any("16/dense-clear: seed/workload parity absent" in issue for issue in assessor.evaluate({"runs": rows})["issues"]))

    def test_unknown_cases_do_not_fill_note_quota_and_cross_tier_world_alias_fails(self):
        invented = self.row(case="invented") | {"healthyDurableNoteMs": [100] * 100}
        result = assessor.evaluate({"runs": [invented]})
        self.assertTrue(any("unknown case label" in issue for issue in result["issues"]))
        self.assertTrue(any("healthy notes: 0 < 100" in issue for issue in result["issues"]))
        first = self.row()
        later = self.row("no-traces", 32, "dense-rain") | {"worldPath": first["worldPath"] + "/../world/"}
        result = assessor.evaluate({"runs": [first, later]})
        self.assertTrue(any("candidate worlds must be separate across all tiers" in issue for issue in result["issues"]))

    def test_bad_evidence_types_paths_and_actor_mix_are_not_numeric_passes(self):
        for changes, expected in (
            ({"realClients": 3, "syntheticActors": 5}, "exactly two actual clients"),
            ({"serverLog": "/tmp/evidence/server.log", "clientALog": "/tmp/evidence/./server.log"}, "distinct logs"),
            ({"warmupSeconds": float("inf")}, "finite numbers"),
            ({"postGcHeapMiB": [True, 300]}, "not booleans"),
            ({"budgetViolations": None}, "explicit array"),
            ({"outageIntervals": None}, "explicit array"),
            ({"gcBookendInLatencySamples": 0}, "explicit false"),
            ({"syntheticActorIds": "123456"}, "explicit array"),
            ({"syntheticActorIds": ["a", "b", "c", "d", "e", "f", "a"]}, "duplicate synthetic actor"),
        ):
            with self.subTest(changes=changes):
                run = assessor.evaluate({"runs": [self.row() | changes]})["runs"][0]
                self.assertTrue(any(expected in issue for issue in run["issues"]), run["issues"])
        valid = self.row()
        del valid["outageIntervals"]
        self.assertTrue(any("outageIntervals" in issue for issue in assessor.evaluate({"runs": [valid]})["runs"][0]["issues"]))

    def test_invalid_runs_and_non_scalar_seed_return_inconclusive(self):
        for bad in (None, {"runs": None}, {"runs": [None]}):
            with self.subTest(bad=bad):
                result = assessor.evaluate(bad)
                self.assertEqual("inconclusive", result["status"])
                self.assertTrue(any("invalid run" in issue for issue in result["issues"]))
        rows = [self.row(candidate) for candidate in assessor.CANDIDATES]
        rows[0]["seed"] = [1, 2]
        result = assessor.evaluate({"runs": rows})
        self.assertEqual("inconclusive", result["status"])
        self.assertTrue(any("comparable signed 64-bit seed" in issue for issue in result["issues"]))

    def test_missing_evidence_never_passes(self):
        result = assessor.evaluate({"runs": []})
        self.assertEqual("inconclusive", result["status"])
        self.assertTrue(any("missing" in issue for issue in result["issues"]))

    def test_forged_same_world_cannot_pass_schema_parity(self):
        rows = []
        for candidate, schema in (("redesigned", "v4"), ("pre-redesign", "v3"), ("no-traces", "none")):
            rows.append({"candidate": candidate, "actors": 8, "case": "dense-clear",
                         "worldSchema": schema, "worldPath": "/same/valued/world"})
        result = assessor.evaluate({"runs": rows})
        self.assertEqual("inconclusive", result["status"])
        self.assertTrue(any("candidate worlds must be separate" in issue for issue in result["issues"]))

    def test_nearest_rank_and_invalid_samples(self):
        self.assertEqual(4, assessor.percentile([4, 1, 2, 3], 0.95))
        with self.assertRaises(ValueError):
            assessor.percentile([float("nan")], 0.95)
        with self.assertRaises(ValueError):
            assessor.percentile([], 0.99)
        with self.assertRaises(ValueError):
            assessor.percentile([True], 0.99)
        with self.assertRaises(ValueError):
            assessor.percentile([10 ** 400], 0.99)


if __name__ == "__main__":
    unittest.main()
