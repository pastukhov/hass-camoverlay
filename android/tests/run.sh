#!/usr/bin/env bash
set -euo pipefail

app_dir=$(cd -- "$(dirname -- "$0")/.." && pwd)
: "${CAMOVERLAY_JSON_JAR:?Set CAMOVERLAY_JSON_JAR to an Android org.json implementation for the JVM}"
sdk_dir=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}
android_jar=${CAMOVERLAY_ANDROID_JAR:-"$sdk_dir/platforms/android-34/android.jar"}
java=${JAVA_HOME:+"$JAVA_HOME/bin/"}java
javac=${JAVA_HOME:+"$JAVA_HOME/bin/"}javac
tmp=$(mktemp -d)
trap 'rm -r -- "$tmp"' EXIT
src=$app_dir/src/com/local/camoverlay
classpath="$CAMOVERLAY_JSON_JAR:$android_jar"
"$javac" --release 8 -encoding UTF-8 -classpath "$classpath" -d "$tmp" \
  "$src/CommandQueue.java" "$src/HlsOrigin.java" "$src/MqttClient.java" "$src/MqttTls.java" "$src/NoticeCommand.java" \
  "$src/OverlayStyle.java" "$src/HaDiscovery.java" "$src/SuiteProtocol.java" "$src/SuiteState.java" "$src/SuiteStorageLease.java" "$src/SuiteNoticeQueue.java" \
  "$src/NoticeImage.java" "$src/NoticeTimeline.java" "$app_dir/tests/"*.java
"$java" -classpath "$tmp:$classpath" com.local.camoverlay.NoticeTest
"$java" -classpath "$tmp:$classpath" com.local.camoverlay.MqttClientTest
"$java" -classpath "$tmp:$classpath" com.local.camoverlay.SuiteStateTest "$app_dir/../docs/protocol/examples-v2.json"
"$java" -classpath "$tmp:$classpath" com.local.camoverlay.SuiteRendererTest
"$java" -classpath "$tmp:$classpath" com.local.camoverlay.HaDiscoveryTest
