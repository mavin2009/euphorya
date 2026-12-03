#!/usr/bin/env bash
set -euo pipefail
project_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$project_root"
# Compile/install the current sources so the forked JVM cannot use stale snapshot dependencies.
mvn -B -pl euphorya-cli -am install -DskipTests
mvn -B -pl euphorya-cli dependency:build-classpath -Dmdep.outputFile=target/classpath.txt
python3 scripts/verify_real_data.py
