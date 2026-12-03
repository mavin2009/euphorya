#!/usr/bin/env bash
set -euo pipefail
project_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
codemap_root="${CODEMAP_ROOT:-$HOME/codemap}"
codemap_python="${CODEMAP_PYTHON:-$codemap_root/.venv311/bin/python}"
if [[ ! -x "$codemap_python" ]]; then
  echo 'Set CODEMAP_PYTHON to the interpreter containing CodeMap dependencies.' >&2
  exit 1
fi
PYTHONPATH="$codemap_root/src${PYTHONPATH:+:$PYTHONPATH}" "$codemap_python" -m codemap.main index "$project_root" "$@"
