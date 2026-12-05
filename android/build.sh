#!/usr/bin/env bash
set -euo pipefail

app_dir=$(cd -- "$(dirname -- "$0")" && pwd)
unsigned=false
if [[ ${1:-} == --unsigned ]]; then
  unsigned=true
  shift
fi
if (( $# > 1 )); then
  echo "Usage: $0 [--unsigned] [output.apk]" >&2
  exit 2
fi
output=${1:-"$app_dir/build/camoverlay-intercom.apk"}
version_args=()
if [[ -n ${CAMOVERLAY_RELEASE_TAG:-} ]]; then
  version=$("$app_dir/../release/version.sh" "$CAMOVERLAY_RELEASE_TAG")
  read -r version_name version_code <<<"$version"
  version_args=(--replace-version --version-name "$version_name" --version-code "$version_code")
fi
if ! "$unsigned"; then
  : "${CAMOVERLAY_KEYSTORE:?Set CAMOVERLAY_KEYSTORE to the private signing keystore path}"
  : "${CAMOVERLAY_KS_PASS:?Export CAMOVERLAY_KS_PASS for the signing keystore}"
  export CAMOVERLAY_KS_PASS
fi
key_alias=${CAMOVERLAY_KEY_ALIAS:-camoverlay-intercom}

sdk_dir=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}
android_jar=${CAMOVERLAY_ANDROID_JAR:-"$sdk_dir/platforms/android-34/android.jar"}
build_tools=${CAMOVERLAY_BUILD_TOOLS:-"$sdk_dir/build-tools/34.0.0"}
javac=${JAVA_HOME:+"$JAVA_HOME/bin/"}javac
if [[ $("$javac" -version 2>&1) != 'javac 17.'* ]]; then
  echo 'JDK 17 is required. Set JAVA_HOME or put its javac on PATH.' >&2
  exit 1
fi
if [[ ! -f $android_jar ]]; then
  echo 'Install Android SDK platform 34 or set CAMOVERLAY_ANDROID_JAR.' >&2
  exit 1
fi
for tool in d8 aapt aapt2 zipalign apksigner; do
  if [[ ! -x $build_tools/$tool ]]; then
    echo 'Install Android build-tools 34.0.0 or set CAMOVERLAY_BUILD_TOOLS.' >&2
    exit 1
  fi
done

tmp=$(mktemp -d)
trap 'rm -r -- "$tmp"' EXIT
mkdir -p "$tmp/classes" "$(dirname -- "$output")"
zxing_jar=${CAMOVERLAY_TV_ZXING_JAR:-"$tmp/zxing-core-3.3.0.jar"}
if [[ -z ${CAMOVERLAY_TV_ZXING_JAR:-} ]]; then
  curl --fail --silent --show-error --location \
    https://repo.maven.apache.org/maven2/com/google/zxing/core/3.3.0/core-3.3.0.jar \
    --output "$zxing_jar"
fi
zxing_hash=$(sha256sum -- "$zxing_jar")
if [[ ${zxing_hash%% *} != bba7724e02a997cec38213af77133ee8e24b0d5cf5fa7ecbc16a4fa93f11ee0d ]]; then
  echo 'Unexpected ZXing Core 3.3.0 SHA-256.' >&2
  exit 1
fi
mapfile -d '' -t sources < <(find "$app_dir/src" -name '*.java' -print0 | LC_ALL=C sort -z)
"$javac" --release 8 -encoding UTF-8 -classpath "$android_jar:$zxing_jar" -d "$tmp/classes" "${sources[@]}"
mapfile -d '' -t classes < <(find "$tmp/classes" -name '*.class' -print0 | LC_ALL=C sort -z)
"$build_tools/d8" --release --min-api 17 --lib "$android_jar" --output "$tmp" "${classes[@]}" "$zxing_jar"
"$build_tools/aapt2" compile --dir "$app_dir/res" -o "$tmp/resources.zip"
"$build_tools/aapt2" link -I "$android_jar" --manifest "$app_dir/AndroidManifest.xml" -A "$app_dir/assets" \
  "${version_args[@]}" --min-sdk-version 17 --target-sdk-version 30 -o "$tmp/base.apk" "$tmp/resources.zip"
(cd "$tmp" && "$build_tools/aapt" add base.apk classes.dex >/dev/null)
"$build_tools/zipalign" -f 4 "$tmp/base.apk" "$tmp/aligned.apk"
result="$tmp/aligned.apk"
if ! "$unsigned"; then
  signing=(--ks "$CAMOVERLAY_KEYSTORE" --ks-key-alias "$key_alias" --ks-pass env:CAMOVERLAY_KS_PASS)
  if [[ -n ${CAMOVERLAY_KEY_PASS:-} ]]; then
    export CAMOVERLAY_KEY_PASS
    signing+=(--key-pass env:CAMOVERLAY_KEY_PASS)
  fi
  "$build_tools/apksigner" sign "${signing[@]}" --out "$tmp/signed.apk" "$tmp/aligned.apk"
  "$build_tools/apksigner" verify --print-certs "$tmp/signed.apk"
  result="$tmp/signed.apk"
fi
"$build_tools/zipalign" -c 4 "$result"
badging=$("$build_tools/aapt" dump badging "$result")
for expected in "package: name='com.local.camoverlay.intercom' " "sdkVersion:'17'" "targetSdkVersion:'30'"; do
  if ! grep -Fq "$expected" <<<"$badging"; then
    printf 'Unexpected APK metadata. Expected %s\n' "$expected" >&2
    exit 1
  fi
done
printf '%s\n' "$badging" | grep -E '^(package:|sdkVersion:|targetSdkVersion:)'
cp -- "$result" "$output"
printf 'APK %s\n' "$output"
