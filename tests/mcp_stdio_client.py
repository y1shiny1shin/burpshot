#!/usr/bin/env python3.9
"""Minimal MCP stdio client for smoke-testing mcp_server/server.py against a Burp instance."""
import base64
import json
import re
import os
import subprocess
import sys
import threading
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SERVER = ROOT / "mcp_server" / "server.py"


class Client:
    def __init__(self, env=None):
        e = dict(os.environ)
        if env:
            e.update(env)
        self.p = subprocess.Popen([sys.executable, str(SERVER)], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                  stderr=subprocess.PIPE, env=e)
        self.next_id = 1
        self.err_lines = []
        threading.Thread(target=self._drain_err, daemon=True).start()

    def _drain_err(self):
        for line in self.p.stderr:
            self.err_lines.append(line.decode("utf-8", "replace"))

    def send(self, msg):
        self.p.stdin.write((json.dumps(msg, ensure_ascii=False) + "\n").encode("utf-8"))
        self.p.stdin.flush()

    def request(self, method, params=None, timeout=120):
        msg_id = self.next_id
        self.next_id += 1
        self.send({"jsonrpc": "2.0", "id": msg_id, "method": method, "params": params or {}})
        deadline = time.time() + timeout
        while time.time() < deadline:
            line = self.p.stdout.readline()
            if not line:
                raise RuntimeError("server closed stdout. stderr=%s" % "".join(self.err_lines[-20:]))
            msg = json.loads(line.decode("utf-8"))
            if msg.get("id") == msg_id:
                return msg
        raise TimeoutError(method)

    def notify(self, method, params=None):
        self.send({"jsonrpc": "2.0", "method": method, "params": params or {}})

    def call(self, name, args=None, timeout=120):
        return self.request("tools/call", {"name": name, "arguments": args or {}}, timeout=timeout)

    def close(self):
        try:
            self.p.stdin.close()
        except Exception:
            pass
        try:
            self.p.wait(timeout=5)
        except Exception:
            self.p.kill()


def show_result(resp, img_path=None, max_text=1200):
    if "error" in resp:
        print("RPC ERROR:", resp["error"])
        return
    r = resp["result"]
    print("isError:", r.get("isError"))
    for item in r.get("content", []):
        if item.get("type") == "text":
            t = item.get("text", "")
            print("[text]", (t[:max_text] + ("…" if len(t) > max_text else "")))
        elif item.get("type") == "image":
            data = base64.b64decode(item["data"])
            if img_path:
                Path(img_path).write_bytes(data)
            print("[image] mime=%s bytes=%d %s" % (item.get("mimeType"), len(data), ("-> " + img_path) if img_path else ""))
        else:
            print("[?]", item.get("type"))


def main():
    env = {}
    if len(sys.argv) > 1:
        env["BURPSHOT_PORT"] = sys.argv[1]
    c = Client(env)
    try:
        init = c.request("initialize", {"protocolVersion": "2025-06-18", "capabilities": {},
                                        "clientInfo": {"name": "burpshot-smoke", "version": "0"}})
        print("== initialize ==")
        print(json.dumps(init["result"], ensure_ascii=False)[:400])
        c.notify("notifications/initialized")
        tools = c.request("tools/list")
        print("== tools/list ==", [t["name"] for t in tools["result"]["tools"]])
        print("== ping ==", c.request("ping")["result"])

        print("== burp_status ==")
        show_result(c.call("burp_status"))

        print("== burp_send_http ==")
        show_result(c.call("burp_send_http", {
            "url": "http://127.0.0.1:18999/echo?q=probe-123",
            "headers": {"Accept": "application/json"},
        }), max_text=700)

        print("== burp_repeater_send (+screenshot) ==")
        show_result(c.call("burp_repeater_send", {
            "tab": "sqli-proof-1",
            "url": "http://127.0.0.1:18999/echo?q=%27%20OR%201%3D1--",
            "method": "GET",
            "headers": {"Accept": "text/html"},
            "screenshot": True,
            "screenshot_target": "window",
        }), img_path="/tmp/mcp_repeater_window.png")

        print("== burp_screenshot (repeater_tab) ==")
        show_result(c.call("burp_screenshot", {"target": "repeater_tab", "repeater_tab": "sqli-proof-1"}), img_path="/tmp/mcp_repeater_tab.png")

        print("== burp_ui list_tabs ==")
        show_result(c.call("burp_ui", {"action": "list_tabs"}))

        print("== burp_ui list_repeater_tabs ==")
        show_result(c.call("burp_ui", {"action": "list_repeater_tabs"}))

        print("== burp_http_history list ==")
        hres = c.call("burp_http_history", {"action": "list", "limit": 5})
        show_result(hres)

        print("== burp_http_history select + screenshot ==")
        # pick the first listed (newest) item's index dynamically; remember the smoke test
        # generates proxied traffic itself when run via run_smoke.sh? (it may be empty -> expect an error)
        htext = "\n".join(it.get("text", "") for it in hres.get("result", {}).get("content", []) if it.get("type") == "text")
        # skip favicon.ico rows: Burp's HTTP history view filter hides them, so they are not selectable
        m = None
        for line in htext.splitlines():
            mm = re.search(r"index=(\d+)", line)
            if mm and "favicon.ico" not in line:
                m = mm
                break
        if m:
            show_result(c.call("burp_http_history", {"action": "select", "index": int(m.group(1))}))
        else:
            print("  (no history items available to select; skipping select)")
        show_result(c.call("burp_screenshot", {"target": "window"}), img_path="/tmp/mcp_history_window.png")
    finally:
        c.close()
        if c.err_lines:
            print("== server stderr ==")
            print("".join(c.err_lines)[-2000:])


if __name__ == "__main__":
    main()
