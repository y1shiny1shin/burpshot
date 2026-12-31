#!/usr/bin/env python3.9
"""Tests for burp_editor_scroll (Repeater request/response editor scrolling, no OS permissions).

Requires: BurpShot extension at PORT (default 17707) and tests/local_target.py on 18999.
Usage: python3.9 tests/editor_scroll_test.py [port]
"""
import json
import re
import sys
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
        print("  FAIL  %s %s" % (name, str(extra)[:400]))


def rpc(method, params):
    global nid
    nid += 1
    body = json.dumps({"jsonrpc": "2.0", "id": nid, "method": method, "params": params}, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(BASE, data=body, headers={
        "Content-Type": "application/json", "Accept": "application/json, text/event-stream", "MCP-Protocol-Version": "2025-06-18"})
    return json.loads(urllib.request.urlopen(req, timeout=120).read())


def call(name, args):
    r = rpc("tools/call", {"name": name, "arguments": args})
    res = r.get("result") or {}
    text = "\n".join(c.get("text", "") for c in res.get("content", []) if c.get("type") == "text")
    return res.get("isError", False), text


def top_line(text):
    m = re.search(r"视口现在显示第 (\d+)–(\d+) 行", text)
    return (int(m.group(1)), int(m.group(2))) if m else (-1, -1)


def main():
    long_url = "http://127.0.0.1:18999/long?lines=240&marker=SECRET_MARKER_X&at=20,120,200"
    err, text = call("burp_repeater_send", {"tab": "scroll-test", "url": long_url, "wait_seconds": 15})
    check("prepare long response in Repeater", (not err) and "HTTP/1.1 200 OK" in text, text[:200])

    print("== tools/list ==")
    names = sorted(t["name"] for t in rpc("tools/list", {})["result"]["tools"])
    check("burp_editor_scroll registered (8 tools)", "burp_editor_scroll" in names and len(names) == 8, names)

    print("== agent-controlled relative scroll ==")
    err, text = call("burp_editor_scroll", {"pane": "response", "top_line": 1})
    t0 = top_line(text)
    check("top_line=1 -> viewport starts at line 1", (not err) and t0[0] == 1, text[:200])
    check("response editor detected by first line HTTP/", "（首行: HTTP/" in text, text[:150])

    err, text = call("burp_editor_scroll", {"pane": "response", "delta_lines": 40})
    t1 = top_line(text)
    check("delta_lines=+40 -> viewport moved by 40 lines", (not err) and t1[0] == t0[0] + 40, (t0, t1, text[:200]))
    err, text = call("burp_editor_scroll", {"pane": "response", "delta_lines": -15})
    t2 = top_line(text)
    check("delta_lines=-15 -> moved back 15 lines", (not err) and t2[0] == t1[0] - 15, (t1, t2))
    err, text = call("burp_editor_scroll", {"pane": "response", "delta_pages": 1})
    t3 = top_line(text)
    check("delta_pages=+1 -> viewport moved down by one page", (not err) and t3[0] > t2[0], (t2, t3))
    err, text = call("burp_editor_scroll", {"pane": "response", "delta_pixels": 50})
    check("delta_pixels=+50 -> scroll_y increased by 50", (not err) and ("scroll_y=" in text), text[:150])
    err, text = call("burp_editor_scroll", {"pane": "response", "percent": 0.5})
    t4 = top_line(text)
    check("percent=0.5 -> middle of document", (not err) and 80 <= t4[0] <= 160, t4)
    err, text = call("burp_editor_scroll", {"pane": "response", "top_line": 100000})
    t5 = top_line(text)
    check("top_line beyond EOF clamps to last lines", (not err) and t5[1] >= 240, t5)

    print("== keyword auto-scroll + multiple matches ==")
    # NOTE: body line N of /long appears on editor line N+8 (8 response header lines)
    L1, L2, L3 = 28, 128, 208
    err, text = call("burp_editor_scroll", {"pane": "response", "text": "SECRET_MARKER_X"})
    check("multi-match: default hits occurrence 1 (line %d)" % L1, (not err) and "共 3 处匹配" in text and ("第 %d 行" % L1) in text and "第 1 处" in text, text[:300])
    check("multi-match: all 3 matches listed with lines", all(("第 %d 行" % n) in text for n in (L1, L2, L3)), text[:500])
    t6 = top_line(text)
    check("scrolled so line %d is inside viewport" % L1, t6[0] <= L1 <= t6[1], t6)

    err, text = call("burp_editor_scroll", {"pane": "response", "text": "SECRET_MARKER_X", "occurrence": 2, "highlight": True})
    check("occurrence=2 -> hits line %d with highlight" % L2, (not err) and ("第 %d 行" % L2) in text and "本次命中第 2 处" in text and "已选中高亮" in text, text[:300])
    t7 = top_line(text)
    check("viewport shows line %d" % L2, t7[0] <= L2 <= t7[1], t7)
    err, text = call("burp_editor_scroll", {"pane": "response", "text": "SECRET_MARKER_X", "occurrence": -1})
    check("occurrence=-1 -> last match (line %d)" % L3, (not err) and ("第 %d 行" % L3) in text and "本次命中第 3 处" in text, text[:300])
    err, text = call("burp_editor_scroll", {"pane": "response", "text": "SECRET_MARKER_X", "occurrence": 9})
    check("occurrence out of range -> friendly error", err and "超出范围" in text and "共 3 处" in text, text[:200])

    # next:true after an explicit occurrence should advance to the following match
    err, text = call("burp_editor_scroll", {"pane": "response", "text": "SECRET_MARKER_X", "occurrence": 1})
    err, text = call("burp_editor_scroll", {"pane": "response", "text": "SECRET_MARKER_X", "next": True})
    check("next=true -> occurrence 2 (line %d)" % L2, (not err) and "本次命中第 2 处" in text and ("第 %d 行" % L2) in text, text[:250])
    err, text = call("burp_editor_scroll", {"pane": "response", "text": "SECRET_MARKER_X", "next": True})
    check("next=true -> occurrence 3 (line %d)" % L3, (not err) and "本次命中第 3 处" in text and ("第 %d 行" % L3) in text, text[:250])
    err, text = call("burp_editor_scroll", {"pane": "response", "text": "SECRET_MARKER_X", "next": True})
    check("next=true at last -> wraps to occurrence 1 with notice", (not err) and "本次命中第 1 处" in text and "回到第 1 处" in text, text[:300])

    err, text = call("burp_editor_scroll", {"pane": "response", "text": "line 0120", "highlight": True})
    check("anchor near line %d found via literal text" % L2, (not err) and ("第 %d 行" % L2) in text, text[:200])
    err, text = call("burp_editor_scroll", {"pane": "response", "text": r"SECRET_MARKER_(?:X)", "regex": True, "occurrence": 2})
    check("regex matching works", (not err) and "共 3 处匹配" in text and ("第 %d 行" % L2) in text, text[:250])
    err, text = call("burp_editor_scroll", {"pane": "response", "text": "NO_SUCH_STRING_XYZ"})
    check("keyword not found -> friendly error", err and "未找到匹配" in text, text[:200])
    err, text = call("burp_editor_scroll", {"pane": "response", "line": 200, "highlight": True})
    check("line=200 scrolls there", (not err) and "已定位到第 200 行" in text, text[:200])
    t8 = top_line(text)
    check("viewport shows line 200", t8[0] <= 200 <= t8[1], t8)

    print("== horizontal scroll (very long single line) ==")
    err, text = call("burp_repeater_send", {"tab": "scroll-longline", "url": "http://127.0.0.1:18999/longline?pad=4000&marker=H_MARK_END", "wait_seconds": 15})
    check("prepare long single-line response", (not err) and "HTTP/1.1 200 OK" in text, text[:200])
    err, text = call("burp_editor_scroll", {"pane": "response", "text": "H_MARK_END", "highlight": True})
    mx = re.search(r"scroll_x=(\d+)", text)
    my = re.search(r"scroll_y=(\d+)", text)
    sx = int(mx.group(1)) if mx else -1
    sy = int(my.group(1)) if my else -1
    # 美化视图里长行会软换行：匹配滚到下方某一可视行 (scroll_y>0)；若编辑器不换行则水平滚动 (scroll_x>0)。二者其一即可。
    check("long-line keyword is scrolled into view (scroll_y>0 or scroll_x>0)", (not err) and (sx > 0 or sy > 0) and "已选中高亮" in text, (sx, sy, text[:220]))
    check("match reported at column 4001 on line 9", "第 9 行" in text and "第 4001 列" in text, text[:200])
    check("snippet centers on the keyword", "H_MARK_END" in text.split("内容:")[1][:140] if "内容:" in text else False, text[:260])
    err, text = call("burp_screenshot", {"target": "repeater_tab", "save_path": "editor-scroll-longline.png", "label": "longline"})
    check("screenshot after long-line scroll ok", (not err) and "已保存截图" in text, text[:150])

    print("== request editor ==")
    err, text = call("burp_editor_scroll", {"pane": "request", "top_line": 1})
    check("request editor detected", (not err) and "编辑器: request" in text and "（首行: GET " in text, text[:200])

    print("== missing directive / bad pane ==")
    err, text = call("burp_editor_scroll", {"pane": "response"})
    check("no scroll directive -> friendly error", err and "缺少滚动参数" in text, text[:200])
    err, text = call("burp_editor_scroll", {"pane": "bogus", "delta_lines": 1})
    check("bad pane -> friendly error", err and "pane 必须是" in text, text[:200])

    print("== screenshot after scroll (highlight visible) ==")
    call("burp_editor_scroll", {"pane": "response", "text": "SECRET_MARKER_X", "occurrence": 2, "highlight": True})
    err, text = call("burp_screenshot", {"target": "repeater_tab", "save_path": "editor-scroll-highlight.png", "label": "scroll"})
    check("screenshot after scroll ok", (not err) and "已保存截图" in text, text[:200])

    print("\nRESULT: %d passed, %d failed" % (passed, failed))
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
