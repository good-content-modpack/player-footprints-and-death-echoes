import copy
import importlib.util
import sys
import tempfile
import unittest
from pathlib import Path
from uuid import UUID
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parent / "visual-validation"))
from observation_authority import (capture_screenshot_baseline, filesums, owned_root, require_fresh_world,
                                   reserve_stage, retain_stage_screenshots, stage_screenshots, validate_launch, validate_server_properties,
                                   verify_restart)

runner_spec = importlib.util.spec_from_file_location("two_clients", Path(__file__).resolve().parent /
                                                    "visual-validation/run-two-client-qualification.py")
two_clients = importlib.util.module_from_spec(runner_spec)
runner_spec.loader.exec_module(two_clients)


class ObservationAuthorityTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.repo = Path(self.tmp.name).resolve()
        self.root = self.repo / "build/qualification/attempts" / str(UUID(int=42)) / "native"
        (self.root / "server").mkdir(parents=True)
        self.world = self.root / "server/world"
        self.properties = self.root / "server/server.properties"
        self.valid = "# disposable\r\nlevel-name=world\r\nonline-mode=false\r\nserver-ip=127.0.0.1\r\nserver-port=25585\r\n"
        self.properties.write_bytes(self.valid.encode())

    def test_fixture_properties_are_effective_and_unambiguous(self):
        self.assertEqual(25585, validate_server_properties(self.properties, "world"))
        for text in (self.valid + "level-name=other\n", self.valid + "server-port=25586\n",
                     self.valid.replace("level-name=world", "level-name=other"),
                     self.valid.replace("127.0.0.1", "0.0.0.0"),
                     self.valid + "other=value\\\r\nnext=ignored\r\n"):
            with self.subTest(text=text):
                self.properties.write_bytes(text.encode())
                with self.assertRaises(ValueError):
                    validate_server_properties(self.properties, "world")
                self.assertFalse(self.world.exists())

    def test_export_stays_bound_to_its_own_cwd_and_client_endpoint(self):
        self.assertEqual(self.root, owned_root(self.root, self.repo))
        client = self.root / "client"
        cmd = ["java", "-Dtraces.observationFixture=true", "-Dtraces.observationTwoClients=false", "Launcher",
               "--gameDir", str(client), "--quickPlayMultiplayer", "127.0.0.1:25585"]
        spec = {"command": cmd, "cwd": str(client), "environment": {}}
        validate_launch(spec, client, False, self.root, 25585)
        with self.assertRaises(ValueError):
            validate_launch(spec, client, False, self.root, 25586)
        external = self.repo / "ordinary-client"
        external.mkdir()
        for broken in ({**spec, "cwd": str(external)}, {**spec, "command": cmd + ["--gameDir", str(external)]}):
            with self.assertRaises(ValueError):
                validate_launch(broken, client, False, self.root, 25585)
        client.symlink_to(external, target_is_directory=True)
        with self.assertRaises(ValueError):
            validate_launch(spec, client, False, self.root, 25585)
        self.assertEqual([], list(external.iterdir()))

    def test_two_client_server_must_explicitly_disable_mutating_fixture_on_both_stages(self):
        server_dir = self.root / "server"
        cmd = ["java", "-Dtraces.observationFixture=false", "-Dtraces.observationTwoClients=true",
               f"-Dtraces.observationFixtureRoot={self.root}", "Launcher", "--nogui"]
        spec = {"command": cmd, "cwd": str(server_dir), "environment": {}}
        validate_launch(spec, server_dir, True, self.root, 25585, two_clients=True)
        for broken in (cmd + ["-Dtraces.observationFixture"], [part.replace("Fixture=false", "Fixture=true") for part in cmd]):
            with self.assertRaises(ValueError):
                validate_launch(spec | {"command": broken}, server_dir, True, self.root, 25585, two_clients=True)
        self.assertFalse(self.world.exists())

    def test_failed_second_spawn_preserves_first_in_cleanup_and_boundary_checks_final_sleep(self):
        first = Mock()
        retained = []
        specs = {"runClientA": {}, "runClientB": {}}
        with patch.object(two_clients, "launch", side_effect=[first, OSError("failed second spawn")]):
            with self.assertRaises(OSError):
                two_clients.launch_clients(specs, (None, None), retained)
        self.assertEqual([first], retained)
        server = Mock()
        with patch.object(two_clients, "stop", side_effect=[False, True]) as stop:
            self.assertEqual((True, []), two_clients.cleanup_processes(server, retained))
            self.assertIs(first, stop.call_args_list[0].args[0])
            self.assertIs(server, stop.call_args_list[1].args[0])
        late = Mock()
        late.poll.side_effect = [None, 0]
        clock = Mock(side_effect=[0.0, 0.0, 1.0])
        with self.assertRaisesRegex(RuntimeError, "observation boundary"):
            two_clients.observe_window([late], 1.0, clock=clock, sleep=Mock())

    def test_stage_reservation_and_screenshots_do_not_reuse_existing_evidence(self):
        path = self.root / "client-native.log"
        reservation = self.root / "native.reserved"
        path.write_text("retained")
        with self.assertRaises(ValueError):
            reserve_stage(reservation, [path])
        self.assertFalse(reservation.exists())
        self.assertEqual("retained", path.read_text())
        reserve_stage(reservation, [self.root / "future.log"])
        with self.assertRaises(FileExistsError):
            reserve_stage(reservation, [])
        shots = self.root / "client/screenshots"
        shots.mkdir(parents=True)
        old = shots / "old.png"; old.write_bytes(b"prior screenshot")
        before = capture_screenshot_baseline(shots)
        self.assertEqual([], stage_screenshots(shots, before))
        new = shots / "new.png"; new.write_bytes(b"new screenshot")
        self.assertEqual([str(new)], stage_screenshots(shots, before))
        old.write_bytes(b"actual changed bytes")
        self.assertEqual([str(new), str(old)], stage_screenshots(shots, before))
        first = self.root / "initial-client-a-screenshots"
        restart = self.root / "restart-client-a-screenshots"
        retained = retain_stage_screenshots(shots, before, first)
        self.assertEqual([str(first / "new.png"), str(first / "old.png")], retained)
        next_baseline = capture_screenshot_baseline(shots)
        self.assertEqual([], retain_stage_screenshots(shots, next_baseline, restart))
        old.write_bytes(b"restart bytes reusing same camera filename")
        self.assertEqual([str(restart / "old.png")], retain_stage_screenshots(shots, next_baseline, restart))
        self.assertEqual(b"actual changed bytes", (first / "old.png").read_bytes())

    def test_restart_matches_the_same_attempt_and_every_post_stop_save_file(self):
        require_fresh_world(self.world)
        self.world.mkdir()
        level = self.world / "level.dat"
        level.write_bytes(b"original fixture")
        traces = self.world / "data/traces/r.0.0.traces"
        traces.parent.mkdir(parents=True)
        traces.write_bytes(b"persisted footprint payload")
        with self.assertRaises(ValueError):
            require_fresh_world(self.world)
        initial = {"status": "evidence_only", "stage": "initial", "world": str(self.world), "serverExit": 0, "cleanShutdown": True,
                   "launchSha256": "original launch", "sourceManifest": "same sources", "afterServerPropertiesSha256": "same settings",
                   "afterWorldFiles": filesums(self.world)}
        self.assertEqual(initial["afterWorldFiles"], verify_restart(self.world, initial, "original launch", "same sources", "same settings"))
        with self.assertRaises(ValueError):
            verify_restart(self.world, initial | {"cleanShutdown": False}, "original launch", "same sources", "same settings")
        invalid_identity = copy.copy(initial)
        invalid_identity["world"] = str(self.repo / "other/world")
        with self.assertRaises(ValueError):
            verify_restart(self.world, invalid_identity, "original launch", "same sources", "same settings")
        level.write_bytes(b"changed fixture")
        with self.assertRaises(ValueError):
            verify_restart(self.world, initial, "original launch", "same sources", "same settings")
        self.assertEqual(b"changed fixture", level.read_bytes())
        level.write_bytes(b"original fixture")
        traces.unlink()
        with self.assertRaises(ValueError):
            verify_restart(self.world, initial, "original launch", "same sources", "same settings")
        self.assertFalse(traces.exists(), "verification must never silently reseed lost trace data")
