#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
# バージョンはここ1箇所で管理する (versionCodeは major*10000+minor*100+patch で自動算出)
VERSION_NAME=1.4.2
VERSION_CODE=$(echo "$VERSION_NAME" | awk -F. '{printf "%d", $1*10000 + $2*100 + $3}')
APK_OUT="../your_files/edcb-ts-viewer-v${VERSION_NAME}.apk"
TOOLS=../redmi-mdm/tools
BT=$TOOLS/android-14
AJAR=$TOOLS/android-34/android.jar
KOTLINC=$TOOLS/kotlinc/bin/kotlinc
OUT=build
rm -rf "$OUT"; mkdir -p "$OUT/classes" "$OUT/res" "$OUT/libs" "$OUT/gen"

# ライブラリAARからclasses.jarとresを取り出す (Media3 ExoPlayer等、libs/に同梱)
LIB_JARS=""
for aar in libs/*.aar; do
  name=$(basename "$aar" .aar)
  unzip -q -o "$aar" classes.jar -d "$OUT/libs/$name"
  LIB_JARS="$LIB_JARS $OUT/libs/$name/classes.jar"
  if [ "$(unzip -l "$aar" | grep -c ' res/')" -gt 0 ]; then
    mkdir -p "$OUT/res-src/$name"
    unzip -q -o "$aar" 'res/*' -d "$OUT/res-src/$name"
  fi
done
for jar in libs/*.jar; do LIB_JARS="$LIB_JARS $jar"; done

# リソース: アプリ + ライブラリ (exoplayer/core)
"$BT/aapt2" compile --dir app/src/main/res -o "$OUT/res/app.zip"
RES_ZIPS="$OUT/res/app.zip"
for d in "$OUT"/res-src/*/res; do
  name=$(basename "$(dirname "$d")")
  "$BT/aapt2" compile --dir "$d" -o "$OUT/res/$name.zip"
  RES_ZIPS="$RES_ZIPS $OUT/res/$name.zip"
done
"$BT/aapt2" link -o "$OUT/unsigned.apk" -I "$AJAR" \
  --manifest app/src/main/AndroidManifest.xml \
  --min-sdk-version 26 --target-sdk-version 34 \
  --version-code "$VERSION_CODE" --version-name "$VERSION_NAME" \
  --java "$OUT/gen" \
  --extra-packages androidx.media3.exoplayer:androidx.core \
  $RES_ZIPS

# aapt2生成のR.javaをKotlinのRスタブへ変換 (javacが無い環境のため)
python3 - "$OUT/gen" "$OUT/gen" <<'PYEOF'
import os, re, sys
gen, outdir = sys.argv[1], sys.argv[2]
chunks = []
for root, _, files in os.walk(gen):
    if 'R.java' not in files:
        continue
    path = os.path.join(root, 'R.java')
    src = open(path).read()
    pkg = re.search(r'package\s+([\w.]+);', src).group(1)
    if pkg == 'com.toromame.edcbtsviewer':
        continue
    lines = [f'package {pkg}', 'object R {']
    # public static final class xxx { ... }
    for m in re.finditer(r'public static final class (\w+) \{(.*?)\n  \}', src, re.S):
        cls, body = m.group(1), m.group(2)
        lines.append(f'  object {cls} {{')
        for f in re.finditer(r'public static final int (\w+)=(-?0x[0-9a-fA-F]+|-?\d+);', body):
            lines.append(f'    @JvmField val {f.group(1)}: Int = {f.group(2)}')
        for f in re.finditer(r'public static final int\[\] (\w+) = \{([^}]*)\};', body):
            vals = ','.join(v.strip() for v in f.group(2).split(',') if v.strip())
            lines.append(f'    @JvmField val {f.group(1)}: IntArray = intArrayOf({vals})')
        lines.append('  }')
    lines.append('}')
    out = os.path.join(outdir, 'RStub-' + pkg.replace('.', '-') + '.kt')
    open(out, 'w').write('\n'.join(lines) + '\n')
    print('R stub:', out)
PYEOF

CP="$AJAR$(echo "$LIB_JARS" | tr ' ' ':')"
"$KOTLINC" -classpath "$CP" -d "$OUT/classes" \
  app/src/main/java/com/toromame/edcbtsviewer/Main.kt \
  app/src/main/java/com/toromame/edcbtsviewer/Ts.kt \
  app/src/main/java/com/toromame/edcbtsviewer/Player.kt \
  app/src/main/java/com/toromame/edcbtsviewer/Mpeg2Sw.kt \
  app/src/main/java/com/toromame/edcbtsviewer/Mirakurun.kt \
  "$OUT"/gen/RStub-*.kt

"$BT/d8" --lib "$AJAR" --min-api 26 --output "$OUT" \
  $(find "$OUT/classes" -name '*.class') \
  $LIB_JARS \
  "$TOOLS/kotlinc/lib/kotlin-stdlib.jar"

# MPEG-2 SWデコーダ (FFmpeg libavcodec, LGPL-2.1+) ネイティブライブラリ
bash native-build/build-native.sh
mkdir -p "$OUT/apkroot/lib" "$OUT/apkroot/assets"
for abi in arm64-v8a armeabi-v7a x86_64; do
  mkdir -p "$OUT/apkroot/lib/$abi"
  cp "app/src/main/jniLibs/$abi/libmpeg2sw.so" "$OUT/apkroot/lib/$abi/"
done
cp native-build/COPYING.LGPLv2.1 "$OUT/apkroot/assets/FFmpeg-LICENSE-LGPLv2.1.txt"
cat > "$OUT/apkroot/assets/NOTICE.txt" <<'NOTICE'
This application includes FFmpeg libavcodec/libavutil (MPEG-1/2 video decoder only),
licensed under the GNU Lesser General Public License v2.1 or later.
FFmpeg source: https://ffmpeg.org/releases/ffmpeg-7.1.1.tar.xz
Build configuration: see native-build/build-ffmpeg.sh in the source tree.
NOTICE
(cd "$OUT/apkroot" && zip -q -r ../unsigned.apk lib assets)
(cd "$OUT" && zip -q unsigned.apk classes*.dex && ../"$BT/zipalign" -f 4 unsigned.apk aligned.apk)

if [ ! -f debug.keystore ]; then
  keytool -genkeypair -keystore debug.keystore -storepass android -keypass android \
    -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=EdcbTsViewer" >/dev/null 2>&1
fi
mkdir -p ../your_files
"$BT/apksigner" sign --ks debug.keystore --ks-pass pass:android \
  --key-pass pass:android --out "$APK_OUT" "$OUT/aligned.apk"
"$BT/apksigner" verify --verbose "$APK_OUT"
ls -l "$APK_OUT"
sha256sum "$APK_OUT"
