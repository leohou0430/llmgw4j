#!/usr/bin/env python3
"""Reconcile a runnable JAR with Maven's SBOM before querying public advisories."""

import copy
import argparse
from collections import Counter
import hashlib
import io
import json
from pathlib import Path
import re
import shutil
import subprocess
from urllib.parse import parse_qs
import uuid
import zipfile


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def properties(data, separator="="):
    values = {}
    for line in data.decode("utf-8").splitlines():
        if separator in line and not line.startswith(("#", "!")):
            key, value = line.split(separator, 1)
            values[key.strip()] = value.strip()
    return values


def licensed(component):
    return any(item.get("expression") or item.get("license", {}).get("id")
               or item.get("license", {}).get("name") for item in component.get("licenses", []))


def filename(component):
    classifier = parse_qs(component["purl"].partition("?")[2]).get("classifier", [""])[0]
    return component["name"] + "-" + component["version"] + ("-" + classifier if classifier else "") + ".jar"


def runtime_bom(jar_path, bom, extras=()):
    if bom.get("bomFormat") != "CycloneDX" or not isinstance(bom.get("components"), list):
        raise ValueError("expected a Maven CycloneDX BOM")
    result = copy.deepcopy(bom)
    root = result.get("metadata", {}).get("component", {})
    if not root.get("group") or not root.get("name") or not root.get("version"):
        raise ValueError("missing root component identity")
    if not licensed(root):
        raise ValueError("missing root license declaration")
    components = list(bom["components"]) + list(extras)
    by_hash = {}
    for component in components:
        for digest in component.get("hashes", []):
            if digest["alg"] == "SHA-256":
                by_hash.setdefault(digest["content"].lower(), []).append(component)
    selected = []
    seen = set()
    with zipfile.ZipFile(jar_path) as archive:
        manifest = properties(archive.read("META-INF/MANIFEST.MF"), ":")
        if (manifest.get("Implementation-Title"), manifest.get("Implementation-Version")) != (root["name"], root["version"]):
            raise ValueError("JAR manifest does not match root BOM identity")
        paths = [name for name in archive.namelist() if name.startswith("BOOT-INF/lib/") and name.endswith(".jar")]
        if not paths:
            raise ValueError("empty runtime archive inventory")
        if len(paths) != len(set(paths)):
            raise ValueError("duplicate archive paths")
        for path in paths:
            data = archive.read(path)
            digest = sha256(data)
            matches = by_hash.get(digest, [])
            source = "sha256"
            if len(matches) > 1:
                matches = [c for c in matches if filename(c) == Path(path).name]
            if not matches:
                # Reactor rebuilds change first-party JAR timestamps; never relax external hashes.
                with zipfile.ZipFile(io.BytesIO(data)) as nested:
                    coordinates = [properties(nested.read(name)) for name in nested.namelist()
                                   if name.startswith("META-INF/maven/") and name.endswith("/pom.properties")]
                identities = {(c.get("groupId"), c.get("artifactId"), c.get("version")) for c in coordinates
                              if c.get("groupId") == root["group"]}
                matches = [c for c in bom["components"] if (c.get("group"), c.get("name"), c.get("version")) in identities]
                source = "first-party embedded pom.properties"
            if len(matches) != 1:
                raise ValueError("unmapped or ambiguous runtime archive: " + path)
            component = copy.deepcopy(matches[0])
            if not component.get("purl") or not component.get("bom-ref"):
                raise ValueError("missing Maven identity for " + path)
            if not licensed(component):
                raise ValueError("missing license declaration for " + path)
            if component["bom-ref"] in seen:
                raise ValueError("duplicate runtime component identity: " + component["bom-ref"])
            seen.add(component["bom-ref"])
            component["hashes"] = [{"alg": "SHA-256", "content": digest}]
            component.setdefault("properties", []).extend([
                {"name": "llmgw:archive-path", "value": path},
                {"name": "llmgw:coordinate-source", "value": source}])
            selected.append(component)
    root["hashes"] = [{"alg": "SHA-256", "content": sha256(Path(jar_path).read_bytes())}]
    result["components"] = selected
    result.pop("dependencies", None)  # This document describes shipped archives, not a rewritten dependency graph.
    result["serialNumber"] = "urn:uuid:" + str(uuid.uuid4())
    result["metadata"].setdefault("properties", []).append({"name": "llmgw:sbom-scope", "value": "packaged runtime archives"})
    return result


def check_vulnerability_report(report):
    database = report.get("descriptor", {}).get("db", {})
    if database.get("status", {}).get("valid") is not True:
        raise ValueError("vulnerability database is not valid")
    if not {"github", "nvd"}.issubset(database.get("providers", {})):
        raise ValueError("required GitHub/NVD vulnerability provider is missing")
    if not isinstance(report.get("matches"), list):
        raise ValueError("invalid vulnerability match report")
    return 2 if any(m.get("vulnerability", {}).get("severity", "Unknown").lower()
                   not in {"negligible", "low", "medium", "none"} for m in report["matches"]) else 0


def verify_vex_absence(jar_path, bom, vex):
    target = "pkg:maven/org.apache.tomcat.embed/tomcat-embed-core@11.0.29?type=jar"
    statements = vex.get("statements", [])
    if len(statements) != 1 or statements[0].get("vulnerability", {}).get("name") != "CVE-2026-133325":
        raise ValueError("VEX does not match the reviewed vulnerability")
    statement = statements[0]
    if (statement.get("status") != "not_affected" or statement.get("justification") != "vulnerable_code_not_present"
            or statement.get("products") != [{"@id": target}]):
        raise ValueError("VEX does not match the reviewed component/status")
    if target not in {component.get("purl") for component in bom["components"]}:
        raise ValueError("reviewed VEX component is absent or has a different version")
    prefixes = ("org/apache/catalina/tribes/", "org/apache/catalina/ha/")
    def cluster_class(name):
        # Also inspect multi-release locations such as META-INF/versions/17/.
        return name.endswith(".class") and any("/" + prefix in "/" + name for prefix in prefixes)
    with zipfile.ZipFile(jar_path) as archive:
        if any(cluster_class(name) for name in archive.namelist()):
            raise ValueError("cluster code is present; VEX is not applicable")
        for name in archive.namelist():
            if name.startswith("BOOT-INF/lib/") and name.endswith(".jar"):
                with zipfile.ZipFile(io.BytesIO(archive.read(name))) as nested:
                    if any(cluster_class(path) for path in nested.namelist()):
                        raise ValueError("cluster code is present in " + name + "; VEX is not applicable")
    return {"vulnerability": "CVE-2026-133325", "component": target, "absent_class_prefixes": list(prefixes),
            "artifact_sha256": sha256(Path(jar_path).read_bytes())}


def write_notices(jar_path, bom, output):
    records = []
    def keep(data, component, source):
        name = sha256(data) + ".txt"
        (output / name).write_bytes(data)
        records.append({"component": component, "source": source, "file": name, "sha256": sha256(data)})
    output.mkdir()
    with zipfile.ZipFile(jar_path) as archive:
        for component in bom["components"]:
            path = next(p["value"] for p in component["properties"] if p["name"] == "llmgw:archive-path")
            with zipfile.ZipFile(io.BytesIO(archive.read(path))) as nested:
                for info in nested.infolist():
                    parts = Path(info.filename).parts
                    if not info.is_dir() and not info.filename.lower().endswith(".class") and (re.match(r"(?i)^(license|notice|copying)([._-].*)?$", parts[-1])
                                              or any(p.lower() in {"license", "licenses"} for p in parts[:-1])):
                        keep(nested.read(info), component["purl"], path + ":" + info.filename)
    root = Path(__file__).resolve().parents[1]
    for name in ("LICENSE", "NOTICE"):
        keep((root / name).read_bytes(), bom["metadata"]["component"].get("purl", "project"), name)
    (output / "index.json").write_text(json.dumps(records, indent=2) + "\n")
    return len(records)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", required=True, type=Path)
    parser.add_argument("--bom", required=True, type=Path, help="CycloneDX makeBom output for the same build/profile")
    parser.add_argument("--out", required=True, type=Path, help="new or empty output directory")
    parser.add_argument("--grype", default=shutil.which("grype"))
    parser.add_argument("--vex", type=Path)
    parser.add_argument("--inventory-only", action="store_true", help="generate inventory without claiming vulnerability clearance")
    args = parser.parse_args()
    root = Path(__file__).resolve().parents[1]
    if args.out.exists() and any(args.out.iterdir()):
        parser.error("output directory must be empty; keep previous evidence intact")
    if not args.inventory_only and not args.grype:
        parser.error("Grype is required for vulnerability checking; use --inventory-only only for inventory generation")
    args.out.mkdir(parents=True, exist_ok=True)
    extras = json.loads((root / "config/supply-chain/packaging-components.json").read_text())["components"]
    bom = runtime_bom(args.jar, json.loads(args.bom.read_text()), extras)
    bom_path = args.out / "runtime.cdx.json"
    bom_path.write_text(json.dumps(bom, indent=2) + "\n")
    shutil.copyfile(args.bom, args.out / "resolved.cdx.json")
    summary = {"artifact": args.jar.name, "sha256": sha256(args.jar.read_bytes()),
               "runtime_archives": len(bom["components"]),
               "notice_entries": write_notices(args.jar, bom, args.out / "notices"),
               "license_scope": "declared licenses and original bundled notices; compatibility is not certified",
               "vulnerability_status": "not_performed"}
    result = 0
    if not args.inventory_only:
        scan_path = args.out / "grype.json"
        tool = Path(shutil.which(args.grype) or args.grype)
        receipt = tool.with_name("grype-install.json")
        if receipt.is_file():
            installation = json.loads(receipt.read_text())
            if sha256(tool.read_bytes()) != installation.get("binary_sha256"):
                raise ValueError("installed scanner binary checksum changed")
            shutil.copyfile(receipt, args.out / "grype-install.json")
        config = args.out / "grype-config.yaml"
        config.write_text("{}\n")
        command = [args.grype, "-c", str(config), "sbom:" + str(bom_path), "--add-cpes-if-none",
                   "--fail-on", "high", "-o", "json", "--file", str(scan_path)]
        if args.vex:
            summary["vex_proof"] = verify_vex_absence(args.jar, bom, json.loads(args.vex.read_text()))
            shutil.copyfile(args.vex, args.out / "vex.json")
            command += ["--vex", str(args.vex)]
        with (args.out / "grype.txt").open("w") as log:
            scan = subprocess.run(command, stdout=log, stderr=subprocess.STDOUT)
        result = scan.returncode
        if result not in (0, 2) or not scan_path.exists():
            summary["vulnerability_status"] = "unverified"
            result = result or 1
        else:
            try:
                report = json.loads(scan_path.read_text())
                result = max(result, check_vulnerability_report(report))
                summary.update({"vulnerability_status": "failed" if result else "passed",
                                "severities": dict(Counter(m["vulnerability"]["severity"] for m in report["matches"])),
                                "scanner_version": report["descriptor"].get("version"),
                                "database": {key: value for key, value in report["descriptor"]["db"]["status"].items() if key != "path"},
                                "ignored_findings": len(report.get("ignoredMatches", []))})
            except (ValueError, KeyError, TypeError) as error:
                summary.update({"vulnerability_status": "unverified", "error": str(error)})
                result = 1
    (args.out / "summary.json").write_text(json.dumps(summary, indent=2) + "\n")
    print(json.dumps(summary))
    return result


if __name__ == "__main__":
    raise SystemExit(main())
