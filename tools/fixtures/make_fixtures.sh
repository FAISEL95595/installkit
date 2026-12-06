#!/bin/bash
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
OUT="${1:-$HERE/../../core/src/test/resources/fixtures}"
AAPT2="${AAPT2:-aapt2}"
ZIPALIGN="${ZIPALIGN:-zipalign}"
APKSIGNER="${APKSIGNER:-apksigner}"
ANDROID_JAR="${ANDROID_JAR:?set ANDROID_JAR to platforms/android-XX/android.jar}"
PKG=com.faisel.installkit.fixture
mkdir -p "$OUT"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

sign() {
  local in="$1" out="$2" ks="${3:-test}"
  "$ZIPALIGN" -f 4 "$in" "$WORK/aligned.apk"
  "$APKSIGNER" sign --ks "$HERE/$ks.jks" --ks-pass pass:installkit --key-pass pass:installkit --out "$out" "$WORK/aligned.apk"
  rm -f "$out.idsig"
}

base() {
  local pkg="$1" ver="$2" out="$3" ks="${4:-test}" extra="${5:-}"
  cat > "$WORK/m.xml" <<X
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="$pkg" android:versionCode="$ver" android:versionName="$ver.0" $extra>
  <uses-sdk android:minSdkVersion="21" android:targetSdkVersion="34"/>
  <application android:label="InstallKit fixture" android:hasCode="false">
    <activity android:name="android.app.Activity" android:exported="true">
      <intent-filter><action android:name="android.intent.action.MAIN"/><category android:name="android.intent.category.LAUNCHER"/></intent-filter>
    </activity>
  </application>
</manifest>
X
  "$AAPT2" link -o "$WORK/u.apk" --manifest "$WORK/m.xml" -I "$ANDROID_JAR"
  sign "$WORK/u.apk" "$out" "$ks"
}

split() {
  local name="$1" ver="$2" out="$3" attrs="${4:-}"
  cat > "$WORK/s.xml" <<X
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="$PKG" android:versionCode="$ver" split="$name" $attrs>
  <application android:hasCode="false"/>
</manifest>
X
  "$AAPT2" link -o "$WORK/s.apk" --manifest "$WORK/s.xml" -I "$ANDROID_JAR"
  sign "$WORK/s.apk" "$out"
}

for v in 2 3 4; do
  base "$PKG" "$v" "$OUT/base-v$v.apk"
done
base "$PKG" 5 "$OUT/base-v5-other-key.apk" other
base "$PKG.other" 1 "$OUT/other-package.apk"
for q in arm64_v8a armeabi_v7a x86_64 x86 hdpi xhdpi xxhdpi en iw fr; do
  split "config.$q" 3 "$OUT/split_config.$q.apk"
  split "config.$q" 4 "$OUT/v4_split_config.$q.apk"
done
split extra 3 "$OUT/split_extra.apk" 'android:isFeatureSplit="true"'
split extra.config.arm64_v8a 3 "$OUT/split_extra.config.arm64_v8a.apk" 'configForSplit="extra"'
split extra.config.x86_64 3 "$OUT/split_extra.config.x86_64.apk" 'configForSplit="extra"'
ls -la "$OUT"
