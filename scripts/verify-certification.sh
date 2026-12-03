#!/usr/bin/env bash
set -euo pipefail
project_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$project_root"
python3 scripts/test_certification_report.py
python3 scripts/test_architecture.py
python3 scripts/certification_report.py inputs
python3 scripts/check_architecture.py
source_fingerprint="$(python3 scripts/certification_report.py fingerprint)"
mvn -B clean verify
python3 scripts/certification_report.py report --source-hash "$source_fingerprint"
