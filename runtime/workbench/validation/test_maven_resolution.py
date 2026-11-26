"""使用临时 file 仓库验证 Maven 来源、校验和同项目离线复用。"""
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
import xml.etree.ElementTree as ET
import zipfile


MAVEN = shutil.which("mvn")
SETTINGS = Path(__file__).resolve().parents[1] / "development" / "maven-settings.xml"
CENTRAL = "https://repo.maven.apache.org/maven2"
PUBLIC_ID = "delveforge-public-central"


def coordinate(artifact):
    return f"<groupId>fixture</groupId><artifactId>{artifact}</artifactId><version>1</version>"


def publish(remote, artifact, packaging="pom"):
    directory = remote / "fixture" / artifact / "1"
    directory.mkdir(parents=True)
    pom = directory / f"{artifact}-1.pom"
    pom.write_text(f"<project><modelVersion>4.0.0</modelVersion>{coordinate(artifact)}"
                   f"<packaging>{packaging}</packaging></project>", encoding="utf-8")
    files = [pom]
    if packaging == "jar":
        jar = directory / f"{artifact}-1.jar"
        with zipfile.ZipFile(jar, "w") as archive:
            archive.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\n\r\n")
        files.append(jar)
    for file in files:
        file.with_suffix(file.suffix + ".sha1").write_text(hashlib.sha1(file.read_bytes()).hexdigest(),
                                                          encoding="ascii")
    return directory


@unittest.skipUnless(MAVEN, "需要 PATH 中已安装的 Maven")
class MavenResolutionTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.local = self.root / "project-state" / "maven"
        self.public = self.root / "central"
        self.public.mkdir()
        self.global_settings = self.root / "global.xml"
        self.global_settings.write_text("<settings/>", encoding="utf-8")
        self.settings = self.root / "settings.xml"
        settings = ET.parse(SETTINGS)
        mirror = settings.find("./mirrors/mirror")
        self.assertEqual("central", mirror.findtext("mirrorOf"))
        self.assertEqual(CENTRAL, mirror.findtext("url"))
        self.assertEqual("/state/cache/maven", settings.findtext("localRepository"))
        mirror.find("url").text = self.public.as_uri()
        settings.find("localRepository").text = str(self.local)
        settings.write(self.settings, encoding="utf-8")

    def project(self, bom=None, extension=None, private=None):
        parts = ["<project><modelVersion>4.0.0</modelVersion>", coordinate("client"), "<packaging>pom</packaging>"]
        if private:
            parts.append(f"<repositories><repository><id>project-private</id><url>{private.as_uri()}</url>"
                         "</repository></repositories>")
        if bom:
            parts.append(f"<dependencyManagement><dependencies><dependency>{coordinate(bom)}"
                         "<type>pom</type><scope>import</scope></dependency></dependencies></dependencyManagement>")
        if extension:
            parts.append(f"<build><extensions><extension>{coordinate(extension)}</extension></extensions></build>")
        parts.append("</project>")
        (self.root / "pom.xml").write_text("\n".join(parts), encoding="utf-8")

    def resolve(self, *, offline=False, settings=None, failure=None):
        command = [MAVEN, "-B", "-ntp", "-gs", str(self.global_settings), "-s", str(settings or self.settings)]
        if offline:
            command.append("-o")
        command.append("validate")
        environment = os.environ.copy()
        for name in ("MAVEN_ARGS", "MAVEN_OPTS"):
            environment.pop(name, None)
        result = subprocess.run(command, cwd=self.root, env=environment, stdout=subprocess.PIPE,
                                stderr=subprocess.STDOUT, text=True, errors="replace", timeout=120)
        if failure:
            self.assertNotEqual(0, result.returncode, result.stdout)
            self.assertIn(failure, result.stdout.lower(), result.stdout)
        else:
            self.assertEqual(0, result.returncode, result.stdout)

    def assert_origin(self, artifact, suffix, origin):
        metadata = self.local / "fixture" / artifact / "1" / "_remote.repositories"
        self.assertIn(f"{artifact}-1.{suffix}>{origin}=", metadata.read_text(encoding="ascii").splitlines())

    def test_warm_dependencies_and_extensions_remain_available_offline(self):
        publish(self.public, "existing-bom")
        self.project(bom="existing-bom")
        self.resolve()
        self.assert_origin("existing-bom", "pom", PUBLIC_ID)
        self.resolve(offline=True)

        publish(self.public, "new-extension", "jar")
        self.project(extension="new-extension")
        self.resolve(offline=True, failure="offline")
        self.resolve()
        self.assert_origin("new-extension", "jar", PUBLIC_ID)
        self.resolve(offline=True)

    def test_bad_checksums_reject_dependency_and_plugin_artifacts(self):
        for artifact, suffix in (("bad-bom", "pom"), ("bad-extension", "jar")):
            with self.subTest(artifact=artifact):
                directory = publish(self.public, artifact, suffix)
                (directory / f"{artifact}-1.{suffix}.sha1").write_text("0" * 40, encoding="ascii")
                if suffix == "jar":
                    self.project(extension=artifact)
                else:
                    self.project(bom=artifact)
                self.resolve(failure="checksum")
                self.assertFalse((self.local / "fixture" / artifact / "1" / f"{artifact}-1.{suffix}").exists())

    def test_private_artifact_is_only_available_from_its_own_source(self):
        private = self.root / "private"
        publish(private, "private-bom")
        self.project(bom="private-bom", private=private)
        self.resolve()
        self.assert_origin("private-bom", "pom", "project-private")
        self.resolve(offline=True)
        self.project(bom="private-bom")
        self.resolve(offline=True, failure="offline")


if __name__ == "__main__":
    unittest.main()
