#!/bin/bash
# 编译 BurpShot 扩展（产物 dist/burpshot-extension.jar）
# 需要 JDK 22+（代码用了 java.lang.foreign）；Montoya API 首次会自动从 Maven Central 下载。
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(dirname "$HERE")"
MONTOYA_VERSION="${MONTOYA_VERSION:-2026.2}"
MONTOYA_JAR="$ROOT/vendor/montoya/montoya-api.jar"
MONTOYA_URL="https://repo1.maven.org/maven2/net/portswigger/burp/extensions/montoya-api/${MONTOYA_VERSION}/montoya-api-${MONTOYA_VERSION}.jar"
OUT="$ROOT/dist"
CLASSES="$HERE/build/classes"
BURP_JAVA_HOME="/Applications/Burp Suite Professional.app/Contents/Resources/jre.bundle/Contents/Home"

if [ ! -f "$MONTOYA_JAR" ]; then
  mkdir -p "$(dirname "$MONTOYA_JAR")"
  echo "downloading Montoya API ${MONTOYA_VERSION} from Maven Central ..."
  curl -fsSL -o "$MONTOYA_JAR" "$MONTOYA_URL"
fi

pick_java_home() {
  local jh
  if [ -n "${JAVA_HOME_OVERRIDE:-}" ]; then echo "$JAVA_HOME_OVERRIDE"; return; fi
  if [ "$(uname)" = "Darwin" ]; then
    jh="$(/usr/libexec/java_home -v 22+ 2>/dev/null || true)"
    if [ -n "$jh" ] && [ -x "$jh/bin/javac" ]; then echo "$jh"; return; fi
  fi
  if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/javac" ]; then
    if "$JAVA_HOME/bin/javac" -version 2>&1 | grep -qE 'javac (2[2-9]|[3-9][0-9])'; then echo "$JAVA_HOME"; return; fi
  fi
  if [ -x "$BURP_JAVA_HOME/bin/javac" ]; then echo "$BURP_JAVA_HOME"; return; fi
  echo ""
}
JH="$(pick_java_home)"
if [ -n "$JH" ]; then JAVAC_BIN="$JH/bin/javac"; JAR_BIN="$JH/bin/jar"; else JAVAC_BIN="javac"; JAR_BIN="jar"; fi
rm -rf "$CLASSES"; mkdir -p "$CLASSES" "$OUT"
"$JAVAC_BIN" --release 22 -encoding UTF-8 -Xlint:all,-serial,-processing -cp "$MONTOYA_JAR" -d "$CLASSES" "$HERE"/src/burpshot/*.java
"$JAR_BIN" --create --file "$OUT/burpshot-extension.jar" -C "$CLASSES" .
echo "built $OUT/burpshot-extension.jar (javac: $JAVAC_BIN)"
