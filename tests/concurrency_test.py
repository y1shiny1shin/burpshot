#!/usr/bin/env python3.9
"""Serialization tests: concurrent MCP tool calls must run one at a time and must not
cross-contaminate Burp UI state / screenshots / Repeater responses.

Requires: BurpShot reachable at PORT (default 17707) and tests/local_target.py on 18999.
Usage: python3.9 tests/concurrency_test.py [port]
"""
import base64
import json
import sys
import threading
import urllib.request

PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 17707
BASE = "http://127.0.0.1:%d/mcp" % PORT
passed = 0
failed = 0
nid = 0
nid_lock = threading.Lock()


def check(name, cond, extra=""):
    global passed, failed
    if cond:
        passed += 1
        print("  PASS  %s" % name)
    else:
        failed += 1
        print("  FAIL  %s %s" % (name, str(extra)[:300]))


def rpc(method, params):
    global nid
    with nid_lock:
        nid += 1
        i = nid
    body = json.dumps({"jsonrpc": "2.0", "id": i, "method": method, "params": params}, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(BASE, data=body, headers={
        "Content-Type": "application/json", "Accept": "application/json, text/event-stream",
        "MCP-Protocol-Version": "2025-06-18"})
    return json.loads(urllib.request.urlopen(req, timeout=300).read())


def call(name, args):
    r = rpc("tools/call", {"name": name, "arguments": args})
    res = r.get("result") or {}
    text = "\n".join(c.get("text", "") for c in res.get("content", []) if c.get("type") == "text")
    images = [base64.b64decode(c["data"]) for c in res.get("content", []) if c.get("type") == "image"]
    return res.get("isError", False), text, images


def raw_get(marker):
    return "GET /echo?q=%s HTTP/1.1\r\nHost: 127.0.0.1:18999\r\nConnection: close\r\n\r\n" % marker


def main():
    print("== concurrent tool calls: repeater_send x3 + status + ui + screenshot ==")
    svc = {"host": "127.0.0.1", "port": 18999, "secure": False}
    results = {}
    errors = []
    errors_lock = threading.Lock()

    def job(key, tool, args):
        try:
            results[key] = call(tool, args)
        except Exception as e:  # noqa: BLE001
            with errors_lock:
                errors.append("%s: %r" % (key, e))

    markers = [("A", "PAR_A_MARKER"), ("B", "PAR_B_MARKER"), ("C", "PAR_C_MARKER")]
    threads = []
    for key, marker in markers:
        threads.append(threading.Thread(target=job, args=(key, "burp_repeater_send", {
            "tab": "par" + key, "raw": raw_get(marker), "service": svc})))
    threads.append(threading.Thread(target=job, args=("status", "burp_status", {})))
    threads.append(threading.Thread(target=job, args=("tabs", "burp_ui", {"action": "list_tabs"})))
    threads.append(threading.Thread(target=job, args=("shot", "burp_screenshot", {"target": "window", "label": "par-window"})))
    for t in threads:
        t.start()
    for t in threads:
        t.join()

    check("no transport/thread exceptions", not errors, errors)
    for key, marker in markers:
        err, text, _ = results.get(key, (True, "", []))
        others = [m for k, m in markers if k != key]
        check("tab %s got its own response (%s)" % (key, marker),
              (not err) and marker in text and all(o not in text for o in others), text[:400])
    err, text, _ = results.get("status", (True, "", []))
    check("concurrent burp_status ok", (not err) and "BurpShot 扩展: 已连接" in text, text[:200])
    err, text, _ = results.get("tabs", (True, "", []))
    check("concurrent burp_ui ok", (not err) and "工具标签页" in text, text[:200])
    err, text, imgs = results.get("shot", (True, "", []))
    check("concurrent burp_screenshot ok (valid PNG)", (not err) and len(imgs) == 1 and imgs[0][:8] == b"\x89PNG\r\n\x1a\n", text[:200])

    print("== serialization proof ==")
    err, text, _ = call("burp_status", {})
    check("status reports serialized execution", (not err) and "串行执行: 是" in text, text[:400])
    check("max concurrent ops == 1 across the burst", "历史最大并发 1）" in text, text[:400])

    print("\nRESULT: %d passed, %d failed" % (passed, failed))
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
