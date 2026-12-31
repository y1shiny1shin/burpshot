#!/usr/bin/env python3.9
"""Tiny local HTTP target used to test BurpShot end-to-end (reflects query/body like a vuln app)."""
import json
import sys
from html import escape
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 18999

# Last non-/last_post request seen by the target (method/path/body/headers), for POST/cookie tests.
LAST_REQUEST = {}


def _record(handler, method, path, body=""):
    LAST_REQUEST.clear()
    LAST_REQUEST.update({
        "method": method,
        "path": path,
        "body": body,
        "headers": {k: v for k, v in handler.headers.items()},
    })


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "BurpShotTestTarget/1.0"
    sys_version = ""

    def log_message(self, fmt, *args):
        sys.stderr.write("[target] " + fmt % args + "\n")

    def _send(self, status, body, ctype="text/html; charset=utf-8"):
        data = body.encode("utf-8", "replace") if isinstance(body, str) else body
        self.send_response(status)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("X-Target", "burpshot-test")
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        u = urlparse(self.path)
        if u.path == "/last_post":
            self._send(200, json.dumps(LAST_REQUEST, ensure_ascii=False), "application/json; charset=utf-8")
            return
        if u.path != "/favicon.ico":
            _record(self, "GET", u.path)
        qs = parse_qs(u.query, keep_blank_values=True)
        if u.path == "/echo":
            q = qs.get("q", [""])[0]
            if self.headers.get("Accept", "").startswith("application/json"):
                self._send(200, json.dumps({"path": u.path, "query": {k: v for k, v in qs.items()}, "q": q}, ensure_ascii=False),
                           "application/json; charset=utf-8")
                return
            html = (
                "<!doctype html><html><head><meta charset='utf-8'><title>BurpShot Demo Shop</title>"
                "<style>body{font-family:-apple-system,Helvetica,sans-serif;margin:40px;color:#222}"
                "h1{font-size:22px}code{background:#f2f2f2;padding:2px 5px;border-radius:4px}</style></head><body>"
                "<h1>BurpShot Demo Shop — Search</h1>"
                "<p>搜索关键词: <code>" + q + "</code></p>"
                "<p>You searched for: " + escape(q) + "</p>"
                "</body></html>"
            )
            self._send(200, html)
        elif u.path == "/long":
            # long text response for editor-scroll tests:
            #   /long?lines=240&marker=KEYWORD&at=20,120,200  (1-based lines containing the marker)
            lines = int(qs.get("lines", ["200"])[0])
            marker = qs.get("marker", ["SECRET_MARKER"])[0]
            at = set()
            for x in qs.get("at", ["150"])[0].split(","):
                x = x.strip()
                if x:
                    try:
                        at.add(int(x))
                    except ValueError:
                        pass
            out = []
            for i in range(1, lines + 1):
                if i in at:
                    out.append("line %04d: %s  <-- KEY CONTENT AT LINE %d" % (i, marker, i))
                else:
                    out.append("line %04d: filler response data %s" % (i, "x" * 40))
            self._send(200, "\n".join(out) + "\n", "text/plain; charset=utf-8")
        elif u.path == "/longline":
            # single very long line for horizontal-scroll tests:
            #   /longline?pad=4000&marker=H_MARK_END  -> "A"*pad + marker + "B"*pad
            pad = int(qs.get("pad", ["4000"])[0])
            marker = qs.get("marker", ["H_MARK_END"])[0]
            self._send(200, "A" * pad + marker + "B" * pad + "\n", "text/plain; charset=utf-8")
        elif u.path == "/health":
            self._send(200, "ok", "text/plain; charset=utf-8")
        else:
            self._send(404, "not found", "text/plain; charset=utf-8")

    def do_POST(self):
        u = urlparse(self.path)
        n = int(self.headers.get("Content-Length", "0") or 0)
        body = self.rfile.read(n).decode("utf-8", "replace") if n else ""
        _record(self, "POST", u.path, body)
        data = json.dumps({"path": u.path, "body": body, "method": "POST"}, ensure_ascii=False)
        self._send(200, data, "application/json; charset=utf-8")


if __name__ == "__main__":
    ThreadingHTTPServer.allow_reuse_address = True
    srv = ThreadingHTTPServer(("127.0.0.1", PORT), Handler)
    print("listening on http://127.0.0.1:%d" % PORT, flush=True)
    srv.serve_forever()
