"""Run the layout gate on isolated POM trees, including missing root modules."""

from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[1]


class ModuleLayoutTest(unittest.TestCase):
    def setUp(self):
        self.folder = tempfile.TemporaryDirectory(prefix="llmgw-layout-")
        self.addCleanup(self.folder.cleanup)
        self.root = Path(self.folder.name)
        (self.root / "bin").mkdir()
        shutil.copy2(ROOT / "bin/check-module-layout.sh", self.root / "bin")
        poms = {
            "pom.xml": "<modules><module>llmgw-core</module>\n"
                       "<module>llmgw-provider</module>\n<module>llmgw-app</module></modules>",
            "llmgw-core/pom.xml": "",
            "llmgw-app/pom.xml": "",
            "llmgw-provider/pom.xml": "<packaging>pom</packaging><modules>\n"
                                      "<module>llmgw-provider-api</module>\n"
                                      "<module>llmgw-provider-local</module></modules>",
            "llmgw-provider/llmgw-provider-api/pom.xml":
                "<dependencies><dependency><artifactId>llmgw-core</artifactId>"
                "</dependency></dependencies>",
            "llmgw-provider/llmgw-provider-local/pom.xml":
                "<parent><artifactId>llmgw-provider</artifactId></parent>"
                "<dependencies><dependency><artifactId>llmgw-provider-api</artifactId>"
                "</dependency></dependencies>",
        }
        for path, body in poms.items():
            target = self.root / path
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text("<project>" + body + "</project>", encoding="utf-8")

    def run_gate(self):
        return subprocess.run(["bash", str(self.root / "bin/check-module-layout.sh")],
                              capture_output=True, text=True, check=False)

    def test_complete_module_tree_passes(self):
        result = self.run_gate()
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)

    def test_missing_declared_module_pom_fails(self):
        for path in ("llmgw-app/pom.xml", "llmgw-core/pom.xml",
                     "llmgw-provider/pom.xml",
                     "llmgw-provider/llmgw-provider-api/pom.xml",
                     "llmgw-provider/llmgw-provider-local/pom.xml"):
            with self.subTest(path=path):
                pom = self.root / path
                content = pom.read_bytes()
                pom.unlink()
                try:
                    result = self.run_gate()
                    self.assertNotEqual(0, result.returncode, result.stdout)
                    self.assertIn("missing file: " + path, result.stdout)
                finally:
                    pom.write_bytes(content)

    def test_multiline_module_declaration_is_checked(self):
        pom = self.root / "pom.xml"
        pom.write_text(pom.read_text().replace("<module>llmgw-app</module>",
                                             "<module>\n  llmgw-app\n</module>"))
        (self.root / "llmgw-app/pom.xml").unlink()
        result = self.run_gate()
        self.assertNotEqual(0, result.returncode)
        self.assertIn("missing file: llmgw-app/pom.xml", result.stdout)

    def test_malformed_root_pom_fails(self):
        (self.root / "pom.xml").write_text("<project><modules>")
        result = self.run_gate()
        self.assertNotEqual(0, result.returncode)
        self.assertIn("cannot parse root modules", result.stdout)


if __name__ == "__main__":
    unittest.main()
