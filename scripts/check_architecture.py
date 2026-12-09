#!/usr/bin/env python3
"""Small, reproducible module/import boundary check; complements CodeMap's graph review."""
from pathlib import Path
import re
import hashlib
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
LAYERS = {
    "model": [], "algebra": ["model"], "storage-api": ["model"],
    "storage-mvstore": ["storage-api"], "storage-rocksdb": ["storage-api"], "source-api": ["algebra"],
    "text-lucene": ["source-api"], "connectors": ["source-api"], "connectors-parquet": ["source-api"], "rdf-memory": ["source-api"], "planner": ["source-api"],
    "runtime": ["planner"], "sparql": ["algebra", "rdf-io"], "cypher": ["algebra"],
    "engine": ["runtime", "sparql", "cypher"],
    "graph-memory": ["source-api"], "federation": ["source-api"],
    "rdf-io": ["model"], "rdf-store": ["rdf-memory", "storage-api"],
    "server": ["engine", "rdf-io"], "cluster": ["server", "rdf-store", "storage-mvstore"],
    "cli": ["text-lucene", "rdf-store", "server", "engine", "storage-mvstore", "connectors", "rdf-memory", "graph-memory", "federation"],
    "conformance": [],
    "integration-tests": ["text-lucene", "engine", "connectors", "federation", "graph-memory", "rdf-memory"],
}
PACKAGES = {
    "io.euphorya.text.lucene": "text-lucene",
    "io.euphorya.rdf.io": "rdf-io", "io.euphorya.rdf.store": "rdf-store",
    "io.euphorya.connectors.parquet": "connectors-parquet",
    "io.euphorya.rdf.memory": "rdf-memory",
    "io.euphorya.graph.memory": "graph-memory", "io.euphorya.federation": "federation",
    "io.euphorya.storage.rocksdb": "storage-rocksdb", "io.euphorya.storage.mvstore": "storage-mvstore", "io.euphorya.storage": "storage-api",
    "io.euphorya.source": "source-api",
    **{"io.euphorya." + x: x for x in ["model", "algebra", "connectors", "planner", "runtime", "sparql", "cypher", "engine", "server", "cli", "cluster"]},
}
TEST_DEPS = {"rdf-store": {"storage-mvstore"},"server": {"rdf-memory"},"engine": {"rdf-memory", "graph-memory"}, "integration-tests": {"storage-mvstore", "storage-rocksdb", "connectors-parquet"}, "conformance": {"engine", "rdf-memory", "graph-memory"}}
EXTERNAL = {"text-lucene": {"org.apache.lucene:lucene-core"},"rdf-io": {"org.eclipse.rdf4j:rdf4j-rio-" + name for name in ("ntriples", "nquads", "turtle", "trig", "rdfxml")},"connectors-parquet": {"org.apache.parquet:parquet-hadoop", "org.apache.hadoop:hadoop-common", "org.apache.hadoop:hadoop-mapreduce-client-core"},"storage-rocksdb": {"org.rocksdb:rocksdbjni"},"connectors": {"org.apache.commons:commons-csv"},"storage-mvstore": {"com.h2database:h2-mvstore"}, "sparql": {"org.eclipse.rdf4j:rdf4j-queryparser-sparql"}, "cypher": {"org.antlr:antlr4-runtime"}}
EXTERNAL["cluster"] = {"org.apache.ratis:" + name for name in ("ratis-server", "ratis-client", "ratis-grpc", "ratis-metrics-default")} | {"org.slf4j:slf4j-simple"}
NS = {"m": "http://maven.apache.org/POM/4.0.0"}


def closure(module):
    result = {module}
    for dependency in LAYERS[module]:
        result |= closure(dependency)
    return result


errors = []
# Synthetic workload code and data must never enter production artifacts.
for module in LAYERS:
    main = ROOT / ("euphorya-" + module) / "src/main"
    for pattern in ("**/*.csv", "**/*.parquet"):
        for fixture in main.glob(pattern):
            errors.append(f"{module}: dataset fixture in production sources: {fixture.relative_to(ROOT)}")
for package in ("demo", "benchmark"):
    path = ROOT / "euphorya-cli/src/main/java/io/euphorya/cli" / package
    if path.exists():
        errors.append(f"cli: synthetic {package} workloads belong in src/test")

grammar = ROOT / "euphorya-cypher/src/main/antlr4/io/euphorya/cypher/parser/Cypher.g4"
if hashlib.sha256(grammar.read_bytes()).hexdigest() != "044d58feaccb263f2ec75f181f0f3153e8715b5013fc691d21da22592a58d62a":
    errors.append("Vendored openCypher grammar changed: review profile, provenance and conformance before updating pin")
modules = {p.parent.name.removeprefix("euphorya-") for p in ROOT.glob("euphorya-*/pom.xml")}
if modules != set(LAYERS):
    errors.append(f"Module inventory changed: {modules ^ set(LAYERS)}")
for module, allowed in LAYERS.items():
    base = ROOT / ("euphorya-" + module)
    pom = ET.parse(base / "pom.xml")
    actual = set()
    test_actual = set()
    for dep in pom.findall("m:dependencies/m:dependency", NS):
        group = dep.findtext("m:groupId", namespaces=NS)
        artifact = dep.findtext("m:artifactId", namespaces=NS)
        scope = dep.findtext("m:scope", namespaces=NS)
        if group == "io.euphorya":
            (test_actual if scope == "test" else actual).add(artifact.removeprefix("euphorya-"))
        elif scope != "test" and f"{group}:{artifact}" not in EXTERNAL.get(module, set()):
            errors.append(f"{module}: unreviewed runtime dependency {group}:{artifact}")
    if test_actual != TEST_DEPS.get(module, set()):
        errors.append(f"{module}: unexpected internal test dependencies {test_actual}")
    if actual != set(allowed):
        errors.append(f"{module}: expected dependencies {allowed}, found {sorted(actual)}")
    for java in (base / "src/main/java").rglob("*.java"):
        for imported in re.findall(r"^import\s+(?:static\s+)?([\w.*]+);", java.read_text(), re.M):
            owner = next((owner for prefix, owner in PACKAGES.items() if imported.startswith(prefix + ".")), None)
            if owner and owner not in closure(module):
                errors.append(f"{java.relative_to(ROOT)}: forbidden import {imported}")
            if imported.startswith("org.apache.commons.csv.") and module != "connectors":
                errors.append(f"{java}: CSV library leaked out of its adapter")
            if imported.startswith(("org.apache.parquet.","org.apache.hadoop.")) and module != "connectors-parquet":
                errors.append(f"{java}: Parquet library leaked out of its optional adapter")
            if imported.startswith("org.apache.lucene.") and module != "text-lucene":
                errors.append(f"{java}: Lucene leaked out of its adapter")
            if imported.startswith("org.apache.jena."):
                errors.append(f"{java}: reference engine must remain test-only")
            if imported.startswith("org.rocksdb.") and module != "storage-rocksdb":
                errors.append(f"{java}: RocksDB JNI leaked out of its adapter")
            if imported.startswith("org.apache.ratis.") and module != "cluster":
                errors.append(f"{java}: Consensus library leaked out of its cluster adapter")
            if imported.startswith("org.h2.") and module != "storage-mvstore":
                errors.append(f"{java}: H2 leaked out of its adapter")
            if imported.startswith("org.eclipse.rdf4j.") and module not in ("sparql", "rdf-io"):
                errors.append(f"{java}: RDF4J leaked out of its frontend")
            if imported.startswith("org.antlr.") and module != "cypher":
                errors.append(f"{java}: ANTLR leaked out of its frontend")
            if imported.startswith("io.euphorya.cypher.parser.") and module != "cypher":
                errors.append(f"{java}: generated Cypher parser leaked out of its adapter")
# Package layout and implementation ownership apply to both production and test code.
# This is a source-level guard, not a Java module-system access restriction.
classes = set()
for module in LAYERS:
    base = ROOT / ("euphorya-" + module)
    for kind in ("main", "test"):
        source_root = base / "src" / kind / "java"
        for java in source_root.rglob("*.java"):
            source = java.read_text()
            declaration = re.search(r"^package\s+([\w.]+);", source, re.M)
            expected = ".".join(java.relative_to(source_root).parent.parts)
            if not declaration or declaration.group(1) != expected:
                errors.append(f"{java.relative_to(ROOT)}: package must match source directory {expected}")
            identity = (kind, expected, java.stem)
            if identity in classes and java.stem != "package-info":
                errors.append(f"{java.relative_to(ROOT)}: duplicate class/package ownership")
            classes.add(identity)
            for imported in re.findall(r"^import\s+(?:static\s+)?([\w.*]+);", source, re.M):
                owner = next((owner for prefix, owner in PACKAGES.items() if imported.startswith(prefix + ".")), None)
                if owner and owner != module and ".internal." in imported:
                    errors.append(f"{java.relative_to(ROOT)}: internal implementation import crosses module boundary: {imported}")

# Verify every implementation belongs to exactly one declared Maven layer aggregator.
registered = []
for group in ET.parse(ROOT / "pom.xml").findall("m:modules/m:module", NS):
    group_dir = ROOT / group.text
    for entry in ET.parse(group_dir / "pom.xml").findall("m:modules/m:module", NS):
        registered.append((group_dir / entry.text).resolve().name.removeprefix("euphorya-"))
if set(registered) != modules or len(registered) != len(set(registered)):
    errors.append("Hierarchical reactor must register each implementation exactly once")
if errors:
    raise SystemExit("\n".join(errors))
print(f"Architecture boundaries passed for {len(LAYERS)} modules")
