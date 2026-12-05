#!/usr/bin/env bash
# Sourced by the build and smoke-test scripts.
load_remote_dependencies() {
  local destination=${CAMOVERLAY_REMOTE_DEPS:-"${XDG_CACHE_HOME:-$HOME/.cache}/camoverlay-remote"}
  mkdir -p -- "$destination"
  destination=$(cd -- "$destination" && pwd)
  remote_paho="$destination/paho.jar"
  remote_zxing="$destination/zxing.jar"
  fetch_remote_jar "$remote_paho" \
    org/eclipse/paho/org.eclipse.paho.client.mqttv3/1.2.5/org.eclipse.paho.client.mqttv3-1.2.5.jar \
    59914287adac506a28d5e8172eed262a22605f3df4d426b9d92f41dae2448185
  fetch_remote_jar "$remote_zxing" com/google/zxing/core/3.5.3/core-3.5.3.jar \
    8d8064c1636fdaef7189dd9055c7d59950a8940a12f2293956446ec3c109fd82
}

fetch_remote_jar() {
  local destination=$1 artifact=$2 digest=$3 download
  if [[ -f $destination ]] && sha256sum --status -c <<<"$digest  $destination"; then
    return
  fi
  download=$(mktemp "$destination.XXXXXXXX")
  if curl --proto '=https' -fsSL --retry 2 -o "$download" "https://repo.maven.apache.org/maven2/$artifact" &&
      sha256sum --status -c <<<"$digest  $download"; then
    mv -- "$download" "$destination"
    return
  fi
  rm -f -- "$download"
  echo "Could not verify $artifact" >&2
  return 1
}
