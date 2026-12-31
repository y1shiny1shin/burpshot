#!/usr/bin/env python3.9
"""Protocol-level tests for the MCP endpoints served directly by the BurpShot extension.

Covers:
  * Streamable HTTP (POST /mcp) with the exact headers clients like ARTEX's mcphttp / Claude Code use
  * legacy HTTP+SSE transport (GET /sse + POST /messages?sessionId=...) like ARTEX's sse transport
  * security guards (Origin / Content-Type / Host) and CORS preflight

Usage: python3.9 tests/mcp_transport_test.py [port]   (default 17707; target 127.0.0.1:18999 must be up)
"""
import base64
import http.client
import json
import sys
import urllib.parse

PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 17707
HOST = "127.0.0.1"
TARGET = "http://127.0.0.1:18999/echo?q=%3Cscript%3Ealert(1)%3C/script%3E"

passed = 0
failed = 0


def check(name, cond, extra=""):
    global passed, failed
    if cond:
        passed += 1
        print("  PASS  %s" % name)
    else:
        failed += 1
        print("  FAIL  %s %s" % (name, extra))


def post(path, body, headers=None, raw_body=None):
    conn = http.client.HTTPConnection(HOST, PORT, timeout=120)
    h = {"Content-Type": "application/json", "Accept": "application/json, text/event-stream"}
    if headers:
        h.update(headers)
    data = raw_body if raw_body is not None else json.dumps(body, ensure_ascii=False).encode("utf-8")
    conn.request("POST", path, body=data, headers=h)
    r = conn.getresponse()
    raw = r.read()
    hdrs = dict((k.lower(), v) for k, v in r.getheaders())
    conn.close()
    parsed = None
    try:
        parsed = json.loads(raw.decode("utf-8")) if raw else None
    except Exception:
        pass
    return r.status, hdrs, parsed, raw


def get(path, headers=None, method="GET"):
    conn = http.client.HTTPConnection(HOST, PORT, timeout=15)
    conn.request(method, path, headers=headers or {})
    r = conn.getresponse()
    raw = r.read()
    hdrs = dict((k.lower(), v) for k, v in r.getheaders())
    conn.close()
    return r.status, hdrs, raw


def initialize_req(mid=1, version="2025-06-18", client="artex"):
    return {"jsonrpc": "2.0", "id": mid, "method": "initialize",
            "params": {"protocolVersion": version, "capabilities": {}, "clientInfo": {"name": client, "version": "0.2"}}}


def test_streamable_http():
    print("== Streamable HTTP (POST /mcp) ==")
    hdr = {"MCP-Protocol-Version": "2025-06-18"}

    st, h, j, raw = post("/mcp", initialize_req(), hdr)
    check("initialize -> 200 JSON", st == 200 and j and j.get("id") == 1, (st, raw[:200]))
    res = (j or {}).get("result") or {}
    check("initialize echoes protocolVersion 2025-06-18", res.get("protocolVersion") == "2025-06-18", res.get("protocolVersion"))
    check("serverInfo name=burpshot / tools capability", (res.get("serverInfo") or {}).get("name") == "burpshot"
          and "tools" in (res.get("capabilities") or {}))

    st, h, j, raw = post("/mcp", {"jsonrpc": "2.0", "method": "notifications/initialized", "params": {}}, hdr)
    check("notifications/initialized -> 202 empty", st == 202 and not raw, (st, raw[:100]))

    st, h, j, raw = post("/mcp", {"jsonrpc": "2.0", "id": 2, "method": "tools/list", "params": {}}, hdr)
    tools = ((j or {}).get("result") or {}).get("tools") or []
    names = sorted(t.get("name") for t in tools)
    want = sorted(["burp_status", "burp_send_http", "burp_repeater_send", "burp_editor_scroll", "burp_screenshot", "burp_ui", "burp_http_history", "burp_browser_screenshot"])
    check("tools/list -> 8 BurpShot tools", names == want, names)
    check("tools have object inputSchema", all(isinstance(t.get("inputSchema"), dict) and t["inputSchema"].get("type") == "object" for t in tools))

    st, h, j, raw = post("/mcp", {"jsonrpc": "2.0", "id": 3, "method": "tools/call",
                                  "params": {"name": "burp_status", "arguments": {}}}, hdr)
    txt = ((j or {}).get("result") or {}).get("content", [{}])[0].get("text", "")
    check("tools/call burp_status -> text", st == 200 and "BurpShot 扩展: 已连接" in txt, txt[:120])

    st, h, j, raw = post("/mcp", {"jsonrpc": "2.0", "id": 4, "method": "tools/call",
                                  "params": {"name": "burp_repeater_send", "arguments": {
                                      "tab": "transport-proof-1", "url": TARGET, "screenshot": True}}}, hdr, )
    content = ((j or {}).get("result") or {}).get("content") or []
    types = [c.get("type") for c in content]
    text = "\n".join(c.get("text", "") for c in content if c.get("type") == "text")
    check("tools/call burp_repeater_send (+screenshot) -> text blocks + image", types.count("text") >= 2 and types[-1] == "image"
          and "HTTP/1.1 200 OK" in text and "已保存截图" in text, (types, text[:200]))
    images = [c for c in content if c.get("type") == "image"]
    if images:
        png = base64.b64decode(images[0]["data"])
        check("inline image is a PNG", png[:8] == b"\x89PNG\r\n\x1a\n" and len(png) > 20000, len(png))
    saved = None
    for line in text.splitlines():
        if line.startswith("已保存截图: "):
            saved = line[len("已保存截图: "):].strip()
    import os
    check("screenshot written to disk by the extension", bool(saved) and os.path.isfile(saved), saved)

    st, h, j, raw = post("/mcp", {"jsonrpc": "2.0", "id": 5, "method": "does/not/exist"}, hdr)
    check("unknown method -> -32601", (j or {}).get("error", {}).get("code") == -32601, j)

    st, h, j, raw = post("/mcp", [{"jsonrpc": "2.0", "id": 6, "method": "ping"},
                                  {"jsonrpc": "2.0", "id": 7, "method": "tools/list"}], hdr)
    check("batch -> array of 2 responses", isinstance(j, list) and len(j) == 2 and j[0].get("id") == 6 and j[1].get("id") == 7, raw[:200])

    st, h, raw = get("/mcp")
    check("GET /mcp -> 405 (no server-initiated stream)", st == 405, st)
    st, h, raw = get("/mcp", method="DELETE")
    check("DELETE /mcp -> 200 (stateless)", st == 200, st)
    st, h, raw = get("/")
    check("GET / -> info (mcp path)", st == 200 and b"/mcp" in raw, raw[:120])

    print("== guards / CORS ==")
    st, h, j, raw = post("/mcp", {"jsonrpc": "2.0", "id": 9, "method": "ping"}, {"Origin": "http://evil.example"})
    check("foreign Origin -> 403", st == 403, (st, raw[:120]))
    st, h, j, raw = post("/mcp", {"jsonrpc": "2.0", "id": 9, "method": "ping"}, {"Origin": "http://localhost:3000"})
    check("loopback Origin -> allowed + CORS echo", st == 200 and h.get("access-control-allow-origin") == "http://localhost:3000", (st, h.get("access-control-allow-origin")))
    conn = http.client.HTTPConnection(HOST, PORT, timeout=15)
    conn.request("OPTIONS", "/mcp", headers={"Origin": "http://localhost:3000", "Access-Control-Request-Method": "POST",
                                             "Access-Control-Request-Headers": "content-type, mcp-protocol-version"})
    r = conn.getresponse()
    r.read()
    check("OPTIONS preflight -> 204 + allow headers", r.status == 204 and "content-type" in (r.getheader("Access-Control-Allow-Headers") or "").lower(), r.status)
    conn.close()
    st, h, j, raw = post("/mcp", None, {"Content-Type": "text/plain"}, raw_body=b"hello")
    check("non-JSON Content-Type -> 415", st == 415, st)
    st, h, j, raw = post("/mcp", None, raw_body=b"{not json")
    check("invalid JSON -> 400 + -32700", st == 400 and ((j or {}).get("error", {}).get("code") == -32700), (st, raw[:120]))


class SseStream:
    def __init__(self):
        self.conn = http.client.HTTPConnection(HOST, PORT, timeout=60)
        self.conn.request("GET", "/sse", headers={"Accept": "text/event-stream"})
        self.resp = self.conn.getresponse()
        self.status = self.resp.status
        self.ctype = self.resp.getheader("Content-Type") or ""

    def next_data(self):
        while True:
            line = self.resp.readline()
            if not line:
                return None
            line = line.decode("utf-8", "replace").rstrip("\r\n")
            if line.startswith("data:"):
                return line[5:].strip()

    def close(self):
        try:
            self.conn.close()
        except Exception:
            pass


def test_legacy_sse():
    print("== legacy SSE (GET /sse + POST /messages) ==")
    sse = SseStream()
    check("GET /sse -> 200 text/event-stream", sse.status == 200 and sse.ctype.startswith("text/event-stream"), (sse.status, sse.ctype))
    endpoint = sse.next_data()
    check("first data event announces endpoint", endpoint is not None and endpoint.startswith("/messages?sessionId="), endpoint)
    if not endpoint:
        return

    def rpc(mid, method, params=None):
        if mid is None:
            st, h, j, raw = post(endpoint, {"jsonrpc": "2.0", "method": method, "params": params or {}})
            return st, None
        st, h, j, raw = post(endpoint, {"jsonrpc": "2.0", "id": mid, "method": method, "params": params or {}})
        if st != 202:
            return st, None
        line = sse.next_data()
        return st, json.loads(line) if line else None

    st, resp = rpc(1, "initialize", {"protocolVersion": "2024-11-05", "capabilities": {}, "clientInfo": {"name": "artex-sse", "version": "0.2"}})
    check("initialize over SSE -> event response", st == 202 and resp and resp.get("id") == 1
          and (resp.get("result") or {}).get("protocolVersion") == "2024-11-05", (st, str(resp)[:160]))
    st, _ = rpc(None, "notifications/initialized")
    check("notification over SSE -> 202, no event", st == 202, st)
    st, resp = rpc(2, "tools/list")
    tools = ((resp or {}).get("result") or {}).get("tools") or []
    check("tools/list over SSE -> 8 tools", len(tools) == 8, len(tools))
    st, resp = rpc(3, "tools/call", {"name": "burp_status", "arguments": {}})
    txt = ((resp or {}).get("result") or {}).get("content", [{}])[0].get("text", "")
    check("tools/call over SSE -> burp_status text", "BurpShot 扩展: 已连接" in txt, txt[:100])
    st, resp = rpc(4, "tools/call", {"name": "burp_screenshot", "arguments": {"target": "window"}})
    content = ((resp or {}).get("result") or {}).get("content") or []
    check("burp_screenshot over SSE -> text + image", len(content) == 2 and content[1].get("type") == "image", [c.get("type") for c in content])
    sse.close()


if __name__ == "__main__":
    test_streamable_http()
    test_legacy_sse()
    print("\nRESULT: %d passed, %d failed" % (passed, failed))
    sys.exit(1 if failed else 0)
