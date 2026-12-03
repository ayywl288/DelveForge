"""验证编辑器在平台读取文件期间保存了新版本。"""
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "development"))
import tool


class FileVersionTest(unittest.TestCase):
    def test_long_utf8_line_can_be_read_to_the_next_line_and_eof(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "SKILL.md"
            for newline in (b"\n", b"\r\n"):
                with self.subTest(newline=newline):
                    source = newline.join((b"title", ("读a" * 11000).encode("utf-8"), b"end"))
                    path.write_bytes(source)
                    cursor, chunks = {}, []
                    for _ in range(10):
                        page = tool.read(path, cursor)
                        chunk = page["text"].encode("utf-8")
                        self.assertLessEqual(len(chunk), tool.MAX_PAGE)
                        chunks.append(chunk)
                        if page["eof"]:
                            break
                        cursor = {"start": page["next"], "byteOffset": page.get("nextByteOffset", 0)}
                    self.assertTrue(page["eof"])
                    self.assertEqual(source, b"".join(chunks))

    def test_eof_page_rechecks_version_after_editor_save(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "notes.txt"
            path.write_bytes(b"first\nsecond\n")
            fingerprint = tool.version

            def save_after_first_hash(target):
                digest = fingerprint(target)
                if target.read_bytes() == b"first\nsecond\n":
                    target.write_bytes(b"changed\n")
                return digest

            with patch.object(tool, "version", side_effect=save_after_first_hash):
                with self.assertRaisesRegex(ValueError, "已改变"):
                    tool.read(path, {"start": 4})
            self.assertEqual(b"changed\n", path.read_bytes())


if __name__ == "__main__":
    unittest.main()
