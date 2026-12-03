#!/usr/bin/env bash
set -euo pipefail
project_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$project_root"
mvn -q install -DskipTests
mvn -q -pl euphorya-cli dependency:build-classpath -Dmdep.outputFile=target/classpath.txt
classpath="euphorya-cli/target/classes:$(cat euphorya-cli/target/classpath.txt)"
java -cp "$classpath" io.euphorya.cli.Main "$@"
