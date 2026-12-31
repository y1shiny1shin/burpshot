#!/bin/bash
# 启动一个隔离的测试用 Burp 实例（独立 user.home / 项目文件 / 代理端口），并预加载
# dist/burpshot-extension.jar —— 开发调试用，不会影响你正在用的 Burp。
# 扩展以 auto_reload 方式加载：重新 ./extension/build.sh 后约 4 秒自动热重载。
#
# 环境变量:
#   BURP_APP                 Burp 应用路径（默认 /Applications/Burp Suite Professional.app）
#   BURP_JAVAAGENT           （可选）需要附加的 -javaagent，例如 /path/to/agent.jar=args
#   BURPSHOT_TEST_HOME       测试用 user.home（默认 /tmp/burpshot_test_home）
#   BURPSHOT_TEST_PORT       扩展监听端口（默认 17707；被占用会自动顺延）
#   BURPSHOT_TEST_PROXY_PORT 测试实例代理端口（默认 18080）
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
APP="${BURP_APP:-/Applications/Burp Suite Professional.app}"
JAVA="$APP/Contents/Resources/jre.bundle/Contents/Home/bin/java"
APPDIR="$APP/Contents/Resources/app"
TESTHOME="${BURPSHOT_TEST_HOME:-/tmp/burpshot_test_home}"
PORT="${BURPSHOT_TEST_PORT:-17707}"
mkdir -p "$TESTHOME"
[ -f "$ROOT/dist/burpshot-extension.jar" ] || "$ROOT/extension/build.sh"
cat > "$TESTHOME/user-config.json" <<JSON
{
  "user_options": {
    "extender": {
      "extensions": [
        {
          "extension_file": "$ROOT/dist/burpshot-extension.jar",
          "extension_type": "java",
          "loaded": true,
          "name": "BurpShot",
          "output": "ui",
          "errors": "ui",
          "auto_reload": true,
          "use_ai": false
        }
      ],
      "settings": { "automatically_reload_extensions_on_startup": true, "suppress_extension_loaded_popup": true }
    }
  }
}
JSON
cat > "$TESTHOME/project-config.json" <<JSON
{
  "proxy": {
    "request_listeners": [
      {
        "certificate_mode": "per_host",
        "custom_tls_protocols": [],
        "enable_http2": true,
        "listen_mode": "loopback_only",
        "listener_port": ${BURPSHOT_TEST_PROXY_PORT:-18080},
        "running": true,
        "use_custom_tls_protocols": false
      }
    ]
  }
}
JSON
cd "$APPDIR"
AGENT_ARGS=()
if [ -n "${BURP_JAVAAGENT:-}" ]; then AGENT_ARGS+=("-javaagent:${BURP_JAVAAGENT}"); fi
exec "$JAVA" -Duser.home="$TESTHOME" -Dburpshot.port="$PORT" -Dburpshot.project="$ROOT" \
  ${AGENT_ARGS[@]+"${AGENT_ARGS[@]}"} \
  --add-opens=java.desktop/javax.swing=ALL-UNNAMED --add-opens=java.base/java.lang=ALL-UNNAMED \
  -jar burpsuite_pro.jar --disable-auto-update \
  --user-config-file="$TESTHOME/user-config.json" \
  --config-file="$TESTHOME/project-config.json" \
  --project-file="$TESTHOME/test.burp" ${1+"$@"}
