#!/usr/bin/env python3.9
"""Tests for burp_browser_screenshot (window mode: headed Chromium + macOS window capture;
page mode: headless CDP) and burp_ui click.

Requires: BurpShot extension reachable at PORT (default 17707) and tests/local_target.py on 18999.
Usage: python3.9 tests/browser_test.py [port]
"""
import base64
import json
import os
import sys
import time
import urllib.parse
import urllib.request

PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 17707
BASE = "http://127.0.0.1:%d/mcp" % PORT
passed = 0
failed = 0
nid = 0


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
    nid += 1
    body = json.dumps({"jsonrpc": "2.0", "id": nid, "method": method, "params": params}, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(BASE, data=body, headers={
        "Content-Type": "application/json", "Accept": "application/json, text/event-stream",
        "MCP-Protocol-Version": "2025-06-18"})
    return json.loads(urllib.request.urlopen(req, timeout=180).read())


def call(name, args):
    r = rpc("tools/call", {"name": name, "arguments": args})
    res = r.get("result") or {}
    text = "\n".join(c.get("text", "") for c in res.get("content", []) if c.get("type") == "text")
    images = [base64.b64decode(c["data"]) for c in res.get("content", []) if c.get("type") == "image"]
    return res.get("isError", False), text, images


def saved_path(text):
    for line in text.splitlines():
        if line.startswith("已保存截图: ") or line.startswith("已保存浏览器截图: "):
            return line.split(": ", 1)[1].strip()
    return None


def main():
    print("== burp_browser_screenshot: window mode (default) ==")
    err, text, imgs = call("burp_browser_screenshot", {"url": "http://127.0.0.1:18999/echo?q=window-mode-check", "label": "browser-window"})
    if err:
        # Screen Recording permission not granted to the Burp host app on this run: the window
        # path must stop early with actionable guidance (not a crash, not a silent page-only shot).
        check("window mode without permission -> guidance (屏幕录制)", "屏幕录制" in text and "mode" in text and len(imgs) == 0, text[:300])
        print("  NOTE  window-mode capture itself needs Screen Recording permission for the Burp app;")
        print("        grant it in 系统设置 → 隐私与安全性 → 录屏与系统录音, restart Burp, then rerun this test.")
    else:
        check("window mode -> image + window framing text", len(imgs) == 1 and "window（" in text and "地址栏" in text and "页面标题: BurpShot Demo Shop" in text, text[:300])
        check("window-mode image is a PNG", len(imgs) == 1 and imgs[0][:8] == b"\x89PNG\r\n\x1a\n" and len(imgs[0]) > 20000, len(imgs[0]) if imgs else 0)
        check("window-mode saved to disk", bool(saved_path(text)) and os.path.isfile(saved_path(text)), saved_path(text))

    print("== burp_browser_screenshot: page mode (headless CDP) ==")
    err, text, imgs = call("burp_browser_screenshot", {"mode": "page", "url": "http://127.0.0.1:18999/echo?q=browser-test-plain", "label": "browser-plain"})
    check("plain page -> ok with text + image", (not err) and len(imgs) == 1 and "页面标题: BurpShot Demo Shop" in text and "page（" in text, text[:200])
    check("image is PNG", len(imgs) == 1 and imgs[0][:8] == b"\x89PNG\r\n\x1a\n" and len(imgs[0]) > 5000, len(imgs[0]) if imgs else 0)
    p = saved_path(text)
    check("saved to disk", bool(p) and os.path.isfile(p), p)
    check("via Burp proxy or direct noted", "经 Burp 代理" in text or "直连目标" in text, text[:300])

    # alert() proof: JS must really execute; dialog event reported and auto-accepted
    q = urllib.parse.quote("<script>alert('xss-proof')</script>")
    err, text, imgs = call("burp_browser_screenshot", {"mode": "page", "url": "http://127.0.0.1:18999/echo?q=" + q, "label": "xss-alert"})
    check("alert payload -> dialog reported", (not err) and '页面弹窗: alert("xss-proof")' in text, text[:400])

    # visible-DOM proof: payload rewrites the body; screenshot must differ from the plain one
    q = urllib.parse.quote("<script>document.body.innerHTML='<h1>XSS EXECUTED</h1>'</script>")
    err, text, imgs = call("burp_browser_screenshot", {"mode": "page", "url": "http://127.0.0.1:18999/echo?q=" + q, "label": "xss-dom"})
    check("DOM payload -> ok", (not err) and len(imgs) == 1, text[:200])
    _, _, imgs_plain = call("burp_browser_screenshot", {"mode": "page", "url": "http://127.0.0.1:18999/echo?q=other-content", "return_image": True})
    check("DOM-changed screenshot differs from a normal page", len(imgs) == 1 and len(imgs_plain) == 1 and imgs[0] != imgs_plain[0])

    # size / dsf / full_page / headers
    err, text, imgs = call("burp_browser_screenshot", {"mode": "page", "url": "http://127.0.0.1:18999/echo?q=size-check", "width": 900, "height": 500,
                                                        "device_scale_factor": 2, "max_width": 1200, "full_page": True, "headers": {"X-BurpShot-Test": "1"}})
    check("custom viewport/dsf/full_page/headers -> ok", (not err) and len(imgs) == 1 and "1200x" in text, text[:300])

    err, text, _ = call("burp_browser_screenshot", {"mode": "page", "url": "http://127.0.0.1:1/unreachable", "timeout_ms": 4000, "settle_ms": 0})
    check("unreachable URL -> error text (timeout or chromeless error page), not a crash", isinstance(text, str) and len(text) > 0, text[:200])

    err, text, _ = call("burp_browser_screenshot", {"mode": "bogus", "url": "http://127.0.0.1:18999/"})
    check("bad mode -> friendly error", err and "mode" in text, text[:200])

    print("== burp_browser_screenshot: POST / cookies / custom headers ==")
    err, text, imgs = call("burp_browser_screenshot", {
        "mode": "page", "url": "http://127.0.0.1:18999/post-echo",
        "method": "POST", "body": "user=alice&role=admin",
        "headers": {"Content-Type": "application/x-www-form-urlencoded", "X-BurpShot-Post": "yes"},
        "cookies": "session=s3cr3t; theme=dark", "label": "post-cookie"})
    check("POST + body + cookies -> ok with image", (not err) and len(imgs) == 1 and "请求: POST" in text and "body 21 字节" in text, text[:300])
    check("POST final URL is the posted URL", "最终 URL: http://127.0.0.1:18999/post-echo" in text, text[:400])
    last = json.loads(urllib.request.urlopen("http://127.0.0.1:18999/last_post", timeout=5).read())
    hdrs = {k.lower(): v for k, v in (last.get("headers") or {}).items()}
    check("target received POST method + path", last.get("method") == "POST" and last.get("path") == "/post-echo", last)
    check("target received exact POST body", last.get("body") == "user=alice&role=admin", last.get("body"))
    check("custom header sent with POST", hdrs.get("x-burpshot-post") == "yes", hdrs)
    check("Content-Type sent with POST", hdrs.get("content-type", "").startswith("application/x-www-form-urlencoded"), hdrs)
    check("cookies sent with POST", "session=s3cr3t" in hdrs.get("cookie", "") and "theme=dark" in hdrs.get("cookie", ""), hdrs.get("cookie"))

    # JSON object body -> serialized JSON + automatic Content-Type: application/json; cookies as object
    err, text, imgs = call("burp_browser_screenshot", {
        "mode": "page", "url": "http://127.0.0.1:18999/json-echo",
        "method": "POST", "body": {"name": "bob", "n": 2}, "cookies": {"token": "tok-json"}})
    check("JSON object body -> ok", (not err) and len(imgs) == 1, text[:300])
    last = json.loads(urllib.request.urlopen("http://127.0.0.1:18999/last_post", timeout=5).read())
    hdrs = {k.lower(): v for k, v in (last.get("headers") or {}).items()}
    try:
        parsed_body = json.loads(last.get("body") or "")
    except Exception:
        parsed_body = None
    check("JSON body serialized + Content-Type: application/json", parsed_body == {"name": "bob", "n": 2} and hdrs.get("content-type", "").startswith("application/json"), (last.get("body"), hdrs.get("content-type")))
    check("object cookies sent with POST", "token=tok-json" in hdrs.get("cookie", ""), hdrs.get("cookie"))

    # GET with cookies (object) and custom headers still works and actually arrives
    err, text, imgs = call("burp_browser_screenshot", {
        "mode": "page", "url": "http://127.0.0.1:18999/echo?q=cookie-get",
        "cookies": {"sid": "get-cookie-1"}, "headers": {"X-BurpShot-Get": "g1"}})
    check("GET with cookies/headers -> ok", (not err) and len(imgs) == 1 and "请求: GET" in text, text[:300])
    last = json.loads(urllib.request.urlopen("http://127.0.0.1:18999/last_post", timeout=5).read())
    hdrs = {k.lower(): v for k, v in (last.get("headers") or {}).items()}
    check("GET cookie sent", last.get("method") == "GET" and last.get("path") == "/echo" and "sid=get-cookie-1" in hdrs.get("cookie", ""), (last.get("method"), last.get("path"), hdrs.get("cookie")))
    check("GET custom header sent", hdrs.get("x-burpshot-get") == "g1", hdrs)

    # cookies as list of "name=value"
    err, text, imgs = call("burp_browser_screenshot", {
        "mode": "page", "url": "http://127.0.0.1:18999/post-echo",
        "method": "POST", "body": "x=1", "cookies": ["a=1", "b=2"]})
    last = json.loads(urllib.request.urlopen("http://127.0.0.1:18999/last_post", timeout=5).read())
    hdrs = {k.lower(): v for k, v in (last.get("headers") or {}).items()}
    check("cookies list form sent", (not err) and "a=1" in hdrs.get("cookie", "") and "b=2" in hdrs.get("cookie", ""), hdrs.get("cookie"))

    err, text, _ = call("burp_browser_screenshot", {"mode": "page", "url": "http://127.0.0.1:18999/echo", "method": "GET", "body": "x=1"})
    check("GET + body -> friendly error", err and "body" in text, text[:200])
    err, text, _ = call("burp_browser_screenshot", {"mode": "page", "url": "http://127.0.0.1:18999/echo", "method": "TRACE"})
    check("unsupported method -> friendly error", err and "method" in text, text[:200])

    print("== burp_ui click ==")
    raw = "GET /echo?q=click-test HTTP/1.1\r\nHost: 127.0.0.1:18999\r\nConnection: close\r\n\r\n"
    err, text, _ = call("burp_repeater_send", {"tab": "click-test", "raw": raw, "service": {"host": "127.0.0.1", "port": 18999, "secure": False}})
    check("repeater tab prepared", (not err) and "HTTP/1.1 200 OK" in text, text[:200])
    err, text, _ = call("burp_ui", {"action": "click", "query": "页面渲染"})
    check("click tab by query (页面渲染)", (not err) and "tab:页面渲染" in text, text[:200])
    err, text, _ = call("burp_ui", {"action": "click", "tip": "Open pre-configured browser"})
    check("click control by tooltip", (not err) and "已点击: button" in text, text[:200])
    err, text, _ = call("burp_ui", {"action": "click", "query": "no-such-control-xyz"})
    check("unknown control -> friendly error", err and "No visible control" in text, text[:200])

    print("\nRESULT: %d passed, %d failed" % (passed, failed))
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
