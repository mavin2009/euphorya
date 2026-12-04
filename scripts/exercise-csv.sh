#!/usr/bin/env bash
set -euo pipefail
project_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# Resolve relative user paths before entering the project directory.
if [[ $# -lt 1 ]]; then
  echo 'Usage: exercise-csv.sh <csv-file> --key-column <column> --group-column <column> --value-column <column> --filter-column <column>' >&2
  exit 1
fi
exercise_file="$(realpath -- "$1")"
shift
cd "$project_root"
mvn -B -pl euphorya-cli -am install -DskipTests
mvn -B -pl euphorya-cli dependency:build-classpath -Dmdep.outputFile=target/classpath.txt
python3 scripts/exercise_csv.py "$exercise_file" "$@"
