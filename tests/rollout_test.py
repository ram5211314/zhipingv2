"""Control-flow tests using copies of the shipped Compose files. No daemon needed."""
import argparse
import importlib.util
from contextlib import contextmanager
import json
import os
from pathlib import Path
import shutil
import sys
import tempfile
import unittest
from unittest.mock import MagicMock, patch

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location("rollout", ROOT / "deploy/rollout.py")
rollout = importlib.util.module_from_spec(spec)
with patch.dict(sys.modules, {"fcntl": MagicMock()}):
    spec.loader.exec_module(rollout)
OP = vars(rollout)


@contextmanager
def isolated():
    old = Path.cwd()
    with tempfile.TemporaryDirectory() as tmp:
        os.chdir(tmp)
        try:
            for name in OP["FILES"]:
                shutil.copyfile(ROOT / name, name)
            Path(".env").write_text("COMPOSE_FILE=" + ":".join(OP["FILES"]) + "\n")
            Path(".private").mkdir()
            Path(".private/accounts").touch()
            Path(".rollout").mkdir()
            with patch.dict(os.environ, {}, clear=True):
                yield
        finally:
            os.chdir(old)


def refs(digit):
    return {name: f"zhipingv2/{name}:zp-{digit * 64}" for name in OP["APPS"]}


class Rollout(unittest.TestCase):
    def setUp(self):
        cm = isolated()
        cm.__enter__()
        self.addCleanup(cm.__exit__, None, None, None)
        self.args = argparse.Namespace(action="apply", package=Path("test"), sha256="0" * 64)
        self.state = Path(".rollout/pending.json")
        rows = {key: ("uid", "container", "running", "healthy") for key in set(OP["APPS"]) | OP["INFRA"]}
        snapshot = Path("backups/example")
        snapshot.mkdir(parents=True)
        (snapshot / "layout").write_text("https-full")
        mocked = {
            "compose": MagicMock(return_value="https"), "run": MagicMock(return_value=str(snapshot)),
            "containers": MagicMock(return_value=rows), "validate": MagicMock(), "pin": MagicMock(return_value=refs("a")),
            "load": MagicMock(return_value=refs("b")), "activate": MagicMock(),
        }
        mock = patch.dict(OP, mocked)
        mock.start()
        self.addCleanup(mock.stop)
        self.ops = mocked

    def test_pinning_changes_only_image_tags(self):
        layout = OP["layout"]()
        OP["select_images"](refs("b"))
        self.assertEqual(layout, OP["layout"]())
        combined = "".join(Path(name).read_text() for name in OP["FILES"])
        for ref in refs("b").values():
            self.assertEqual(combined.count(ref), 1)
        with Path("compose.yaml").open("a") as f:
            f.write("# configuration changed\n")
        self.assertNotEqual(layout, OP["layout"]())

    def test_truncated_archive_never_loaded(self):
        folder = self.args.package
        folder.mkdir()
        manifest = folder / "manifest.json"
        OP["write"](manifest, dict(compatibility=OP["COMPATIBILITY"], layout=OP["layout"](), sha256="0"*64))
        (folder / "apps.tar.gz").write_bytes(b"partial archive")
        with self.assertRaisesRegex(RuntimeError, "Archive checksum mismatch"):
            REAL_LOAD(folder, OP["checksum"](manifest))
        self.ops["run"].assert_not_called()

    def test_interruption_blocks_switch_until_recovered(self):
        OP["write"](self.state, dict(layout=OP["layout"](), images=refs("a"),
                                     infra={name: "container" for name in OP["INFRA"]}))
        with self.assertRaisesRegex(RuntimeError, "Incomplete update"):
            OP["switch"](self.args)
        self.args.action = "recover"
        OP["switch"](self.args)
        self.ops["activate"].assert_called_once_with(refs("a"))
        self.assertFalse(self.state.exists())

    def test_recovery_never_targets_replaced_database(self):
        OP["write"](self.state, dict(layout=OP["layout"](), images=refs("a"),
                                     infra={name: "container" for name in OP["INFRA"]}))
        self.ops["containers"].return_value["db"] = ("uid", "other", "running", "healthy")
        self.args.action = "recover"
        with self.assertRaisesRegex(RuntimeError, "Infrastructure changed"):
            OP["switch"](self.args)
        self.ops["activate"].assert_not_called()
        self.assertTrue(self.state.exists())

    def test_no_https_configuration_rejected_without_docker(self):
        Path(".env").write_text("COMPOSE_FILE=compose.yaml\n")
        with self.assertRaisesRegex(RuntimeError, "HTTPS full layout required"):
            OP["switch"](self.args)
        self.ops["compose"].assert_not_called()

    def test_backup_failure_reopens_original_only(self):
        self.ops["run"].side_effect = RuntimeError("backup failed")
        self.assertEqual(OP["switch"](self.args), 1)
        self.ops["activate"].assert_called_once_with(refs("a"))
        self.assertFalse(self.state.exists())

    def test_unrecoverable_failure_keeps_journal(self):
        self.ops["activate"].side_effect = [RuntimeError("bad update"), RuntimeError("bad recovery")]
        with self.assertRaisesRegex(RuntimeError, "bad recovery"):
            OP["switch"](self.args)
        self.assertEqual(json.loads(self.state.read_text())["images"], refs("a"))
        self.assertFalse(Path(".rollout/previous.json").exists())

    def test_drift_blocks_manual_rollback_before_stop(self):
        self.assertEqual(OP["switch"](self.args), 0)
        self.args.action = "rollback"
        self.ops["compose"].reset_mock()
        with self.assertRaisesRegex(RuntimeError, "does not match"):
            OP["switch"](self.args)
        self.assertNotIn("stop", [x.args[0] for x in self.ops["compose"].call_args_list])

    def inspect(self, directory):
        self.ops["compose"].return_value = "abc"
        self.ops["run"].return_value = json.dumps([
            {"Config": {"Labels": {"com.docker.compose.service": name,
                                   "com.docker.compose.project.working_dir": str(directory)}},
             "Image": "uid", "Id": "cid", "State": {"Status": "running"}}
            for name in ("server", "nacos", "objects")])
        return REAL_CONTAINERS()

    def test_missing_health_is_allowed_only_for_specific_infrastructure(self):
        rows = self.inspect(Path.cwd())
        self.assertTrue(OP["healthy"](rows["nacos"]))
        self.assertTrue(OP["healthy"](rows["objects"]))
        self.assertFalse(OP["healthy"](rows["server"]))

    def test_wrong_project_folder_is_rejected(self):
        with self.assertRaisesRegex(RuntimeError, "Project directory"):
            self.inspect("/other/path")


REAL_LOAD = OP["load"]
REAL_CONTAINERS = OP["containers"]
if __name__ == "__main__":
    unittest.main()
