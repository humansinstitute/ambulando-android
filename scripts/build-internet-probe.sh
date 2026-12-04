#!/bin/sh
# Builds a disposable separate-UID DNS/HTTPS probe. Install only on an owned test device.
# Usage: JAVA_HOME=<JDK> ANDROID_HOME=<SDK> scripts/build-internet-probe.sh <ignored-output-dir>
set -eu
cd "$(dirname "$0")/.."
probe_output=${1:?supply a disposable output directory}
sdk_path=${ANDROID_HOME:-$HOME/Library/Android/sdk}
build_tools="$sdk_path/build-tools/36.1.0"
android_jar="$sdk_path/platforms/android-36/android.jar"
mkdir -p "$probe_output/classes" "$probe_output/dex"
"$JAVA_HOME/bin/javac" -source 11 -target 11 -classpath "$android_jar" -d "$probe_output/classes" test-fixtures/internet-probe/InternetProbe.java
"$build_tools/d8" --lib "$android_jar" --output "$probe_output/dex" "$probe_output/classes/studio/otherstuff/fipsinternetprobe/InternetProbe.class"
"$build_tools/aapt2" link -I "$android_jar" --manifest test-fixtures/internet-probe/AndroidManifest.xml -o "$probe_output/probe.apk"
python3 - "$probe_output" <<'PY'
import sys,zipfile
from pathlib import Path
root=Path(sys.argv[1])
with zipfile.ZipFile(root/'probe.apk','a') as archive: archive.write(root/'dex/classes.dex','classes.dex')
PY
# Standard disposable Android debug key only; never an application release key.
"$build_tools/apksigner" sign --ks "$HOME/.android/debug.keystore" --ks-pass pass:android "$probe_output/probe.apk"
