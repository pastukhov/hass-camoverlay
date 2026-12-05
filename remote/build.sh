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
output=${1:-"$app_dir/build/camoverlay-remote.apk"}
version_args=()
if [[ -n ${CAMOVERLAY_RELEASE_TAG:-} ]]; then
  version=$("$app_dir/../release/version.sh" "$CAMOVERLAY_RELEASE_TAG")
  read -r version_name version_code <<<"$version"
  version_args=(--replace-version --version-name "$version_name" --version-code "$version_code")
fi
if ! "$unsigned"; then
  : "${CAMOVERLAY_REMOTE_KEYSTORE:?Provide a private CamOverlay Remote signing keystore}"
  : "${CAMOVERLAY_REMOTE_KS_PASS:?Export its password for apksigner}"
fi
key_alias=${CAMOVERLAY_REMOTE_KEY_ALIAS:-camoverlay-remote}

sdk=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}
android_jar=${CAMOVERLAY_ANDROID_JAR:-"$sdk/platforms/android-34/android.jar"}
build_tools=${CAMOVERLAY_BUILD_TOOLS:-"$sdk/build-tools/34.0.0"}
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

source "$app_dir/dependencies.sh"
load_remote_dependencies
tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT
mkdir -p "$tmp/classes" "$(dirname -- "$output")"
mapfile -d '' -t sources < <(find "$app_dir/src" -name '*.java' -print0 | LC_ALL=C sort -z)
"$javac" --release 8 -encoding UTF-8 -classpath "$android_jar:$remote_paho:$remote_zxing" -d "$tmp/classes" "${sources[@]}"
(cd "$tmp/classes" && "${JAVA_HOME:+"$JAVA_HOME/bin/"}jar" cf "$tmp/remote.jar" .)
"$build_tools/d8" --min-api 26 --lib "$android_jar" --output "$tmp" "$tmp/remote.jar" "$remote_paho" "$remote_zxing"
"$build_tools/aapt2" compile --dir "$app_dir/res" -o "$tmp/resources.zip"
"$build_tools/aapt2" link -I "$android_jar" --manifest "$app_dir/AndroidManifest.xml" \
  "${version_args[@]}" -A "$app_dir/assets" -o "$tmp/base.apk" "$tmp/resources.zip"
paho_network_provider=META-INF/services/org.eclipse.paho.client.mqttv3.spi.NetworkModuleFactory
(
  cd "$tmp"
  # D8 keeps the classes; Android ServiceLoader reads the provider list from the APK.
  unzip -qq "$remote_paho" "$paho_network_provider" 'org/eclipse/paho/client/mqttv3/internal/nls/*.properties' \
    'org/eclipse/paho/client/mqttv3/logging/*.properties'
  "$build_tools/aapt" add base.apk classes*.dex "$paho_network_provider" \
    org/eclipse/paho/client/mqttv3/{internal/nls,logging}/*.properties >/dev/null
)
"$build_tools/zipalign" -f 4 "$tmp/base.apk" "$tmp/aligned.apk"
result="$tmp/aligned.apk"
if ! "$unsigned"; then
  signing=(--ks "$CAMOVERLAY_REMOTE_KEYSTORE" --ks-key-alias "$key_alias" --ks-pass env:CAMOVERLAY_REMOTE_KS_PASS)
  if [[ -n ${CAMOVERLAY_REMOTE_KEY_PASS:-} ]]; then
    export CAMOVERLAY_REMOTE_KEY_PASS
    signing+=(--key-pass env:CAMOVERLAY_REMOTE_KEY_PASS)
  fi
  export CAMOVERLAY_REMOTE_KS_PASS
  "$build_tools/apksigner" sign "${signing[@]}" --out "$tmp/signed.apk" "$tmp/aligned.apk"
  "$build_tools/apksigner" verify --print-certs "$tmp/signed.apk"
  result="$tmp/signed.apk"
fi
"$build_tools/zipalign" -c 4 "$result"
if ! unzip -p "$result" "$paho_network_provider" | cmp -s - "$tmp/$paho_network_provider"; then
  echo 'The APK is missing the complete Paho network provider list.' >&2
  exit 1
fi
badging=$("$build_tools/aapt" dump badging "$result")
for expected in "package: name='com.local.camoverlay.remote' " "sdkVersion:'26'" "targetSdkVersion:'34'"; do
  if ! grep -Fq "$expected" <<<"$badging"; then
    printf 'Unexpected APK metadata. Expected %s\n' "$expected" >&2
    exit 1
  fi
done
printf '%s\n' "$badging" | grep -E '^(package:|sdkVersion:|targetSdkVersion:)'
cp -- "$result" "$output"
printf 'APK %s\n' "$output"
