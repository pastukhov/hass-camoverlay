#!/usr/bin/env bash
set -euo pipefail

tag=${1:-}
if (( $# != 1 )) || [[ ! $tag =~ ^v(0|[1-9][0-9]{0,3})\.(0|[1-9][0-9]{0,2})\.(0|[1-9][0-9]{0,2})$ ]]; then
  echo 'Expected a stable tag vMAJOR.MINOR.PATCH with MINOR and PATCH at most 999.' >&2
  exit 2
fi

code=$((BASH_REMATCH[1] * 1000000 + BASH_REMATCH[2] * 1000 + BASH_REMATCH[3]))
if (( code <= 1003000 || code > 2100000000 )); then
  echo 'Release tag must be newer than v1.3.0 and yield a versionCode at most 2100000000.' >&2
  exit 2
fi

printf '%s %s\n' "${tag#v}" "$code"
