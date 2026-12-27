import copy
import sys
import tempfile
import unittest
from pathlib import Path
from uuid import UUID

sys.path.insert(0, str(Path(__file__).resolve().parent / "visual-validation"))
from observation_authority import filesums, owned_root, require_fresh_world, validate_launch, validate_server_properties, verify_restart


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

    def test_restart_matches_the_same_attempt_and_every_post_stop_save_file(self):
        require_fresh_world(self.world)
        self.world.mkdir()
        level = self.world / "level.dat"
        level.write_bytes(b"original fixture")
        (self.world / "regions.dat").write_bytes(b"payload")
        with self.assertRaises(ValueError):
            require_fresh_world(self.world)
        initial = {"status": "evidence_only", "stage": "initial", "world": str(self.world), "serverExit": 0,
                   "launchSha256": "original launch", "sourceManifest": "same sources", "afterServerPropertiesSha256": "same settings",
                   "afterWorldFiles": filesums(self.world)}
        self.assertEqual(initial["afterWorldFiles"], verify_restart(self.world, initial, "original launch", "same sources", "same settings"))
        invalid_identity = copy.copy(initial)
        invalid_identity["world"] = str(self.repo / "other/world")
        with self.assertRaises(ValueError):
            verify_restart(self.world, invalid_identity, "original launch", "same sources", "same settings")
        level.write_bytes(b"changed fixture")
        with self.assertRaises(ValueError):
            verify_restart(self.world, initial, "original launch", "same sources", "same settings")
        self.assertEqual(b"changed fixture", level.read_bytes())
