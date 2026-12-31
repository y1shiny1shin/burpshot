package burpshot;

import burp.api.montoya.MontoyaApi;
import burp.api.montoya.core.ByteArray;
import burp.api.montoya.http.HttpService;
import burp.api.montoya.http.message.HttpHeader;
import burp.api.montoya.http.message.HttpRequestResponse;
import burp.api.montoya.http.message.requests.HttpRequest;
import burp.api.montoya.http.message.responses.HttpResponse;
import burp.api.montoya.proxy.ProxyHttpRequestResponse;

import java.nio.charset.StandardCharsets;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Core operations + HTTP routing for the BurpShot bridge (loopback only, guarded in MiniHttpServer).
 *
 * Routes:
 *   - MCP protocol (served directly by this extension, so no sidecar process is required):
 *       POST /mcp                     Streamable HTTP (MCP 2025-06-18)
 *       GET  /sse + POST /messages    legacy HTTP+SSE transport (MCP 2024-11-05)
 *   - REST helpers (used for debugging / the optional stdio bridge / BurpShot tab hints):
 *       /status /ui/* /http/send /repeater/send /screenshot /history* /ping
 */
public final class BurpShotApi implements MiniHttpServer.Handler {
    public static final String VERSION = "0.6.0";
    private static final String[] SUPPORTED_PROTOCOLS = {"2025-06-18", "2025-03-26", "2024-11-05"};

    /**
     * Global operations lock: every Burp-touching operation (all MCP tools + REST helpers) runs
     * strictly one at a time. Burp's UI state (selected tool / Repeater tab / editor scroll /
     * HTTP history row) and the browser windows are shared mutable resources — if two calls ran
     * in parallel they would steal focus from each other and screenshots could show the wrong
     * request/tab ("串图"). Fair lock so waiting calls run in arrival order.
     */
    public static final java.util.concurrent.locks.ReentrantLock OPS_LOCK =
            new java.util.concurrent.locks.ReentrantLock(true);
    private static final java.util.concurrent.atomic.AtomicInteger OPS_ACTIVE =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger OPS_MAX_CONCURRENT =
            new java.util.concurrent.atomic.AtomicInteger();

    /** Acquires the global ops lock (must be paired with {@link #unlockOps()} in finally). */
    public static void lockOps() {
        OPS_LOCK.lock();
        // Reentrant holds (e.g. /mcp request -> tools/call) count as the same operation.
        if (OPS_LOCK.getHoldCount() == 1) {
            int cur = OPS_ACTIVE.incrementAndGet();
            OPS_MAX_CONCURRENT.accumulateAndGet(cur, Math::max);
        }
    }

    public static void unlockOps() {
        if (OPS_LOCK.getHoldCount() == 1) {
            OPS_ACTIVE.decrementAndGet();
        }
        OPS_LOCK.unlock();
    }

    public static final String INSTRUCTIONS =
            "BurpShot 让你像人一样操作 Burp Suite 并留下真实证明截图："
                    + "1) 用 burp_send_http 探测接口/确认 payload；"
                    + "2) 用 burp_repeater_send 把最终请求发到命名 Repeater 标签页（会真实点击 Burp 的『发送』按钮并等待响应显示）；"
                    + "3) 用 burp_screenshot 截图（可截图整个 Burp 窗口 / 当前工具面板 / 单个 Repeater 标签页；"
                    + "Burp 窗口在后台、被遮挡或最小化时也能截到真实界面，返回的图片可直接查看，同时保存为 PNG 文件）。"
                    + "历史流量用 burp_http_history 查询，action=select 可把某条记录在『HTTP历史记录』中选中后再截图。";

    private final MontoyaApi api;
    private final SwingOps swing;
    private final McpTools mcpTools;
    private final McpHttpTransport mcpHttp;
    private volatile int port;
    private final long startedAt = System.currentTimeMillis();

    public BurpShotApi(MontoyaApi api, SwingOps swing, int port) {
        this.api = api;
        this.swing = swing;
        this.port = port;
        this.mcpTools = new McpTools(api, swing, this);
        this.mcpHttp = new McpHttpTransport(this::mcpHandle);
    }

    public void setPort(int port) { this.port = port; }

    @Override
    public MiniHttpServer.Response handle(MiniHttpServer.Request req) throws Exception {
        String p = req.path;
        // MCP protocol endpoints serialize at the tool-call level (McpTools.call via lockOps);
        // /sse is a long-lived streaming connection and must never hold the ops lock.
        if ("/mcp".equals(p) || "/".equals(p) || "/sse".equals(p) || "/messages".equals(p) || "/ping".equals(p)) {
            return route(req, p);
        }
        lockOps();
        try {
            return route(req, p);
        } finally {
            unlockOps();
        }
    }

    private MiniHttpServer.Response route(MiniHttpServer.Request req, String p) throws Exception {
        switch (p) {
            // ---- MCP protocol endpoints ------------------------------------------------
            case "/mcp":
            case "/":
                if ("POST".equals(req.method)) return mcpHttp.handleStreamable(req);
                if ("DELETE".equals(req.method)) return MiniHttpServer.Response.ok(Json.obj("ok", true));
                if ("GET".equals(req.method) && "/".equals(p)) {
                    return MiniHttpServer.Response.ok(Json.obj(
                            "name", "BurpShot", "version", VERSION,
                            "mcp_streamable_http", "/mcp", "mcp_legacy_sse", "/sse",
                            "status", "/status"));
                }
                return McpHttpTransport.methodNotAllowed("POST, DELETE");
            case "/sse":
                if ("GET".equals(req.method)) return mcpHttp.openSse(req);
                return McpHttpTransport.methodNotAllowed("GET");
            case "/messages":
                if ("POST".equals(req.method)) return mcpHttp.postLegacy(req);
                return McpHttpTransport.methodNotAllowed("POST");

            // ---- REST helpers (all serialized by handle()) ------------------------------
            case "/ping": return MiniHttpServer.Response.ok(Json.obj("ok", true, "pong", true));
            case "/status": return MiniHttpServer.Response.ok(doStatus());
            case "/ui/tabs": return MiniHttpServer.Response.ok(swing.toolTabsInfo());
            case "/ui/select": return MiniHttpServer.Response.ok(doSelectTool(Json.str(req.jsonBody(), "tool", null)));
            case "/ui/repeater/tabs": return MiniHttpServer.Response.ok(swing.repeaterTabsInfo());
            case "/ui/repeater/select": return MiniHttpServer.Response.ok(doSelectRepeaterTab(Json.str(req.jsonBody(), "tab", null)));
            case "/ui/proxy/subtab": return MiniHttpServer.Response.ok(doProxySubTab(Json.str(req.jsonBody(), "tab", "http history")));
            case "/ui/tree": return MiniHttpServer.Response.ok(Json.obj("ok", true, "tree",
                    doToolTree(req.query.get("scope"), parseInt(req.query.get("depth"), 12), parseInt(req.query.get("max"), 3000), req.query.get("filter"))));
            case "/ui/windows": return MiniHttpServer.Response.ok(Json.obj("ok", true, "windows", swing.windows()));
            case "/ui/click": {
                Map<String, Object> b = req.jsonBody();
                String clicked = swing.clickControl(Json.str(b, "query", null), Json.str(b, "tip", null));
                return MiniHttpServer.Response.ok(Json.obj("ok", true, "clicked", clicked));
            }
            case "/debug/history_table": return MiniHttpServer.Response.ok(swing.historyTableDump(parseInt(req.query.get("rows"), 5)));
            case "/debug/project_options": return MiniHttpServer.Response.ok(Json.obj("ok", true, "json", api.burpSuite().exportProjectOptionsAsJson()));
            case "/debug/macwindows": {
                long qpid = (long) Json.num(Json.obj("p", req.query.get("pid") == null ? "" : req.query.get("pid")), "p", ProcessHandle.current().pid());
                List<Object> wins = new ArrayList<>();
                for (MacWindows.Win w : MacWindows.listWindowsForPid(qpid)) {
                    if (w.w < 60 || w.h < 40) continue;
                    wins.add(Json.obj("id", w.id, "layer", w.layer, "onscreen", w.onscreen, "x", w.x, "y", w.y, "w", w.w, "h", w.h));
                }
                return MiniHttpServer.Response.ok(Json.obj("ok", true, "available", MacWindows.available(), "preflight", MacWindows.preflight(), "pid", qpid, "windows", wins));
            }
            case "/http/send": {
                Map<String, Object> r = doHttpSend(req.jsonBody());
                if (Json.bool(r, "ok", false)) return MiniHttpServer.Response.ok(r);
                return MiniHttpServer.Response.error(504, Json.str(r, "error", "send failed"));
            }
            case "/repeater/send": return MiniHttpServer.Response.ok(doRepeaterSend(req.jsonBody()));
            case "/screenshot": return screenshot(req.jsonBody());
            case "/history": return MiniHttpServer.Response.ok(doHistory(req.jsonBody()));
            case "/history/get": return MiniHttpServer.Response.ok(doHistoryGet(req.jsonBody()));
            case "/history/select": return MiniHttpServer.Response.ok(doHistorySelect(req.jsonBody()));
            default:
                return MiniHttpServer.Response.error(404, "Unknown endpoint: " + p);
        }
    }

    // ------------------------------------------------------------------ MCP JSON-RPC

    /** Handles one MCP JSON-RPC message; returns the JSON-RPC response object, or null for notifications. */
    public Map<String, Object> mcpHandle(Map<String, Object> msg) {
        if (msg == null) return null;
        String method = Json.str(msg, "method", null);
        if (method == null) return null;
        Object id = msg.get("id");
        if (id == null) return null; // notifications (notifications/initialized, notifications/cancelled, ...)
        Map<String, Object> params = Json.optObj(msg, "params");

        if ("initialize".equals(method)) {
            String requested = params == null ? "" : Json.str(params, "protocolVersion", "");
            String proto = "2025-06-18";
            for (String s : SUPPORTED_PROTOCOLS) if (s.equals(requested)) { proto = s; break; }
            Map<String, Object> result = Json.obj(
                    "protocolVersion", proto,
                    "capabilities", Json.obj("tools", Json.obj("listChanged", false)),
                    "serverInfo", Json.obj("name", "burpshot", "version", VERSION),
                    "instructions", INSTRUCTIONS);
            return Json.obj("jsonrpc", "2.0", "id", id, "result", result);
        }
        if ("ping".equals(method)) {
            return Json.obj("jsonrpc", "2.0", "id", id, "result", Json.obj());
        }
        if ("tools/list".equals(method)) {
            return Json.obj("jsonrpc", "2.0", "id", id, "result", Json.obj("tools", McpTools.toolDefinitions()));
        }
        if ("tools/call".equals(method)) {
            String name = params == null ? null : Json.str(params, "name", null);
            Map<String, Object> args = params == null ? null : Json.optObj(params, "arguments");
            McpTools.ToolResult tr = mcpTools.call(name, args == null ? new LinkedHashMap<>() : args);
            return Json.obj("jsonrpc", "2.0", "id", id, "result", Json.obj("content", tr.content, "isError", tr.isError));
        }
        if ("resources/list".equals(method)) {
            return Json.obj("jsonrpc", "2.0", "id", id, "result", Json.obj("resources", new ArrayList<>()));
        }
        if ("resources/templates/list".equals(method)) {
            return Json.obj("jsonrpc", "2.0", "id", id, "result", Json.obj("resourceTemplates", new ArrayList<>()));
        }
        if ("prompts/list".equals(method)) {
            return Json.obj("jsonrpc", "2.0", "id", id, "result", Json.obj("prompts", new ArrayList<>()));
        }
        if ("logging/setLevel".equals(method)) {
            return Json.obj("jsonrpc", "2.0", "id", id, "result", Json.obj());
        }
        return Json.obj("jsonrpc", "2.0", "id", id, "error", Json.obj("code", -32601, "message", "Method not found: " + method));
    }

    // ------------------------------------------------------------------ status / UI core

    public Map<String, Object> doStatus() throws Exception {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("name", "BurpShot");
        out.put("version", VERSION);
        out.put("pid", ProcessHandle.current().pid());
        out.put("port", port);
        out.put("started_at_ms", startedAt);
        out.put("mcp_http", "http://127.0.0.1:" + port + "/mcp");
        out.put("mcp_sse", "http://127.0.0.1:" + port + "/sse");
        out.put("open_sse_sessions", mcpHttp.openSseSessions());
        out.put("serialized", true);
        out.put("ops_active", OPS_ACTIVE.get());
        out.put("ops_max_concurrent", OPS_MAX_CONCURRENT.get());
        try { out.put("burp_version", String.valueOf(api.burpSuite().version())); } catch (Throwable t) { out.put("burp_version", null); }
        try { out.put("burp_edition", String.valueOf(api.burpSuite().version().edition())); } catch (Throwable t) { out.put("burp_edition", null); }
        try { out.put("frame", swing.frameInfo()); } catch (Exception e) { out.put("frame", Json.obj("error", String.valueOf(e.getMessage()))); }
        try { out.put("tool", swing.currentTool()); } catch (Exception e) { out.put("tool", null); }
        out.put("now_ms", System.currentTimeMillis());
        return out;
    }

    public Map<String, Object> doSelectTool(String tool) throws Exception {
        if (tool == null || tool.trim().isEmpty()) return Json.obj("ok", false, "error", "Missing 'tool'");
        String sel = swing.selectTool(tool);
        return Json.obj("ok", true, "selected_title", sel);
    }

    public Map<String, Object> doSelectRepeaterTab(String tab) throws Exception {
        if (tab == null || tab.trim().isEmpty()) return Json.obj("ok", false, "error", "Missing 'tab'");
        swing.selectTool("repeater");
        String sel = swing.selectRepeaterTab(tab);
        return Json.obj("ok", true, "selected_title", sel);
    }

    public Map<String, Object> doProxySubTab(String tab) throws Exception {
        String q = tab == null || tab.trim().isEmpty() ? "http history" : tab;
        swing.selectTool("proxy");
        String sel = swing.selectProxySubTab(q);
        return Json.obj("ok", true, "selected_title", sel, "tabs", swing.proxyTabTitles());
    }

    public String doToolTree(String scope, int depth, int max, String filter) throws Exception {
        return swing.tree(depth, max, filter, scope);
    }

    // ------------------------------------------------------------------ request building

    public static String toCrlf(String s) {
        s = s.replace("\r\n", "\n").replace('\r', '\n');
        return s.replace("\n", "\r\n");
    }

    private static final class HostPort {
        String host; int port; boolean secure;
    }

    private static HostPort parseHostHeader(String rawHeader, boolean secureDefault) {
        String h = rawHeader.trim();
        HostPort hp = new HostPort();
        hp.secure = secureDefault;
        int defaultPort = secureDefault ? 443 : 80;
        if (h.startsWith("[")) {
            int close = h.indexOf(']');
            if (close < 0) throw new IllegalArgumentException("Bad IPv6 Host header: " + rawHeader);
            hp.host = h.substring(0, close + 1);
            hp.port = defaultPort;
            if (close + 1 < h.length() && h.charAt(close + 1) == ':' && close + 2 < h.length()) {
                hp.port = Integer.parseInt(h.substring(close + 2).trim());
            }
            return hp;
        }
        int firstColon = h.indexOf(':');
        int lastColon = h.lastIndexOf(':');
        if (firstColon >= 0 && firstColon == lastColon) {
            hp.host = h.substring(0, firstColon).trim();
            String ps = h.substring(firstColon + 1).trim();
            if (!ps.isEmpty()) hp.port = Integer.parseInt(ps);
        } else {
            hp.host = h;
            hp.port = defaultPort;
        }
        if (hp.host.isEmpty()) throw new IllegalArgumentException("Bad Host header: " + rawHeader);
        return hp;
    }

    private static String firstHeaderValue(String raw, String headerName) {
        int headerEnd = raw.indexOf("\r\n\r\n");
        String head = headerEnd >= 0 ? raw.substring(0, headerEnd) : raw;
        String[] lines = head.split("\r\n");
        for (int i = 1; i < lines.length; i++) {
            int c = lines[i].indexOf(':');
            if (c > 0 && lines[i].substring(0, c).trim().equalsIgnoreCase(headerName)) {
                return lines[i].substring(c + 1).trim();
            }
        }
        return null;
    }

    static HttpRequest buildHttpRequest(Map<String, Object> p) {
        String raw = Json.str(p, "raw", null);
        if (raw == null || raw.trim().isEmpty()) throw new IllegalArgumentException("Missing 'raw' HTTP request text");
        raw = toCrlf(raw);
        while (raw.startsWith("\r\n")) raw = raw.substring(2);

        HostPort hp;
        Map<String, Object> svcMap = Json.optObj(p, "service");
        if (svcMap != null) {
            hp = new HostPort();
            hp.host = Json.str(svcMap, "host", null);
            if (hp.host == null || hp.host.trim().isEmpty()) throw new IllegalArgumentException("service.host is required");
            hp.secure = Json.bool(svcMap, "secure", false);
            hp.port = (int) Json.num(svcMap, "port", hp.secure ? 443 : 80);
        } else {
            String hostHeader = firstHeaderValue(raw, "host");
            if (hostHeader == null || hostHeader.isEmpty()) {
                throw new IllegalArgumentException("Request has no Host header and no 'service' was provided");
            }
            hp = parseHostHeader(hostHeader, Json.bool(p, "secure", false));
        }
        if (firstHeaderValue(raw, "host") == null) {
            int eol = raw.indexOf("\r\n");
            String reqLine = eol >= 0 ? raw.substring(0, eol) : raw;
            String rest = eol >= 0 ? raw.substring(eol + 2) : "";
            String hostVal = hp.host + (((hp.secure && hp.port != 443) || (!hp.secure && hp.port != 80)) ? ":" + hp.port : "");
            raw = reqLine + "\r\nHost: " + hostVal + "\r\n" + rest;
        }
        HttpService svc = HttpService.httpService(hp.host, hp.port, hp.secure);
        String bodyB64 = Json.str(p, "body_base64", null);
        if (bodyB64 != null && !bodyB64.trim().isEmpty()) {
            byte[] bodyBytes;
            try { bodyBytes = Base64.getDecoder().decode(bodyB64.trim()); }
            catch (IllegalArgumentException e) { throw new IllegalArgumentException("body_base64 is not valid base64"); }
            byte[] headBytes = raw.getBytes(StandardCharsets.UTF_8);
            byte[] all = new byte[headBytes.length + bodyBytes.length];
            System.arraycopy(headBytes, 0, all, 0, headBytes.length);
            System.arraycopy(bodyBytes, 0, all, headBytes.length, bodyBytes.length);
            return HttpRequest.httpRequest(svc, ByteArray.byteArray(all));
        }
        return HttpRequest.httpRequest(svc, raw);
    }

    static String truncate(String s, int maxChars) {
        if (s == null) return null;
        if (s.length() <= maxChars) return s;
        return s.substring(0, maxChars);
    }

    // ------------------------------------------------------------------ http send core

    public Map<String, Object> doHttpSend(Map<String, Object> body) {
        HttpRequest req;
        try {
            req = buildHttpRequest(body);
        } catch (IllegalArgumentException e) {
            throw e;
        }
        int maxText = (int) Json.num(body, "max_text", 300_000);
        long t0 = System.nanoTime();
        HttpRequestResponse rr = api.http().sendRequest(req);
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        if (rr == null || !rr.hasResponse()) {
            return Json.obj("ok", false, "error", "Burp returned no response (request may have failed; check Burp's event log / proxy history)");
        }
        HttpResponse resp = rr.response();
        byte[] rawResp;
        try {
            rawResp = resp.toByteArray().getBytes();
        } catch (Exception e) {
            rawResp = new byte[0];
        }
        String text = new String(rawResp, StandardCharsets.UTF_8);
        boolean truncated = text.length() > maxText;
        List<Object> headers = new ArrayList<>();
        try {
            for (HttpHeader h : resp.headers()) headers.add(h.name() + ": " + h.value());
        } catch (Exception ignored) {}
        String url = null;
        try { url = req.url(); } catch (Exception ignored) {}
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("url", url);
        out.put("status", (int) resp.statusCode());
        out.put("reason", resp.reasonPhrase());
        out.put("http_version", resp.httpVersion());
        out.put("headers", headers);
        int bodyLen = -1;
        try { bodyLen = resp.body() == null ? 0 : resp.body().length(); } catch (Exception ignored) {}
        out.put("body_length", bodyLen);
        out.put("raw_length", rawResp.length);
        out.put("time_ms", ms);
        out.put("truncated", truncated);
        out.put("response_text", truncated ? truncate(text, maxText) : text);
        return out;
    }

    // ------------------------------------------------------------------ repeater send core

    public Map<String, Object> doRepeaterSend(Map<String, Object> body) throws Exception {
        HttpRequest req = buildHttpRequest(body);
        String tab = Json.str(body, "tab", "BurpShot").trim();
        if (tab.isEmpty()) tab = "BurpShot";
        boolean send = Json.bool(body, "send", true);
        boolean replace = Json.bool(body, "replace", true);
        long waitMs = Json.num(body, "wait_ms", 20000);
        if (waitMs < 500) waitMs = 500;
        if (waitMs > 120000) waitMs = 120000;
        int maxText = (int) Json.num(body, "max_text", 200_000);

        boolean replaced = false;
        if (replace) {
            try { replaced = swing.closeRepeaterTabExact(tab); } catch (Exception e) { /* best effort */ }
        }

        api.repeater().sendToRepeater(req, tab);
        Thread.sleep(180);

        // Bring the Repeater tool + our tab to the front so the "Send" button is showing.
        String toolTitle = swing.selectTool("repeater");
        String actualTab;
        try {
            actualTab = swing.selectRepeaterTab(tab);
        } catch (Exception e) {
            // fall back to whatever Repeater tab is currently selected (Burp may have renamed it)
            Map<String, Object> rt = swing.repeaterTabsInfo();
            Object sel = rt.get("selected_title");
            actualTab = sel == null ? tab : String.valueOf(sel);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("tab", actualTab);
        out.put("tool", toolTitle);
        out.put("replaced_existing", replaced);
        if (!send) {
            out.put("sent", false);
            return out;
        }

        long t0 = System.nanoTime();
        String clicked = null;
        String clickError = null;
        long clickDeadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < clickDeadline) {
            try {
                clicked = swing.clickRepeaterSend();
                break;
            } catch (Exception e) {
                clickError = String.valueOf(e.getMessage());
                Thread.sleep(150);
            }
        }
        if (clicked == null) {
            out.put("ok", false);
            out.put("sent", false);
            out.put("error", clickError == null ? "Send button not found" : clickError);
            return out;
        }
        out.put("clicked_button", clicked);

        String respText = null;
        String last = null;
        int stable = 0;
        long deadline = System.currentTimeMillis() + waitMs;
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(140);
            String cur = null;
            try { cur = swing.currentRepeaterResponseText(); } catch (Exception ignored) {}
            if (cur != null) {
                if (last != null && cur.length() == last.length()) {
                    stable++;
                    if (stable >= 2) { respText = cur; break; }
                } else {
                    stable = 0;
                }
                last = cur;
            }
        }
        long elapsed = (System.nanoTime() - t0) / 1_000_000L;
        out.put("elapsed_ms", elapsed);
        out.put("sent", true);
        if (respText == null) {
            out.put("ok", false);
            out.put("timed_out", true);
            out.put("error", "Timed out after " + waitMs + " ms waiting for the Repeater response pane to show a response");
            return out;
        }
        String firstLine = respText;
        int nl = firstLine.indexOf('\n');
        if (nl >= 0) firstLine = firstLine.substring(0, nl);
        firstLine = firstLine.trim();
        out.put("status_line", firstLine);
        out.put("status", parseStatusLine(firstLine));
        out.put("response_length", respText.length());
        boolean truncated = respText.length() > maxText;
        out.put("truncated", truncated);
        out.put("response_text", truncated ? respText.substring(0, maxText) : respText);
        return out;
    }

    private static Integer parseStatusLine(String line) {
        if (line == null) return null;
        String[] parts = line.split(" ");
        if (parts.length >= 2) {
            try { return Integer.parseInt(parts[1].trim()); } catch (Exception ignored) {}
        }
        return null;
    }

    // ------------------------------------------------------------------ screenshot REST core

    private MiniHttpServer.Response screenshot(Map<String, Object> body) throws Exception {
        String target = Json.str(body, "target", "window");
        String tool = Json.str(body, "tool", null);
        String repeaterTab = Json.str(body, "repeater_tab", null);
        double scale = Json.dbl(body, "scale", 2.0);
        int maxWidth = (int) Json.num(body, "max_width", 3200);
        SwingOps.Capture c = swing.capture(target, tool, repeaterTab, scale, maxWidth);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("target", target);
        out.put("label", c.label);
        out.put("width", c.width);
        out.put("height", c.height);
        out.put("logical_width", c.logicalWidth);
        out.put("logical_height", c.logicalHeight);
        out.put("scale", c.scale);
        out.put("bytes", c.png.length);
        out.put("frame_title", c.frameTitle);
        out.put("iconified", c.iconified);
        out.put("frame_showing", c.frameShowing);
        out.put("png_base64", SwingOps.toBase64(c.png));
        return MiniHttpServer.Response.ok(out);
    }

    // ------------------------------------------------------------------ history core

    private static boolean matchesStatus(int status, String spec) {
        if (spec == null) return true;
        spec = spec.trim();
        if (spec.isEmpty()) return true;
        for (String part : spec.split(",")) {
            part = part.trim();
            if (part.isEmpty()) continue;
            try {
                if (part.startsWith(">=")) { if (status >= Integer.parseInt(part.substring(2).trim())) return true; }
                else if (part.startsWith("<=")) { if (status <= Integer.parseInt(part.substring(2).trim())) return true; }
                else if (part.startsWith(">")) { if (status > Integer.parseInt(part.substring(1).trim())) return true; }
                else if (part.startsWith("<")) { if (status < Integer.parseInt(part.substring(1).trim())) return true; }
                else if (part.contains("-")) {
                    int d = part.indexOf('-');
                    int lo = Integer.parseInt(part.substring(0, d).trim());
                    int hi = Integer.parseInt(part.substring(d + 1).trim());
                    if (status >= lo && status <= hi) return true;
                } else if (status == Integer.parseInt(part)) return true;
            } catch (NumberFormatException ignored) {}
        }
        return false;
    }

    public Map<String, Object> doHistory(Map<String, Object> body) throws Exception {
        String urlContains = Json.str(body, "url_contains", "").toLowerCase(Locale.ROOT);
        String method = Json.str(body, "method", "").toUpperCase(Locale.ROOT);
        String statusSpec = Json.str(body, "status", "");
        String mimeContains = Json.str(body, "mime", "").toLowerCase(Locale.ROOT);
        boolean onlyWithResponse = Json.bool(body, "only_with_response", false);
        int limit = (int) Json.num(body, "limit", 20);
        if (limit <= 0 || limit > 200) limit = 20;
        int offset = (int) Json.num(body, "offset", 0);
        if (offset < 0) offset = 0;
        boolean desc = !"asc".equalsIgnoreCase(Json.str(body, "order", "desc"));

        List<ProxyHttpRequestResponse> hist = api.proxy().history();
        int n = hist.size();
        List<Map<String, Object>> items = new ArrayList<>();
        int matched = 0;
        int skipped = 0;
        for (int k = 0; k < n; k++) {
            int i = desc ? (n - 1 - k) : k;
            ProxyHttpRequestResponse it = hist.get(i);
            try {
                if (onlyWithResponse && !it.hasResponse()) continue;
                if (!method.isEmpty()) {
                    String m = it.finalRequest().method();
                    if (m == null || !m.equalsIgnoreCase(method)) continue;
                }
                if (!urlContains.isEmpty()) {
                    String u = it.finalRequest().url();
                    if (u == null || !u.toLowerCase(Locale.ROOT).contains(urlContains)) continue;
                }
                int status = -1;
                boolean hasResp = it.hasResponse();
                if (hasResp) {
                    try { status = it.response().statusCode(); } catch (Exception ignored) {}
                }
                if (!statusSpec.trim().isEmpty()) {
                    if (!hasResp || !matchesStatus(status, statusSpec)) continue;
                }
                if (!mimeContains.isEmpty()) {
                    String mime = null;
                    try { mime = it.mimeType() == null ? null : it.mimeType().toString().toLowerCase(Locale.ROOT); } catch (Exception ignored) {}
                    if (mime == null || !mime.contains(mimeContains)) continue;
                }
                matched++;
                if (skipped < offset) { skipped++; continue; }
                if (items.size() >= limit) continue;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("index", i);
                m.put("id", it.id());
                m.put("method", it.finalRequest().method());
                m.put("url", it.finalRequest().url());
                m.put("host", it.finalRequest().httpService().host());
                m.put("status", hasResp && status >= 0 ? status : null);
                m.put("has_response", hasResp);
                ZonedDateTime t = null;
                try { t = it.time(); } catch (Exception ignored) {}
                m.put("time", t == null ? null : t.toString());
                items.add(m);
            } catch (Exception ignored) {
                // skip malformed item
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("total", n);
        out.put("matched", matched);
        out.put("offset", offset);
        out.put("limit", limit);
        out.put("count", items.size());
        out.put("has_more", matched > offset + items.size());
        out.put("items", items);
        return out;
    }

    public Map<String, Object> doHistoryGet(Map<String, Object> body) throws Exception {
        int index = (int) Json.num(body, "index", -1);
        List<ProxyHttpRequestResponse> hist = api.proxy().history();
        if (index < 0 || index >= hist.size()) {
            return Json.obj("ok", false, "error", "index out of range (history size " + hist.size() + ")");
        }
        ProxyHttpRequestResponse it = hist.get(index);
        int maxText = (int) Json.num(body, "max_text", 300_000);
        String reqText = "";
        String respText = "";
        try { reqText = new String(it.request().toByteArray().getBytes(), StandardCharsets.UTF_8); } catch (Exception ignored) {}
        int status = -1;
        if (it.hasResponse()) {
            try {
                HttpResponse r = it.response();
                status = r.statusCode();
                respText = new String(r.toByteArray().getBytes(), StandardCharsets.UTF_8);
            } catch (Exception ignored) {}
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("index", index);
        out.put("id", it.id());
        out.put("method", it.finalRequest().method());
        out.put("url", it.finalRequest().url());
        out.put("status", status >= 0 ? status : null);
        out.put("has_response", it.hasResponse());
        boolean truncated = reqText.length() > maxText || respText.length() > maxText;
        out.put("truncated", truncated);
        out.put("request_text", reqText.length() > maxText ? reqText.substring(0, maxText) : reqText);
        out.put("response_text", respText.length() > maxText ? respText.substring(0, maxText) : respText);
        return out;
    }

    public Map<String, Object> doHistorySelect(Map<String, Object> body) throws Exception {
        int index = (int) Json.num(body, "index", -1);
        List<ProxyHttpRequestResponse> hist = api.proxy().history();
        if (index < 0 || index >= hist.size()) {
            return Json.obj("ok", false, "error", "index out of range (history size " + hist.size() + ")");
        }
        ProxyHttpRequestResponse it = hist.get(index);
        String url = it.finalRequest().url();
        String method = it.finalRequest().method();
        swing.selectTool("proxy");
        swing.selectProxySubTab("http history");
        Map<String, Object> res = new LinkedHashMap<>(swing.selectHistoryRow(url, method));
        Thread.sleep(450); // let Burp populate/paint the request/response detail pane before a follow-up screenshot
        res.put("index", index);
        res.put("url", url);
        res.put("method", method);
        return res;
    }

    private static int parseInt(String s, int def) {
        if (s == null) return def;
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return def; }
    }
}
