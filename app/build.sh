#!/bin/sh
# Builds Retro Antenna without Gradle: aapt2 -> javac -> d8 (app + ExoPlayer jars in libs/) -> zipalign -> apksigner.
# Output: build/RetroAntenna.apk   (toolchain borrowed from D:/Cluade/tivo)
# SHARE=1 sh build.sh -> clean build to give away (debuggable off, so WebView debugging is off too)
set -e
cd "$(dirname "$0")"
T=/d/Cluade/tivo
LIBS=../libs
export JAVA_HOME="$(ls -d $T/jdk/*/ | head -1)"
J="$JAVA_HOME/bin"
BT=$T/sdk/build-tools/34.0.0
JAR=$T/sdk/platforms/android-34/android.jar
CP="$(cygpath -w "$JAR")$(for f in $LIBS/*.jar; do printf ";%s" "$(cygpath -w "$f")"; done)"
rm -rf build && mkdir -p build/gen build/obj build/dex
MANIFEST=AndroidManifest.xml
if [ "$SHARE" = 1 ]; then sed 's/android:debuggable="true"/android:debuggable="false"/' AndroidManifest.xml > build/share-manifest.xml; MANIFEST=build/share-manifest.xml; fi

"$BT/aapt2.exe" compile --dir res -o build/res.zip
"$BT/aapt2.exe" link -o build/unsigned.apk -I "$JAR" --manifest "$MANIFEST" -A assets --java build/gen \
  --min-sdk-version 24 --target-sdk-version 34 build/res.zip
"$J/javac.exe" -encoding UTF-8 -nowarn --release 11 -cp "$CP" -d build/obj $(find src build/gen -name '*.java')
# library jars are dexed once and cached (they never change)
if [ ! -f ../libs-dex/classes.dex ]; then
  mkdir -p ../libs-dex
  "$BT/d8.bat" --lib "$JAR" --min-api 24 --release --output ../libs-dex $LIBS/*.jar
fi
"$BT/d8.bat" --lib "$JAR" --min-api 24 --release --output build/dex $(find build/obj -name '*.class') $(ls ../libs-dex/*.dex)
(cd build/dex && "$BT/aapt.exe" add ../unsigned.apk *.dex >/dev/null)
"$BT/zipalign.exe" -f 4 build/unsigned.apk build/aligned.apk

[ -f ../zapper.keystore ] || "$J/keytool.exe" -genkeypair -keystore ../zapper.keystore -alias zapper \
  -keyalg RSA -keysize 2048 -validity 36500 -storepass zapper -keypass zapper -dname "CN=Zapper" >/dev/null 2>&1
"$BT/apksigner.bat" sign --ks ../zapper.keystore --ks-pass pass:zapper --out build/RetroAntenna.apk build/aligned.apk
ls -la build/RetroAntenna.apk
