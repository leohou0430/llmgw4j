#!/usr/bin/env python3
"""Prove the inherited Java style gate fails closed, using an isolated source tree."""

from pathlib import Path
import shutil
import subprocess
import tempfile
import xml.etree.ElementTree as ET


ROOT = Path(__file__).resolve().parents[1]


def verify():
    with tempfile.TemporaryDirectory(prefix="llmgw-style-gate-") as folder:
        root = Path(folder)
        for pom in ROOT.glob("**/pom.xml"):
            if "target" in pom.relative_to(ROOT).parts:
                continue
            target = root / pom.relative_to(ROOT)
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(pom, target)
        for directory in (".mvn", "config/checkstyle", "llmgw-core/src"):
            shutil.copytree(ROOT / directory, root / directory)
        core = root / "llmgw-core"

        def run(cwd, should_pass):
            command = ["mvn", "-B", "-o"]
            if cwd == root:
                command += ["-pl", "llmgw-core", "-am"]
            result = subprocess.run(command + ["validate"], cwd=cwd,
                                    stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                    text=True, timeout=180)
            if (result.returncode == 0) != should_pass:
                raise AssertionError(result.stdout)
            return result.stdout

        # Records, sealed types and pattern switches must remain legal under the JDK 25 parser.
        legal = core / "src/main/java/styleprobe/Legal.java"
        legal.parent.mkdir(parents=True, exist_ok=True)
        legal.write_text("""package styleprobe;

sealed interface Legal permits Value {

    static int read(Legal value) {
        return switch (value) {
            case Value(var number) -> number;
        };
    }

}

record Value(int number) implements Legal {

}
""", encoding="utf-8")
        # Apply the project's formatter only inside the temporary tree.
        subprocess.run(["mvn", "-B", "-o", "spring-javaformat:apply"], cwd=core,
                       stdout=subprocess.PIPE, stderr=subprocess.STDOUT, check=True, timeout=180)
        run(root, True)
        run(core, True)
        print("PASS root and child validate use the same rules; Java 25 syntax is accepted", flush=True)

        for source, cwd in (("main", root), ("test", core)):
            bad = core / f"src/{source}/java/styleprobe/Bad.java"
            bad.parent.mkdir(parents=True, exist_ok=True)
            bad.write_text("package styleprobe;\n\nimport java.util.*;\n\nclass Bad {\n\n}\n",
                           encoding="utf-8")
            try:
                run(cwd, False)
                report = ET.parse(core / "target/checkstyle-result.xml").getroot()
                violations = [error for file in report.findall("file")
                              if Path(file.attrib["name"]).resolve() == bad.resolve()
                              for error in file.findall("error")]
                if not any(error.attrib["source"].endswith(".AvoidStarImportCheck")
                           for error in violations):
                    raise AssertionError(f"{source} build did not fail for the expected fixture/rule")
                print(f"PASS {source} source violation blocks validate (AvoidStarImport)", flush=True)
            finally:
                bad.unlink()

        config = root / "config/checkstyle/checkstyle.xml"
        rules = config.read_bytes()
        config.unlink()
        try:
            output = run(root, False)
            if "checkstyle" not in output or "checkstyle.xml" not in output:
                raise AssertionError(output)
            print("PASS missing rule file blocks validate", flush=True)
        finally:
            config.write_bytes(rules)
        run(root, True)
        print("PASS clean source tree passes after all probes are removed", flush=True)


if __name__ == "__main__":
    verify()
