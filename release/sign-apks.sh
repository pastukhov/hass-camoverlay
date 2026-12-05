#!/usr/bin/env bash
set -euo pipefail

if (( $# != 4 )); then
  echo "Usage: $0 <CI artifact directory> <release tag> <reviewed commit SHA> <new output directory>" >&2
  exit 2
fi
artifact=$(cd -- "$1" && pwd)
release_dir=$(cd -- "$(dirname -- "$0")" && pwd)
version=$("$release_dir/version.sh" "$2")
read -r version_name version_code <<<"$version"
revision=$3
output=$(realpath -m -- "$4")
sdk_dir=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}
build_tools=${CAMOVERLAY_BUILD_TOOLS:-"$sdk_dir/build-tools/34.0.0"}

: "${CAMOVERLAY_KEYSTORE:?Set CAMOVERLAY_KEYSTORE to the local TV signing keystore path}"
: "${CAMOVERLAY_KS_PASS:?Set CAMOVERLAY_KS_PASS to the local TV signing password}"
: "${CAMOVERLAY_REMOTE_KEYSTORE:?Set CAMOVERLAY_REMOTE_KEYSTORE to the local phone signing keystore path}"
: "${CAMOVERLAY_REMOTE_KS_PASS:?Set CAMOVERLAY_REMOTE_KS_PASS to the local phone signing password}"
export CAMOVERLAY_KS_PASS CAMOVERLAY_REMOTE_KS_PASS

if [[ ! $revision =~ ^[0-9a-f]{40}$ || $(cat "$artifact/revision.txt") != "$revision" ]]; then
  echo 'The artifact revision does not match the reviewed commit.' >&2
  exit 1
fi

tmp=$(mktemp -d)
trap 'rm -r -- "$tmp"' EXIT
cd "$artifact"
# Verify only the two expected inputs. An artifact manifest cannot reference other paths.
expected=$(sha256sum CamOverlay-TV-unsigned.apk CamOverlay-Remote-unsigned.apk)
if [[ $(sort SHA256SUMS) != "$(sort <<<"$expected")" ]]; then
  echo 'The unsigned APKs do not match the build checksum manifest.' >&2
  exit 1
fi

sign() {
  local name=$1 package=$2 keystore=$3 alias=$4 password_env=$5 key_password_env=$6 cert=$7
  local actual meta
  local input="$artifact/CamOverlay-$name-unsigned.apk" out="$tmp/CamOverlay-$name.apk"
  local opts=(--ks "$keystore" --ks-key-alias "$alias" --ks-pass "env:$password_env")
  if "$build_tools/apksigner" verify "$input" >/dev/null 2>&1; then
    echo "Expected an unsigned input for $name." >&2
    exit 1
  fi
  if [[ -n ${!key_password_env:-} ]]; then
    export "$key_password_env"
    opts+=(--key-pass "env:$key_password_env")
  fi
  "$build_tools/apksigner" sign "${opts[@]}" --out "$out" "$input"
  actual=$("$build_tools/apksigner" verify --print-certs "$out" |
    awk '/certificate SHA-256 digest:/ {print $NF}')
  meta=$("$build_tools/aapt" dump badging "$out")
  if [[ $actual != "$cert" ||
        $meta != "package: name='$package' versionCode='$version_code' versionName='$version_name' "* ]]; then
    echo "Unexpected package, release version, or signing certificate for $name." >&2
    exit 1
  fi
  "$build_tools/zipalign" -c 4 "$out"
}

sign TV com.local.camoverlay.intercom "$CAMOVERLAY_KEYSTORE" \
  "${CAMOVERLAY_KEY_ALIAS:-camoverlay-intercom}" CAMOVERLAY_KS_PASS CAMOVERLAY_KEY_PASS \
  cfb537ac90c8449a209320f95f30cc68033df08e1ede14569ab0109e0ba13f0c
sign Remote com.local.camoverlay.remote "$CAMOVERLAY_REMOTE_KEYSTORE" \
  "${CAMOVERLAY_REMOTE_KEY_ALIAS:-camoverlay-remote}" CAMOVERLAY_REMOTE_KS_PASS CAMOVERLAY_REMOTE_KEY_PASS \
  4a0fdccfc561a2b28f34c56fe0a29f38a0ab8b8c5e4d0ff7e77008d837ce60f9

cd "$tmp"
printf '%s\n' "$revision" > revision.txt
sha256sum CamOverlay-TV.apk CamOverlay-Remote.apk > SHA256SUMS
mkdir -- "$output"
cp -- CamOverlay-TV.apk CamOverlay-Remote.apk SHA256SUMS revision.txt "$output/"
