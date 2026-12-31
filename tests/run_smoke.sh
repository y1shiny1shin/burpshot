#!/bin/bash
# End-to-end smoke test for BurpShot.
# Requires a Burp Suite instance with the BurpShot extension loaded
# (set BURPSHOT_TEST_PORT to that instance's extension port, default 18765).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PORT="${BURPSHOT_TEST_PORT:-17707}"
TARGET_PORT="18999"

# 1) local reflecting target
if ! curl -s --max-time 1 "http://127.0.0.1:${TARGET_PORT}/health" >/dev/null 2>&1; then
  nohup python3.9 "$ROOT/tests/local_target.py" "$TARGET_PORT" >/tmp/burpshot_target.log 2>&1 &
  TARGET_PID=$!
  trap 'kill $TARGET_PID 2>/dev/null || true' EXIT
  sleep 1
fi

# 2) make sure the extension answers
if ! curl -s --max-time 3 "http://127.0.0.1:${PORT}/status" >/dev/null 2>&1; then
  echo "BurpShot extension is not reachable on 127.0.0.1:${PORT}." >&2
  echo "Load dist/burpshot-extension.jar in Burp (Extensions -> Installed -> Add -> Java), then retry." >&2
  exit 2
fi

BURPSHOT_OUT_DIR="${BURPSHOT_OUT_DIR:-/tmp/burpshot_smoke_out}" python3.9 "$ROOT/tests/mcp_stdio_client.py" "$PORT"
