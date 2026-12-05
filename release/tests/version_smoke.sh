#!/usr/bin/env bash
set -euo pipefail

version="$(dirname -- "$0")/../version.sh"
test "$("$version" v1.3.1)" = '1.3.1 1003001'
test "$("$version" v1.4.0)" = '1.4.0 1004000'
test "$("$version" v2.0.0)" = '2.0.0 2000000'
test "$("$version" v2100.0.0)" = '2100.0.0 2100000000'

for invalid in '' 1.3.1 v1.3.0 v0.999.999 v1.03.1 v1.3.1000 v1.1000.0 v1.3.1-rc.1 v2100.0.1 v99999999999.0.0; do
  if "$version" "$invalid" >/dev/null 2>&1; then
    printf 'Accepted invalid release tag %q\n' "$invalid" >&2
    exit 1
  fi
done
