import copy
import hashlib
import importlib.util
import io
import json
from pathlib import Path
import tempfile
import tarfile
import unittest
import zipfile

spec = importlib.util.spec_from_file_location("supply_chain", Path(__file__).with_name("check-supply-chain.py"))
audit = importlib.util.module_from_spec(spec)
spec.loader.exec_module(audit)
install_spec = importlib.util.spec_from_file_location("install_grype", Path(__file__).with_name("install-grype.py"))
installer = importlib.util.module_from_spec(install_spec)
install_spec.loader.exec_module(installer)


class ToolDownloadTest(unittest.TestCase):
    def test_checksum_and_archive_path_are_verified_before_installation(self):
        with tempfile.TemporaryDirectory() as folder:
            target = Path(folder) / "grype"
            data = io.BytesIO()
            with tarfile.open(fileobj=data, mode="w:gz") as archive:
                info = tarfile.TarInfo("grype")
                info.size = 6
                archive.addfile(info, io.BytesIO(b"binary"))
            payload = data.getvalue()
            with self.assertRaisesRegex(ValueError, "checksum"):
                installer.extract_grype(payload, "0" * 64, target)
            self.assertFalse(target.exists())
            installer.extract_grype(payload, hashlib.sha256(payload).hexdigest(), target)
            self.assertEqual(b"binary", target.read_bytes())

    def test_archive_without_expected_regular_binary_cannot_write_files(self):
        with tempfile.TemporaryDirectory() as folder:
            target = Path(folder) / "grype"
            data = io.BytesIO()
            with tarfile.open(fileobj=data, mode="w:gz") as archive:
                info = tarfile.TarInfo("../grype")
                info.size = 1
                archive.addfile(info, io.BytesIO(b"x"))
            payload = data.getvalue()
            with self.assertRaisesRegex(ValueError, "binary"):
                installer.extract_grype(payload, hashlib.sha256(payload).hexdigest(), target)
            self.assertFalse(target.exists())


class RuntimeBomTest(unittest.TestCase):
    def setUp(self):
        self.folder = tempfile.TemporaryDirectory()
        self.addCleanup(self.folder.cleanup)
        self.jar = Path(self.folder.name) / "app.jar"
        self.root = {"type": "application", "group": "example.gateway", "name": "gateway", "version": "1",
                     "licenses": [{"license": {"id": "Apache-2.0"}}]}

    def archive(self, name="lib", group="example.vendor", version="2"):
        data = io.BytesIO()
        with zipfile.ZipFile(data, "w") as archive:
            archive.writestr("META-INF/maven/vendor/lib/pom.properties",
                             f"groupId={group}\nartifactId={name}\nversion={version}\n")
        return data.getvalue()

    def write_jar(self, libraries):
        with zipfile.ZipFile(self.jar, "w") as archive:
            archive.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\nImplementation-Title: gateway\nImplementation-Version: 1\n")
            for name, payload in libraries:
                archive.writestr("BOOT-INF/lib/" + name, payload)

    def component(self, payload, group="example.vendor", name="lib", version="2"):
        purl = f"pkg:maven/{group}/{name}@{version}?type=jar"
        return {"type": "library", "group": group, "name": name, "version": version,
                "purl": purl, "bom-ref": purl,
                "hashes": [{"alg": "SHA-256", "content": hashlib.sha256(payload).hexdigest()}],
                "licenses": [{"license": {"id": "Apache-2.0"}}]}

    def bom(self, components):
        return {"bomFormat": "CycloneDX", "specVersion": "1.6", "version": 1,
                "metadata": {"component": copy.deepcopy(self.root)}, "components": components,
                "dependencies": [{"ref": "compile-only"}]}

    def test_only_packaged_components_survive_and_real_hash_is_recorded(self):
        payload = self.archive()
        self.write_jar([("lib-2.jar", payload)])
        component = self.component(payload)
        bom = self.bom([component, self.component(b"not packaged", name="processor")])
        result = audit.runtime_bom(self.jar, bom)
        self.assertEqual([component["purl"]], [c["purl"] for c in result.get("components", [])])
        self.assertNotIn("dependencies", result)
        self.assertEqual(hashlib.sha256(self.jar.read_bytes()).hexdigest(),
                         result["metadata"]["component"]["hashes"][0]["content"])

    def test_modified_external_jar_is_rejected_even_with_matching_coordinate(self):
        payload = self.archive()
        self.write_jar([("lib-2.jar", payload)])
        with self.assertRaisesRegex(ValueError, "unmapped"):
            audit.runtime_bom(self.jar, self.bom([self.component(b"different bytes")]))

    def test_notices_keep_original_license_bytes_but_exclude_java_classes(self):
        nested = io.BytesIO()
        with zipfile.ZipFile(nested, "w") as archive:
            archive.writestr("META-INF/LICENSE.txt", b"original license\r\n")
            archive.writestr("annotations/License.class", b"\xca\xfe\xba\xbe")
            archive.writestr("licenses/Implementation.class", b"\xca\xfe\xba\xbe")
        payload = nested.getvalue()
        self.write_jar([("lib-2.jar", payload)])
        bom = audit.runtime_bom(self.jar, self.bom([self.component(payload)]))
        output = Path(self.folder.name) / "notices"
        audit.write_notices(self.jar, bom, output)
        records = json.loads((output / "index.json").read_text())
        bundled = [item for item in records if "BOOT-INF/lib/" in item["source"]]
        self.assertEqual(["BOOT-INF/lib/lib-2.jar:META-INF/LICENSE.txt"], [item["source"] for item in bundled])
        self.assertEqual(b"original license\r\n", (output / bundled[0]["file"]).read_bytes())

    def test_packaging_added_component_requires_reviewed_exact_hash(self):
        payload = self.archive(name="packaging")
        self.write_jar([("packaging-2.jar", payload)])
        extra = self.component(payload, name="packaging")
        result = audit.runtime_bom(self.jar, self.bom([]), [extra])
        self.assertEqual(extra["purl"], result.get("components", [{}])[0].get("purl"))

    def test_first_party_uses_embedded_coordinate_and_actual_packaged_hash(self):
        payload = self.archive(group="example.gateway")
        self.write_jar([("lib-2.jar", payload)])
        component = self.component(b"previous build", group="example.gateway")
        result = audit.runtime_bom(self.jar, self.bom([component]))
        self.assertEqual(hashlib.sha256(payload).hexdigest(),
                         result.get("components", [{}])[0].get("hashes", [{}])[0].get("content"))

    def test_missing_license_empty_artifact_and_wrong_root_are_rejected(self):
        payload = self.archive()
        self.write_jar([("lib-2.jar", payload)])
        component = self.component(payload)
        component.pop("licenses")
        with self.assertRaisesRegex(ValueError, "license"):
            audit.runtime_bom(self.jar, self.bom([component]))
        bom = self.bom([self.component(payload)])
        bom["metadata"]["component"]["version"] = "wrong"
        with self.assertRaisesRegex(ValueError, "manifest"):
            audit.runtime_bom(self.jar, bom)
        self.write_jar([])
        with self.assertRaisesRegex(ValueError, "empty"):
            audit.runtime_bom(self.jar, self.bom([]))

    def test_unusable_vulnerability_database_never_counts_as_clean(self):
        valid = {"matches": [], "descriptor": {"db": {"status": {"valid": True},
                 "providers": {"github": {}, "nvd": {}}}}}
        self.assertEqual(0, audit.check_vulnerability_report(valid))
        invalid = copy.deepcopy(valid)
        invalid["descriptor"]["db"]["status"]["valid"] = False
        with self.assertRaisesRegex(ValueError, "database"):
            audit.check_vulnerability_report(invalid)
        invalid = copy.deepcopy(valid)
        invalid["descriptor"]["db"]["providers"].pop("nvd")
        with self.assertRaisesRegex(ValueError, "provider"):
            audit.check_vulnerability_report(invalid)

    def test_high_findings_cannot_pass_even_if_scanner_exit_was_zero(self):
        report = {"matches": [{"vulnerability": {"severity": "High"}}],
                  "descriptor": {"db": {"status": {"valid": True}, "providers": {"github": {}, "nvd": {}}}}}
        self.assertEqual(2, audit.check_vulnerability_report(report))

    def test_vex_only_applies_to_reviewed_component_without_cluster_code(self):
        payload = self.archive()
        self.write_jar([("lib-2.jar", payload)])
        purl = "pkg:maven/org.apache.tomcat.embed/tomcat-embed-core@11.0.29?type=jar"
        bom = self.bom([{"purl": purl}])
        vex = {"statements": [{"vulnerability": {"name": "CVE-2026-133325"},
                              "products": [{"@id": purl}], "status": "not_affected",
                              "justification": "vulnerable_code_not_present"}]}
        audit.verify_vex_absence(self.jar, bom, vex)
        with zipfile.ZipFile(self.jar, "a") as archive:
            archive.writestr("BOOT-INF/classes/org/apache/catalina/tribes/Cluster.class", b"class")
        with self.assertRaisesRegex(ValueError, "cluster"):
            audit.verify_vex_absence(self.jar, bom, vex)
        nested = io.BytesIO()
        with zipfile.ZipFile(nested, "w") as archive:
            archive.writestr("org/apache/catalina/tribes/Cluster.class", b"class")
        self.write_jar([("cluster.jar", nested.getvalue())])
        with self.assertRaisesRegex(ValueError, "cluster"):
            audit.verify_vex_absence(self.jar, bom, vex)
        nested = io.BytesIO()
        with zipfile.ZipFile(nested, "w") as archive:
            archive.writestr("META-INF/versions/17/org/apache/catalina/tribes/Cluster.class", b"class")
        self.write_jar([("multi-release-cluster.jar", nested.getvalue())])
        with self.assertRaisesRegex(ValueError, "cluster"):
            audit.verify_vex_absence(self.jar, bom, vex)
        self.write_jar([("lib-2.jar", payload)])
        bom["components"][0]["purl"] = purl.replace("11.0.29", "11.0.27")
        with self.assertRaisesRegex(ValueError, "component"):
            audit.verify_vex_absence(self.jar, bom, vex)


if __name__ == "__main__":
    unittest.main()
