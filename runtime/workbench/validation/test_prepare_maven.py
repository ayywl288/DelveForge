"""新项目只发布一次 Maven 设置，并保留已有配置和文件系统边界。"""
import os
from pathlib import Path
import sys
import tempfile
import unittest
import uuid

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "development"))
from prepare_maven import prepare


class PrepareMavenTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.state = Path(directory.name)
        self.project = str(uuid.uuid4())
        self.folder = self.state / "projects" / self.project / "home/.m2"

    def test_new_settings_are_complete_and_existing_bytes_are_untouched(self):
        prepare(self.state, self.project, b"<settings/>")
        target = self.folder / "settings.xml"
        self.assertEqual([target], list(self.folder.iterdir()))
        self.assertEqual(b"<settings/>", target.read_bytes())
        target.write_bytes(b"custom settings")
        modified = target.stat().st_mtime_ns
        prepare(self.state, self.project, b"new defaults")
        self.assertEqual((b"custom settings", modified), (target.read_bytes(), target.stat().st_mtime_ns))

    def test_existing_hardlink_is_untouched(self):
        self.folder.mkdir(parents=True)
        other = self.state / "settings-custom.xml"
        other.write_bytes(b"custom")
        target = self.folder / "settings.xml"
        os.link(other, target)
        prepare(self.state, self.project, b"defaults")
        self.assertTrue(target.samefile(other))
        self.assertEqual(b"custom", target.read_bytes())

    def test_symlinked_directory_is_rejected(self):
        self.folder.parent.mkdir(parents=True)
        external = self.state / "external"
        external.mkdir()
        try:
            self.folder.symlink_to(external, target_is_directory=True)
        except OSError as failure:
            if os.name == "nt" and failure.winerror == 1314:
                self.skipTest("Windows 当前用户无创建符号链接的权限")
            raise
        with self.assertRaises(ValueError):
            prepare(self.state, self.project, b"defaults")
        self.assertEqual([], list(external.iterdir()))


if __name__ == "__main__":
    unittest.main()
