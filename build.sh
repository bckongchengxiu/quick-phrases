#!/usr/bin/env bash
# 快捷短语 0.0.61（正式版）构建脚本：展开菜单说明/照片去「一键」并加收起所有说明/收起所有照片（展开/收起各单独一项）；收藏视图去掉「可直接展开复制」、「全部取消收藏」单独一行；置顶视图顶部加已置顶数量+全部取消置顶；所有标题显示📌⭐（灰色未置顶/未收藏点一下变彩色、彩色点一下取消），长按跳置顶/收藏页；标题⋮菜单去掉置顶/收藏开关；向下插入都去掉只留向上插入。无 Gradle，直接用 Android build-tools 打包。
# 需要：JDK 17（JAVA_HOME 或 PATH 中有 java/keytool）、Android SDK（ANDROID_HOME，
# 含 platforms/android-34 与 build-tools）。正式版从 0.0.1 开始，沿用同一把固定 keystore 签名（versionCode 102 大于 0.0.60 的 101，可覆盖安装保数据）。APK 文件名中文命名带版本号：快捷短语_0.0.61.apk。
set -euo pipefail
cd "$(dirname "$0")"
[ -n "${JAVA_HOME:-}" ] && export PATH="$JAVA_HOME/bin:$PATH"
OUT="${1:-快捷短语_0.0.61.apk}"
: "${ANDROID_HOME:=${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
BT="$(ls -d "$ANDROID_HOME"/build-tools/* 2>/dev/null | sort -V | tail -1)"
PLATFORM="$ANDROID_HOME/platforms/android-34/android.jar"
[ -n "$BT" ] && [ -f "$PLATFORM" ] || { echo "缺少 Android SDK build-tools 或 platforms/android-34（ANDROID_HOME=$ANDROID_HOME）"; exit 1; }
WORK="$(mktemp -d)"; trap 'rm -rf "$WORK"' EXIT

# 图标 PNG 以 base64 文本入库（快照推送只能传文本），构建时解码到 res
for d in mdpi hdpi xhdpi xxhdpi xxxhdpi; do
  mkdir -p "app/res/mipmap-$d"
  base64 -d "icon/ic_launcher-$d.png.b64" > "app/res/mipmap-$d/ic_launcher.png"
done
base64 -d icon/ic_launcher_foreground.png.b64 > app/res/mipmap-xxxhdpi/ic_launcher_foreground.png
base64 -d icon/ic_launcher_background.png.b64 > app/res/mipmap-xxxhdpi/ic_launcher_background.png

# 编译资源并链接
"$BT/aapt2" compile --dir app/res -o "$WORK/res.zip"
"$BT/aapt2" link -o "$WORK/unsigned.apk" -I "$PLATFORM" \
  --manifest app/AndroidManifest.xml -A app/assets "$WORK/res.zip"

# 编译 Java -> dex
mkdir -p "$WORK/classes"
find app/java -name '*.java' > "$WORK/sources.txt"
javac -encoding UTF-8 -source 17 -target 17 -cp "$PLATFORM" -d "$WORK/classes" @"$WORK/sources.txt"
find "$WORK/classes" -name '*.class' > "$WORK/classes.txt"
"$BT/d8" --lib "$PLATFORM" --min-api 24 --output "$WORK" @"$WORK/classes.txt"

# 把 classes.dex 塞进 APK，对齐并签名
(cd "$WORK" && zip -q unsigned.apk classes.dex)
"$BT/zipalign" -f 4 "$WORK/unsigned.apk" "$WORK/aligned.apk"
# 固定用同一把 debug keystore，保证后续版本能覆盖安装、数据不丢。
# 优先复用已有 keystore（环境变量 > 工作区私有位置 ../debug.keystore > ~/.android），不存在才生成。
# keystore 是私钥，绝不提交到 GitHub（.gitignore 已排除）。
if [ -n "${DEBUG_KEYSTORE:-}" ]; then KEYSTORE="$DEBUG_KEYSTORE"
elif [ -f ../debug.keystore ]; then KEYSTORE="../debug.keystore"
else KEYSTORE="$HOME/.android/debug.keystore"; fi
mkdir -p "$(dirname "$KEYSTORE")"
# 签名密码/别名可由环境变量传入（GitHub Actions 里来自 Secrets），缺省用 debug 默认值。
KS_PASS="${SUPER_COPY_KEYSTORE_PASSWORD:-android}"
KEY_PASS="${SUPER_COPY_KEY_PASSWORD:-$KS_PASS}"
KEY_ALIAS="${SUPER_COPY_KEY_ALIAS:-androiddebugkey}"
if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair -keystore "$KEYSTORE" -storepass "$KS_PASS" -keypass "$KEY_PASS" \
    -alias "$KEY_ALIAS" -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
fi
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass "pass:$KS_PASS" --key-pass "pass:$KEY_PASS" \
  --ks-key-alias "$KEY_ALIAS" --out "$OUT" "$WORK/aligned.apk"
"$BT/apksigner" verify "$OUT"
echo "APK 已生成: $OUT"
