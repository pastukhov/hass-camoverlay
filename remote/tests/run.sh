#!/usr/bin/env bash
set -euo pipefail

app_dir=$(cd -- "$(dirname -- "$0")/.." && pwd)
: "${CAMOVERLAY_JSON_JAR:?Set CAMOVERLAY_JSON_JAR to an Android org.json JAR for JVM tests}"
java=${JAVA_HOME:+"$JAVA_HOME/bin/"}java
javac=${JAVA_HOME:+"$JAVA_HOME/bin/"}javac
tmp=$(mktemp -d)
trap 'rm -r -- "$tmp"' EXIT
source "$app_dir/dependencies.sh"
load_remote_dependencies

openssl req -x509 -newkey rsa:2048 -nodes -days 1 -subj '/CN=CamOverlay Remote smoke CA' \
  -addext 'basicConstraints=critical,CA:TRUE' -addext 'keyUsage=critical,keyCertSign,cRLSign' \
  -keyout "$tmp/ca.key" -out "$tmp/ca.pem" 2>"$tmp/openssl.log"
openssl req -new -newkey rsa:2048 -nodes -subj '/CN=CamOverlay Remote smoke broker' \
  -keyout "$tmp/leaf.key" -out "$tmp/leaf.csr" 2>>"$tmp/openssl.log"
cat > "$tmp/ext" <<'EXT'
subjectAltName=IP:127.0.0.1
extendedKeyUsage=serverAuth
basicConstraints=critical,CA:FALSE
EXT
openssl x509 -req -in "$tmp/leaf.csr" -CA "$tmp/ca.pem" -CAkey "$tmp/ca.key" -CAcreateserial \
  -days 1 -extfile "$tmp/ext" -out "$tmp/leaf.pem" 2>>"$tmp/openssl.log"
openssl pkcs12 -export -out "$tmp/broker.p12" -inkey "$tmp/leaf.key" -in "$tmp/leaf.pem" \
  -certfile "$tmp/ca.pem" -passout pass:temporary-smoke-password

classpath="$CAMOVERLAY_JSON_JAR:$remote_paho:$remote_zxing"
src="$app_dir/src/com/local/camoverlay/remote"
"$javac" --release 8 -encoding UTF-8 -classpath "$classpath" -d "$tmp" \
  "$src/Wire.java" "$src/BrokerProfile.java" "$app_dir/tests/RemoteTest.java"
"$java" -classpath "$tmp:$classpath" com.local.camoverlay.remote.RemoteTest "$tmp"
