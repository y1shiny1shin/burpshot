#!/usr/bin/env python3.9
# -*- coding: utf-8 -*-
"""
BurpShot stdio bridge (optional).

The BurpShot Burp extension itself is a complete MCP server over HTTP on 127.0.0.1:17707
(Streamable HTTP: POST /mcp, legacy SSE: GET /sse) — MCP clients that speak HTTP connect to it
directly and do NOT need this script.

This file is only a dumb stdio <-> HTTP pipe for MCP clients that can only launch stdio servers
(Claude Desktop, Claude Code with stdio transport, ARTEX stdio transport, ...). It forwards every
JSON-RPC message from stdin to the extension's POST /mcp endpoint and prints the responses.

No tool logic lives here: tool definitions, execution, screenshots and PNG saving are all done
inside the Burp extension.
"""

import json
import os
import socket
import sys
import urllib.error
import urllib.request
from pathlib import Path

DEFAULT_HOST = "127.0.0.1"
DEFAULT_PORT = 17707
REQUEST_TIMEOUT = 300.0


def base_url():
    """Resolve the extension base URL: BURPSHOT_PORT env > ~/.burpshot/runtime.json > 17707."""
    host = (os.environ.get("BURPSHOT_HOST") or DEFAULT_HOST).strip() or DEFAULT_HOST
    port = (os.environ.get("BURPSHOT_PORT") or "").strip()
    if not port:
        cands = []
        env_rt = os.environ.get("BURPSHOT_RUNTIME")
        if env_rt:
            cands.append(Path(os.path.expanduser(env_rt)))
        cands.append(Path.home() / ".burpshot" / "runtime.json")
        for cand in cands:
            try:
                if cand.is_file():
                    d = json.loads(cand.read_text(encoding="utf-8"))
                    if d.get("port"):
                        port = str(d["port"])
                        host = str(d.get("host") or host)
                        break
            except Exception:
                pass
    if not port:
        port = str(DEFAULT_PORT)
    return "http://%s:%s" % (host, port)


def not_connected_message():
    return (
        "无法连接 BurpShot 扩展（%s/mcp）。请确认 Burp Suite 正在运行，并且已加载 BurpShot 扩展"
        "（Burp → 扩展 → 已安装 → 添加 → 扩展类型选 Java → 选择 burpshot-extension.jar）。"
        "扩展加载后会在 http://127.0.0.1:%s/mcp 直接提供 MCP 服务。"
    )


def write_line(obj):
    sys.stdout.buffer.write((json.dumps(obj, ensure_ascii=False) + "\n").encode("utf-8"))
    sys.stdout.buffer.flush()


def forward(msg, url):
    """POSTs one JSON-RPC message to the extension; returns list of JSON-RPC reply objects."""
    data = json.dumps(msg, ensure_ascii=False).encode("utf-8")
    headers = {
        "Content-Type": "application/json",
        "Accept": "application/json, text/event-stream",
        "MCP-Protocol-Version": "2025-06-18",
    }
    req = urllib.request.Request(url + "/mcp", data=data, headers=headers, method="POST")
    with urllib.request.urlopen(req, timeout=REQUEST_TIMEOUT) as r:
        ctype = (r.headers.get("Content-Type") or "").lower()
        raw = r.read()
    if not raw:
        return []  # 202 Accepted (notification)
    text = raw.decode("utf-8", "replace")
    if ctype.startswith("text/event-stream"):
        out = []
        for line in text.splitlines():
            if line.startswith("data:"):
                payload = line[5:].strip()
                if payload:
                    try:
                        out.append(json.loads(payload))
                    except ValueError:
                        pass
        return out
    try:
        parsed = json.loads(text)
    except ValueError:
        return []
    if isinstance(parsed, list):
        return parsed
    return [parsed]


def main():
    if "--print-config" in sys.argv:
        print("base_url=%s" % base_url())
        return
    url = base_url()
    if os.environ.get("BURPSHOT_DEBUG"):
        sys.stderr.write("[burpshot-stdio] bridging stdio -> %s/mcp\n" % url)
        sys.stderr.flush()
    stdin = sys.stdin.buffer
    while True:
        try:
            line = stdin.readline()
        except KeyboardInterrupt:
            break
        if not line:
            break
        line = line.strip()
        if not line:
            continue
        try:
            msg = json.loads(line.decode("utf-8"))
        except Exception:
            continue
        try:
            replies = forward(msg, url)
        except urllib.error.HTTPError as e:
            body = ""
            try:
                body = e.read().decode("utf-8", "replace")[:300]
            except Exception:
                pass
            replies = []
            if isinstance(msg, dict) and msg.get("id") is not None:
                replies = [{"jsonrpc": "2.0", "id": msg.get("id"),
                            "error": {"code": -32000, "message": "BurpShot HTTP %d: %s" % (e.code, body)}}]
        except (urllib.error.URLError, socket.timeout, ConnectionError, OSError) as e:
            reason = getattr(e, "reason", e)
            if os.environ.get("BURPSHOT_DEBUG"):
                sys.stderr.write("[burpshot-stdio] not connected: %s\n" % reason)
                sys.stderr.flush()
            replies = []
            if isinstance(msg, dict) and msg.get("id") is not None:
                label = "initialize" if msg.get("method") == "initialize" else str(msg.get("method"))
                replies = [{"jsonrpc": "2.0", "id": msg.get("id"),
                            "error": {"code": -32000,
                                      "message": (not_connected_message() % (url, url.split(":")[-1])) + " [%s: %s]" % (label, reason)}}]
        for reply in replies:
            write_line(reply)


if __name__ == "__main__":
    main()
