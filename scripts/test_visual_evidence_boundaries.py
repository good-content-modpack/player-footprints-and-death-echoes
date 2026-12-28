import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

VISUAL = Path(__file__).resolve().parent / "visual-validation"
sys.path.insert(0, str(VISUAL))
from shader_receipt import PACK, snapshot


class VisualEvidenceBoundariesTest(unittest.TestCase):
    def unit_shell(self, commands, *args):
        return subprocess.run(["bash", "-c", 'source "$1"; shift;\n' + commands, "visual-unit",
                               str(VISUAL / "visual-safety.sh"), *map(str, args)],
                              text=True, capture_output=True, check=False)

    def test_exit_wait_accepts_slow_clean_save_and_refuses_failure_or_timeout(self):
        commands = 'n=0; kill() { (( n++ < 2 )); }; sleep() { (( SECONDS++ )); }; '
        self.assertEqual(0, self.unit_shell(commands + 'wait() { return 0; }; wait_for_visual_exit 1 8').returncode)
        self.assertEqual(9, self.unit_shell(commands + 'wait() { return 9; }; wait_for_visual_exit 1 8').returncode)
        timeout = self.unit_shell('kill() { return 0; }; sleep() { (( SECONDS++ )); }; wait_for_visual_exit 1 1')
        self.assertEqual(124, timeout.returncode, timeout.stderr)

    def test_shared_x11_alias_is_refused_without_chmod_or_provisioning(self):
        with tempfile.TemporaryDirectory() as folder:
            real = Path(folder) / "foreign"
            real.mkdir(mode=0o700)
            aliased = Path(folder) / "socket"
            aliased.symlink_to(real, target_is_directory=True)
            refused = self.unit_shell('chmod() { exit 99; }; require_system_x11_socket "$1"', aliased)
            self.assertEqual(1, refused.returncode, refused.stderr)
            self.assertEqual(0o700, real.stat().st_mode & 0o777)
            self.assertEqual([], list(real.iterdir()))

    def test_shader_reference_resolves_relative_to_caller_and_json_round_trips(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            relative = 'quote"back\\slash'
            pack = root / relative
            pack.mkdir()
            shader_dir = VISUAL.parent / "shader-validation"
            source = (shader_dir / "run.sh").read_text()
            prefix = source[source.index('PACK_INPUT='):source.index('DEPS=')]
            resolved = subprocess.check_output(["bash", "-c", prefix + '\nprintf "%s" "$PACK_ROOT"'],
                                               cwd=root, env=os.environ | {"TRACES_REFERENCE_PACK": relative}, text=True)
            self.assertEqual(str(pack.resolve()), resolved)
            receipt = root / "deps.json"
            subprocess.run([sys.executable, "-B", str(shader_dir / "dependency_receipt.py"),
                            str(receipt), resolved, PACK, "a" * 64], check=True)
            self.assertEqual(str(pack.resolve()), json.loads(receipt.read_text())["referencePack"])

    def test_shader_snapshot_is_bound_to_installed_zip_and_both_settings(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            pack = root / "shaderpacks" / PACK
            pack.parent.mkdir()
            pack.write_bytes(b"pinned zip fixture")
            config = root / "config/oculus.properties"
            config.parent.mkdir()
            config.write_text(f"shaderPack={PACK}\nenableShaders=true\n")
            options = root / "options.txt"
            options.write_text("version:3465\n")
            expected = hashlib.sha256(pack.read_bytes()).hexdigest()
            initial = snapshot(root, expected)
            options.write_text("version:3465\nnew:setting\n")
            self.assertNotEqual(initial["clientOptions"], snapshot(root, expected)["clientOptions"])
            config.write_text(f"shaderPack={PACK}\nenableShaders=true\nenableShaders:false\n")
            with self.assertRaises(ValueError):
                snapshot(root, expected)
            config.write_text(f"shaderPack={PACK}\nenableShaders=true\n")
            pack.write_bytes(b"unexpected staged zip")
            with self.assertRaises(ValueError):
                snapshot(root, expected)


if __name__ == "__main__":
    unittest.main()
