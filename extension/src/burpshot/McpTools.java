package burpshot;

import burp.api.montoya.MontoyaApi;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The MCP tools (definitions + implementations) of BurpShot, executed inside the Burp extension.
 * MCP clients reach them directly over Streamable HTTP (POST /mcp), legacy SSE (GET /sse) or via
 * the thin stdio bridge (mcp_server/server.py).
 */
public final class McpTools {
    private final MontoyaApi api;
    private final SwingOps swing;
    private final BurpShotApi routes;
    private final BurpBrowser browser;

    public McpTools(MontoyaApi api, SwingOps swing, BurpShotApi routes) {
        this.api = api;
        this.swing = swing;
        this.routes = routes;
        this.browser = new BurpBrowser(api);
    }

    public static final class ToolResult {
        public final List<Object> content = new ArrayList<>();
        public boolean isError;

        ToolResult(boolean isError) {
            this.isError = isError;
        }

        public ToolResult addText(String text) {
            content.add(Json.obj("type", "text", "text", text == null ? "" : text));
            return this;
        }

        public void appendText(String extra) {
            if (content.isEmpty()) { addText(extra); return; }
            Object first = content.get(0);
            if (first instanceof Map) {
                Map<?, ?> m = (Map<?, ?>) first;
                if ("text".equals(m.get("type"))) {
                    @SuppressWarnings("unchecked") Map<String, Object> mm = (Map<String, Object>) first;
                    mm.put("text", String.valueOf(mm.get("text")) + extra);
                }
            }
        }

        static ToolResult text(String s) { return new ToolResult(false).addText(s); }
        static ToolResult error(String s) { return new ToolResult(true).addText(s); }
    }

    // ------------------------------------------------------------------ dispatch

    public ToolResult call(String name, Map<String, Object> args) {
        if (args == null) args = new LinkedHashMap<>();
        if (name == null) return ToolResult.error("未知工具: null");
        // All tool calls are globally serialized: Burp UI state / screenshots / browser windows
        // are shared, so two concurrent calls would interleave and screenshots could capture the
        // wrong request or tab. Concurrent calls simply queue here and run one at a time.
        BurpShotApi.lockOps();
        try {
            switch (name) {
                case "burp_status": return ToolResult.text(toolStatus(args));
                case "burp_send_http": return ToolResult.text(toolSendHttp(args));
                case "burp_repeater_send": return toolRepeaterSend(args);
                case "burp_screenshot": return doScreenshot(args);
                case "burp_ui": return ToolResult.text(toolUi(args));
                case "burp_http_history": return ToolResult.text(toolHttpHistory(args));
                case "burp_browser_screenshot": return toolBrowserScreenshot(args);
                case "burp_editor_scroll": return ToolResult.text(toolEditorScroll(args));
                default: return ToolResult.error("未知工具: " + name);
            }
        } catch (IllegalArgumentException e) {
            return ToolResult.error("BurpShot 错误: " + e.getMessage());
        } catch (Exception e) {
            return ToolResult.error("BurpShot 内部错误: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally {
            BurpShotApi.unlockOps();
        }
    }

    // ------------------------------------------------------------------ text helpers

    /** Splits raw HTTP text into {head, bodyPreview, truncationNote}. */
    static String[] previewHttp(String rawText, int limit) {
        if (rawText == null) return new String[]{"", "", ""};
        String text = rawText.replace("\r\n", "\n");
        int idx = text.indexOf("\n\n");
        String head = idx >= 0 ? text.substring(0, idx) : text;
        String body = idx >= 0 ? text.substring(idx + 2) : "";
        String note = "";
        if (limit > 0 && body.length() > limit) {
            note = "\n... [body 已截断，共 " + body.length() + " 字符]";
            body = body.substring(0, limit);
        }
        return new String[]{head, body, note};
    }

    static String truncate(String s, int limit) {
        if (s == null) return "";
        if (limit <= 0 || s.length() <= limit) return s;
        return s.substring(0, limit) + "\n... [已截断，共 " + s.length() + " 字符]";
    }

    static String s(Object o) { return o == null ? "" : String.valueOf(o); }

    // ------------------------------------------------------------------ request building

    static final class UrlInfo {
        String scheme, host, rawPath, rawQuery;
        int port;
    }

    static UrlInfo parseUrl(String url) {
        URI u;
        try {
            u = URI.create(url);
        } catch (Exception e) {
            throw new IllegalArgumentException("URL 不合法: " + url);
        }
        String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new IllegalArgumentException("不支持的 URL scheme：" + u.getScheme());
        }
        String host = u.getHost();
        int port = u.getPort();
        if (host == null) {
            String auth = u.getRawAuthority();
            if (auth == null) throw new IllegalArgumentException("URL 缺少主机名：" + url);
            int at = auth.lastIndexOf('@');
            if (at >= 0) auth = auth.substring(at + 1);
            int colon = auth.lastIndexOf(':');
            if (colon > 0 && !auth.startsWith("[")) {
                host = auth.substring(0, colon);
                try { port = Integer.parseInt(auth.substring(colon + 1)); } catch (Exception ignored) {}
            } else {
                host = auth;
            }
        }
        if (host == null || host.trim().isEmpty()) throw new IllegalArgumentException("URL 缺少主机名：" + url);
        if (port <= 0) port = scheme.equals("https") ? 443 : 80;
        UrlInfo ui = new UrlInfo();
        ui.scheme = scheme;
        ui.host = host;
        ui.port = port;
        ui.rawPath = u.getRawPath();
        ui.rawQuery = u.getRawQuery();
        return ui;
    }

    static List<String[]> normalizeHeaders(Object h) {
        List<String[]> out = new ArrayList<>();
        if (h == null) return out;
        if (h instanceof Map) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) h).entrySet()) {
                if (e.getValue() == null) continue;
                if (e.getValue() instanceof List) {
                    for (Object one : (List<?>) e.getValue()) out.add(new String[]{String.valueOf(e.getKey()), String.valueOf(one)});
                } else {
                    out.add(new String[]{String.valueOf(e.getKey()), String.valueOf(e.getValue())});
                }
            }
        } else if (h instanceof List) {
            for (Object o : (List<?>) h) {
                if (o instanceof List && ((List<?>) o).size() == 2) {
                    List<?> l = (List<?>) o;
                    out.add(new String[]{String.valueOf(l.get(0)), String.valueOf(l.get(1))});
                } else if (o instanceof String && ((String) o).contains(":")) {
                    String str = (String) o;
                    int c = str.indexOf(':');
                    out.add(new String[]{str.substring(0, c).trim(), str.substring(c + 1).trim()});
                } else {
                    throw new IllegalArgumentException("headers 列表项格式应为 'Name: Value' 或 [name, value]");
                }
            }
        } else if (h instanceof String) {
            for (String line : ((String) h).split("\n")) {
                int c = line.indexOf(':');
                if (c > 0) out.add(new String[]{line.substring(0, c).trim(), line.substring(c + 1).trim()});
            }
        } else {
            throw new IllegalArgumentException("headers 必须是对象或 'Name: Value' 列表");
        }
        return out;
    }

    /** Normalizes cookies: "a=1; b=2" string, {"a":"1"} object, or ["a=1", ...] / [["a","1"]] list. */
    static Map<String, String> normalizeCookies(Object c) {
        Map<String, String> out = new LinkedHashMap<>();
        if (c == null) return out;
        if (c instanceof Map) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) c).entrySet()) {
                if (e.getValue() == null) continue;
                out.put(String.valueOf(e.getKey()).trim(), String.valueOf(e.getValue()));
            }
        } else if (c instanceof String) {
            addCookiePairs(out, (String) c);
        } else if (c instanceof List) {
            for (Object o : (List<?>) c) {
                if (o instanceof String) {
                    addCookiePairs(out, (String) o);
                } else if (o instanceof List && ((List<?>) o).size() == 2) {
                    List<?> l = (List<?>) o;
                    out.put(String.valueOf(l.get(0)).trim(), String.valueOf(l.get(1)));
                } else if (o instanceof Map) {
                    for (Map.Entry<?, ?> e : ((Map<?, ?>) o).entrySet()) {
                        if (e.getValue() != null) out.put(String.valueOf(e.getKey()).trim(), String.valueOf(e.getValue()));
                    }
                } else {
                    throw new IllegalArgumentException("cookies 列表项格式应为 'name=value'、{name: value} 或 [name, value]");
                }
            }
        } else {
            throw new IllegalArgumentException("cookies 格式应为 \"a=1; b=2\" 字符串、{\"a\":\"1\"} 对象或 [\"a=1\", ...] 列表");
        }
        return out;
    }

    private static void addCookiePairs(Map<String, String> out, String s) {
        String str = s.trim();
        if (str.regionMatches(true, 0, "cookie:", 0, 7)) str = str.substring(7).trim();
        for (String part : str.split(";")) {
            String p = part.trim();
            if (p.isEmpty()) continue;
            int eq = p.indexOf('=');
            if (eq <= 0) throw new IllegalArgumentException("cookie 格式应为 name=value: " + p);
            out.put(p.substring(0, eq).trim(), p.substring(eq + 1).trim());
        }
    }

    /** Builds the extension payload {"raw", "service"|"secure", "body_base64"?} from MCP tool args. */
    static Map<String, Object> buildRequestArgs(Map<String, Object> args) {
        String raw = Json.str(args, "raw", null);
        if (raw != null && !raw.trim().isEmpty()) {
            raw = BurpShotApi.toCrlf(raw);
            while (raw.startsWith("\r\n")) raw = raw.substring(2);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("raw", raw);
            Map<String, Object> svc = Json.optObj(args, "service");
            if (svc != null) { out.put("service", svc); return out; }
            String url = Json.str(args, "url", null);
            if (url != null && !url.trim().isEmpty()) {
                UrlInfo u = parseUrl(url.trim());
                out.put("service", Json.obj("host", u.host, "port", u.port, "secure", "https".equals(u.scheme)));
                return out;
            }
            if (args.get("secure") != null) out.put("secure", Json.bool(args, "secure", false));
            return out;
        }
        String url = Json.str(args, "url", null);
        if (url == null || url.trim().isEmpty()) {
            throw new IllegalArgumentException("必须提供 'url'（或完整原始请求文本 'raw'）");
        }
        url = url.trim();
        if (!url.contains("://")) url = (Json.bool(args, "https", false) ? "https://" : "http://") + url;
        UrlInfo u = parseUrl(url);
        String method = Json.str(args, "method", "GET").trim().toUpperCase(Locale.ROOT);
        if (method.isEmpty()) method = "GET";
        String path = u.rawPath == null || u.rawPath.isEmpty() ? "/" : u.rawPath;
        if (u.rawQuery != null && !u.rawQuery.isEmpty()) path += "?" + u.rawQuery;

        List<String[]> items = normalizeHeaders(args.get("headers"));
        String bodyStr = null;
        byte[] bodyBytes = new byte[0];
        boolean addJsonCt = false;
        String bodyB64 = null;
        String b64in = Json.str(args, "body_base64", null);
        if (b64in != null && !b64in.trim().isEmpty()) {
            try { bodyBytes = Base64.getDecoder().decode(b64in.trim()); }
            catch (IllegalArgumentException e) { throw new IllegalArgumentException("body_base64 不是合法的 base64"); }
            bodyB64 = b64in.trim();
        } else {
            Object body = args.get("body");
            if (body != null) {
                if (body instanceof String) {
                    bodyStr = (String) body;
                } else {
                    bodyStr = Json.stringify(body);
                    addJsonCt = true;
                }
                bodyBytes = bodyStr.getBytes(StandardCharsets.UTF_8);
            }
        }
        Set<String> have = new HashSet<>();
        for (String[] kv : items) have.add(kv[0].toLowerCase(Locale.ROOT));
        boolean defaultPort = ("http".equals(u.scheme) && u.port == 80) || ("https".equals(u.scheme) && u.port == 443);
        String hostVal = defaultPort ? u.host : u.host + ":" + u.port;
        StringBuilder head = new StringBuilder();
        head.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
        if (!have.contains("host")) head.append("Host: ").append(hostVal).append("\r\n");
        for (String[] kv : items) head.append(kv[0]).append(": ").append(kv[1]).append("\r\n");
        if (addJsonCt && !have.contains("content-type")) head.append("Content-Type: application/json\r\n");
        if (bodyBytes.length > 0 && !have.contains("content-length")) head.append("Content-Length: ").append(bodyBytes.length).append("\r\n");
        head.append("\r\n");
        Map<String, Object> out = new LinkedHashMap<>();
        if (bodyB64 != null) {
            out.put("raw", head.toString());
            out.put("body_base64", bodyB64);
        } else {
            out.put("raw", head + (bodyStr == null ? "" : bodyStr));
        }
        out.put("service", Json.obj("host", u.host, "port", u.port, "secure", "https".equals(u.scheme)));
        return out;
    }

    // ------------------------------------------------------------------ screenshot saving

    static String expandHome(String p) {
        if (p.equals("~")) return System.getProperty("user.home");
        if (p.startsWith("~/")) return System.getProperty("user.home") + p.substring(1);
        return p;
    }

    static Path outDir() {
        String prop = System.getProperty("burpshot.outdir");
        if (prop == null || prop.trim().isEmpty()) prop = System.getenv("BURPSHOT_OUT_DIR");
        if (prop != null && !prop.trim().isEmpty()) return Paths.get(expandHome(prop.trim()));
        return Paths.get(System.getProperty("user.home"), "BurpShot", "screenshots");
    }

    static String sanitizeLabel(String label) {
        if (label == null) return "burp";
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < label.length() && b.length() < 48; i++) {
            char c = label.charAt(i);
            if (Character.isLetterOrDigit(c) || c == '.' || c == '_' || c == '-') b.append(c);
            else b.append('-');
        }
        String s = b.toString().replaceAll("-+", "-");
        while (s.startsWith("-")) s = s.substring(1);
        while (s.endsWith("-") || s.endsWith(".")) s = s.substring(0, s.length() - 1);
        return s.isEmpty() ? "burp" : s;
    }

    static Path savePng(byte[] png, String savePath, String label) throws IOException {
        Path base = outDir();
        Path p;
        if (savePath != null && !savePath.trim().isEmpty()) {
            p = Paths.get(expandHome(savePath.trim()));
            if (!p.isAbsolute()) p = base.resolve(p);
            String fn = p.getFileName().toString();
            if (!fn.toLowerCase(Locale.ROOT).endsWith(".png")) {
                p = p.resolveSibling(fn + ".png");
            }
        } else {
            String ts = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").format(LocalDateTime.now());
            String safe = sanitizeLabel(label);
            p = base.resolve(ts + "-" + safe + ".png");
            int n = 2;
            while (Files.exists(p)) {
                p = base.resolve(ts + "-" + safe + "-" + n + ".png");
                n++;
            }
        }
        if (p.getParent() != null) Files.createDirectories(p.getParent());
        Files.write(p, png);
        return p.toAbsolutePath().normalize();
    }

    // ------------------------------------------------------------------ burp_screenshot

    ToolResult doScreenshot(Map<String, Object> args) throws Exception {
        String target = Json.str(args, "target", "window");
        if (!"window".equals(target) && !"tool".equals(target) && !"repeater_tab".equals(target)) {
            throw new IllegalArgumentException("target 必须是 window / tool / repeater_tab 之一");
        }
        String tool = Json.str(args, "tool", null);
        String repeaterTab = Json.str(args, "repeater_tab", null);
        double scale = Json.dbl(args, "scale", 2.0);
        int maxWidth = (int) Json.num(args, "max_width", 3200);
        boolean returnImage = Json.bool(args, "return_image", true);
        String savePath = Json.str(args, "save_path", null);
        String label = Json.str(args, "label", null);

        SwingOps.Capture c = swing.capture(target, tool, repeaterTab, scale, maxWidth);
        Path path = savePng(c.png, savePath, label != null && !label.trim().isEmpty() ? label : c.label);
        String info = "已保存截图: " + path + "\n"
                + "  区域: " + c.label + " | 输出尺寸: " + c.width + "x" + c.height + " px (逻辑 " + c.logicalWidth + "x" + c.logicalHeight
                + ", 渲染倍率 " + String.format(Locale.ROOT, "%.2f", c.scale) + ") | "
                + String.format(Locale.ROOT, "%.1f", c.png.length / 1024.0) + " KB\n"
                + "  Burp 窗口: " + c.frameTitle + (c.iconified ? "（截图时窗口处于最小化状态）" : "");
        ToolResult r = ToolResult.text(info);
        if (returnImage) {
            if (c.png.length <= 4 * 1024 * 1024) {
                r.content.add(Json.obj("type", "image", "data", SwingOps.toBase64(c.png), "mimeType", "image/png"));
            } else {
                r.appendText(String.format(Locale.ROOT,
                        "\n（图片 %.1f MB 超过内联限制，仅保存到磁盘；可减小 max_width 或调整 save_path 重新截图）", c.png.length / 1048576.0));
            }
        }
        return r;
    }

    // ------------------------------------------------------------------ burp_status

    String toolStatus(Map<String, Object> args) throws Exception {
        Map<String, Object> d = routes.doStatus();
        Map<String, Object> f = Json.optObj(d, "frame");
        StringBuilder sb = new StringBuilder();
        sb.append("BurpShot 扩展: 已连接 (v").append(s(d.get("version"))).append(", 端口 ").append(s(d.get("port")))
                .append(", PID ").append(s(d.get("pid"))).append(")\n");
        sb.append("Burp: ").append(s(d.get("burp_version"))).append(" (").append(s(d.get("burp_edition"))).append(")\n");
        sb.append("当前工具页: ").append(s(d.get("tool"))).append("\n");
        if (f != null && Json.bool(f, "available", false)) {
            sb.append("主窗口: \"").append(s(f.get("title"))).append("\"  ").append(s(f.get("width"))).append("x").append(s(f.get("height")))
                    .append(" @(").append(s(f.get("x"))).append(",").append(s(f.get("y"))).append(")  可见=").append(s(f.get("visible")))
                    .append(" 显示中=").append(s(f.get("showing"))).append(" 最小化=").append(s(f.get("iconified")))
                    .append(" 激活=").append(s(f.get("active"))).append("\n");
            sb.append("窗口内容区尺寸(截图逻辑尺寸): ").append(s(f.get("content_width"))).append("x").append(s(f.get("content_height"))).append("\n");
        }
        try {
            Map<String, Object> tabs = swing.toolTabsInfo();
            if (Json.bool(tabs, "ok", false)) {
                sb.append("工具标签页: ").append(joinTitles(tabs.get("titles"))).append("  (当前: ").append(s(tabs.get("selected_title"))).append(")\n");
            }
        } catch (Exception ignored) {}
        sb.append("MCP 端点: http://127.0.0.1:").append(s(d.get("port"))).append("/mcp (Streamable HTTP)  |  /sse (legacy SSE)\n");
        sb.append("串行执行: 是（所有工具调用全局排队串行执行，避免并行操作串图；正在执行 ").append(s(d.get("ops_active")))
                .append("，历史最大并发 ").append(s(d.get("ops_max_concurrent"))).append("）\n");
        sb.append("截图说明: 截图由 Burp 进程内 Swing 组件树离屏渲染，窗口在后台/被遮挡/最小化均可截图。");
        return sb.toString();
    }

    static String joinTitles(Object titles) {
        if (!(titles instanceof List)) return "";
        StringBuilder b = new StringBuilder();
        for (Object t : (List<?>) titles) {
            if (b.length() > 0) b.append(" | ");
            b.append(s(t));
        }
        return b.toString();
    }

    // ------------------------------------------------------------------ burp_send_http

    String toolSendHttp(Map<String, Object> args) throws Exception {
        Map<String, Object> payload = buildRequestArgs(args);
        payload.put("max_text", 600000L);
        Map<String, Object> d = routes.doHttpSend(payload);
        if (!Json.bool(d, "ok", false)) throw new IllegalArgumentException(Json.str(d, "error", "send failed"));
        int maxChars = (int) Json.num(args, "max_response_chars", 20000);
        String text = Json.str(d, "response_text", "");
        String[] pv = previewHttp(text, maxChars);
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP ").append(s(d.get("status"))).append(" ").append(s(d.get("reason")))
                .append("  (").append(s(d.get("time_ms"))).append(" ms, ").append(s(d.get("raw_length"))).append(" bytes")
                .append(d.get("url") != null ? ", URL: " + d.get("url") : "").append(")\n");
        sb.append("--- 响应头 ---\n").append(pv[0]).append("\n");
        sb.append("--- 响应体（").append(pv[1].length()).append(" 字符").append(pv[2].isEmpty() ? "" : "，已截断").append("）---\n");
        sb.append(pv[1]).append(pv[2]);
        if (Json.bool(d, "truncated", false)) sb.append("\n（扩展侧原始响应超过 600000 字符，已截断）");
        return sb.toString();
    }

    // ------------------------------------------------------------------ burp_repeater_send

    ToolResult toolRepeaterSend(Map<String, Object> args) throws Exception {
        Map<String, Object> payload = buildRequestArgs(args);
        String tab = Json.str(args, "tab", "").trim();
        if (tab.isEmpty()) tab = "burpshot-" + DateTimeFormatter.ofPattern("HHmmss").format(LocalDateTime.now());
        boolean send = Json.bool(args, "send", true);
        boolean replace = Json.bool(args, "replace", true);
        double waitS = Json.dbl(args, "wait_seconds", 20.0);
        waitS = Math.max(1.0, Math.min(waitS, 120.0));
        payload.put("tab", tab);
        payload.put("send", send);
        payload.put("replace", replace);
        payload.put("wait_ms", (long) (waitS * 1000));
        payload.put("max_text", 400000L);
        final String tabUsed = tab;
        Map<String, Object> d = routes.doRepeaterSend(payload);

        StringBuilder sb = new StringBuilder();
        boolean ok = Json.bool(d, "ok", false);
        sb.append("Repeater 标签页: ").append(s(d.get("tab"))).append(" | 工具: ").append(s(d.get("tool"))).append(" | ")
                .append(Json.bool(d, "replaced_existing", false) ? "已替换同名旧标签" : "新建标签");
        if (!Json.bool(d, "sent", false) && ok) {
            sb.append("\n请求已放入 Repeater 标签页（未发送；send=false）。可用 burp_screenshot 截图。");
            return ToolResult.text(sb.toString());
        }
        if (!ok) {
            sb.append("\n失败: ").append(s(d.get("error") != null ? d.get("error") : "unknown error"));
            if (Json.bool(d, "timed_out", false)) {
                sb.append("\n提示: 可增大 wait_seconds 重试；Burp 可能正在等待拦截（Intercept 开启）或目标无响应。");
            }
            return ToolResult.error(sb.toString());
        }
        sb.append("\n已点击 Burp Repeater 的『").append(s(d.get("clicked_button") != null ? d.get("clicked_button") : "Send"))
                .append("』按钮，响应 ").append(s(d.get("elapsed_ms"))).append(" ms 内出现在界面中。");
        sb.append("\n响应状态行: ").append(s(d.get("status_line"))).append("  (HTTP ").append(s(d.get("status")))
                .append(", ").append(s(d.get("response_length"))).append(" 字符)");
        int maxChars = (int) Json.num(args, "max_response_chars", 6000);
        String[] pv = previewHttp(Json.str(d, "response_text", ""), maxChars);
        if (!pv[1].isEmpty()) {
            sb.append("\n--- 响应体预览").append(pv[2].isEmpty() ? "" : "（已截断）").append(" ---\n").append(pv[1]).append(pv[2]);
        }
        ToolResult r = ToolResult.text(sb.toString());

        if (Json.bool(args, "screenshot", false)) {
            try {
                Map<String, Object> shotArgs = new LinkedHashMap<>();
                shotArgs.put("target", Json.str(args, "screenshot_target", "window"));
                shotArgs.put("tool", "repeater");
                shotArgs.put("repeater_tab", d.get("tab") != null ? String.valueOf(d.get("tab")) : tabUsed);
                shotArgs.put("scale", args.containsKey("scale") ? args.get("scale") : 2.0);
                shotArgs.put("max_width", args.containsKey("max_width") ? args.get("max_width") : 3200);
                if (args.get("save_path") != null) shotArgs.put("save_path", args.get("save_path"));
                shotArgs.put("label", d.get("tab") != null ? d.get("tab") : tabUsed);
                shotArgs.put("return_image", args.containsKey("return_image") ? args.get("return_image") : true);
                ToolResult shot = doScreenshot(shotArgs);
                r.content.addAll(shot.content);
            } catch (Exception e) {
                r.appendText("\n\n（自动截图失败：" + e.getMessage() + "）");
            }
        }
        return r;
    }

    // ------------------------------------------------------------------ burp_editor_scroll

    String toolEditorScroll(Map<String, Object> args) throws Exception {
        Map<String, Object> r = swing.scrollEditor(args);
        StringBuilder sb = new StringBuilder();
        sb.append("编辑器: ").append(s(r.get("pane"))).append("（首行: ").append(s(r.get("editor_first_line"))).append("）| 共 ")
                .append(s(r.get("total_lines"))).append(" 行\n");
        sb.append("已滚动: 视口现在显示第 ").append(s(r.get("viewport_top_line"))).append("–").append(s(r.get("viewport_bottom_line")))
                .append(" 行（scroll_y=").append(s(r.get("scroll_y"))).append(" / ").append(s(r.get("max_scroll_y")))
                .append(" px，scroll_x=").append(s(r.get("scroll_x"))).append(" px）\n");
        Map<String, Object> mi = Json.optObj(r, "match");
        if (mi != null && mi.get("query") != null) {
            int total = (int) Json.num(mi, "matches_total", 0);
            sb.append("关键词 \"").append(s(mi.get("query"))).append("\": 共 ").append(total).append(" 处匹配；本次命中第 ")
                    .append(s(mi.get("occurrence"))).append(" 处（第 ").append(s(mi.get("line"))).append(" 行，第 ")
                    .append(s(mi.get("column"))).append(" 列，offset ").append(s(mi.get("offset"))).append("，长 ")
                    .append(s(mi.get("length"))).append("）");
            if (Json.bool(mi, "highlighted", false)) sb.append("，已选中高亮");
            sb.append("\n  内容: ").append(s(mi.get("snippet"))).append("\n");
            if (Json.bool(mi, "wrapped_to_first", false)) sb.append("  注意: 已是最后一处，next 已回到第 1 处\n");
            Object listObj = r.get("matches_preview");
            if (total > 1 && listObj instanceof List) {
                List<?> l = (List<?>) listObj;
                sb.append("全部匹配");
                if (total > l.size()) sb.append("（列出前 ").append(l.size()).append(" 处，共 ").append(total).append(" 处）");
                sb.append(":\n");
                for (Object o : l) {
                    Map<String, Object> mm = Json.asObj(o);
                    sb.append("  #").append(s(mm.get("occurrence"))).append(" 第 ").append(s(mm.get("line"))).append(" 行 第 ")
                            .append(s(mm.get("column"))).append(" 列: ").append(s(mm.get("snippet"))).append("\n");
                }
                sb.append("提示: 用 occurrence:N（从 1 起，负数倒数）指定某一处，或 next:true 依次跳到下一处。\n");
            }
        } else if (mi != null) {
            sb.append("已定位到第 ").append(s(mi.get("line"))).append(" 行（offset ").append(s(mi.get("offset"))).append("）\n");
        }
        sb.append("接下来可用 burp_screenshot 截图（滚动后的视图与滚动条位置会如实出现在图中）。");
        return sb.toString();
    }

    // ------------------------------------------------------------------ burp_browser_screenshot

    ToolResult toolBrowserScreenshot(Map<String, Object> args) throws Exception {
        String url = Json.str(args, "url", null);
        if (url == null || url.trim().isEmpty()) throw new IllegalArgumentException("必须提供 'url'");
        url = url.trim();
        if (!url.contains("://")) url = "http://" + url;
        String mode = Json.str(args, "mode", "window").trim().toLowerCase(Locale.ROOT);
        if (!"window".equals(mode) && !"page".equals(mode)) throw new IllegalArgumentException("mode 必须是 window 或 page");
        boolean windowMode = "window".equals(mode);
        int width = (int) Json.num(args, "width", windowMode ? 1280 : 1280);
        if (width < 200) width = 200; if (width > 4096) width = 4096;
        int height = (int) Json.num(args, "height", windowMode ? 900 : 800);
        if (height < 200) height = 200; if (height > 4096) height = 4096;
        double dsf = Json.dbl(args, "device_scale_factor", 2.0);
        if (dsf < 0.5) dsf = 0.5; if (dsf > 2.0) dsf = 2.0;
        boolean fullPage = Json.bool(args, "full_page", false);
        long settleMs = Json.num(args, "settle_ms", 400);
        if (settleMs < 0) settleMs = 0; if (settleMs > 15000) settleMs = 15000;
        long timeoutMs = Json.num(args, "timeout_ms", 20000);
        if (timeoutMs < 3000) timeoutMs = 3000; if (timeoutMs > 120000) timeoutMs = 120000;
        int maxWidth = (int) Json.num(args, "max_width", 3200);
        boolean returnImage = Json.bool(args, "return_image", true);
        String savePath = Json.str(args, "save_path", null);
        String label = Json.str(args, "label", null);

        // ---- navigation request: method / body / headers / cookies --------------------
        String method = Json.str(args, "method", "GET").trim().toUpperCase(Locale.ROOT);
        if (method.isEmpty()) method = "GET";
        switch (method) {
            case "GET": case "POST": case "PUT": case "PATCH": case "DELETE": case "HEAD": case "OPTIONS":
                break;
            default:
                throw new IllegalArgumentException("不支持的 method: " + method + "（可用 GET / POST / PUT / PATCH / DELETE / HEAD / OPTIONS）");
        }
        BurpBrowser.NavOpts nav = new BurpBrowser.NavOpts();
        nav.method = method;
        for (String[] kv : normalizeHeaders(args.get("headers"))) nav.headers.put(kv[0], kv[1]);
        nav.cookies.putAll(normalizeCookies(args.get("cookies")));
        String bodyB64 = Json.str(args, "body_base64", null);
        boolean jsonBody = false;
        if (bodyB64 != null && !bodyB64.trim().isEmpty()) {
            try { nav.body = Base64.getDecoder().decode(bodyB64.trim()); }
            catch (IllegalArgumentException e) { throw new IllegalArgumentException("body_base64 不是合法的 base64"); }
        } else {
            Object body = args.get("body");
            if (body != null) {
                if (body instanceof String) {
                    nav.body = ((String) body).getBytes(StandardCharsets.UTF_8);
                } else {
                    nav.body = Json.stringify(body).getBytes(StandardCharsets.UTF_8);
                    jsonBody = true;
                }
            }
        }
        if (jsonBody) {
            boolean hasCt = false;
            for (String k : nav.headers.keySet()) if ("content-type".equalsIgnoreCase(k)) hasCt = true;
            if (!hasCt) nav.headers.put("Content-Type", "application/json");
        }
        if (nav.body != null && ("GET".equals(method) || "HEAD".equals(method))) {
            throw new IllegalArgumentException("浏览器导航的 " + method + " 请求不能携带 body；请用 method=POST/PUT/PATCH/DELETE");
        }

        BurpBrowser.Result r = windowMode
                ? browser.captureWindow(url, width, height, settleMs, timeoutMs, nav)
                : browser.capture(url, width, height, dsf, fullPage, settleMs, timeoutMs, nav);
        byte[] png = r.png;
        int w = r.width, h = r.height;
        if (maxWidth > 0 && w > maxWidth) {
            png = BurpBrowser.scalePng(png, maxWidth);
            int[] dims = BurpBrowser.pngSize(png);
            w = dims[0]; h = dims[1];
        }
        Path path = savePng(png, savePath, label != null && !label.trim().isEmpty() ? label : "browser");
        StringBuilder sb = new StringBuilder();
        sb.append("已保存浏览器截图: ").append(path).append("\n");
        sb.append("  模式: ").append(windowMode
                ? "window（Burp 自带 Chromium 可见窗口 + macOS 窗口级截图：包含标签栏、地址栏等真实浏览器外框）"
                : "page（Burp 自带 Chromium 无头模式 + CDP 截图：仅页面区域，不含地址栏）").append("\n");
        sb.append("  请求: ").append(nav.method);
        if (nav.body != null) sb.append(" | body ").append(nav.body.length).append(" 字节");
        if (!nav.cookies.isEmpty()) sb.append(" | cookies ").append(nav.cookies.size()).append(" 个（").append(String.join(", ", nav.cookies.keySet())).append("）");
        if (!nav.headers.isEmpty()) sb.append(" | 自定义请求头 ").append(nav.headers.size()).append(" 个（").append(String.join(", ", nav.headers.keySet())).append("）");
        sb.append("\n");
        sb.append("  输出 ").append(w).append("x").append(h).append(" px | ")
                .append(String.format(Locale.ROOT, "%.1f", png.length / 1024.0)).append(" KB | 用时 ").append(r.elapsedMs).append(" ms\n");
        sb.append("  页面标题: ").append(r.title.isEmpty() ? "(无)" : r.title).append("\n");
        sb.append("  最终 URL: ").append(r.finalUrl.isEmpty() ? url : r.finalUrl).append("\n");
        if (r.proxyPort > 0) {
            sb.append("  网络: 经 Burp 代理 127.0.0.1:").append(r.proxyPort).append(" —— 本次页面请求已记录到 Burp 的 HTTP 历史（可用 burp_http_history / burp_screenshot 进一步留证）\n");
        } else {
            sb.append("  网络: 未检测到运行中的 Burp 代理监听器，浏览器直连目标（请求不会进入 HTTP 历史）\n");
        }
        if (!r.dialogs.isEmpty()) {
            for (Map<String, Object> d : r.dialogs) {
                sb.append("  页面弹窗: ").append(s(d.get("type"))).append("(\"").append(s(d.get("message"))).append("\") —— JS 已真实执行（已自动确认）\n");
            }
            if (r.dialogVisibleInShot) {
                sb.append("  截图包含弹窗: 是（由 macOS 窗口服务器对主窗口所在屏幕区域合成截取：整窗 + 地址栏 + 居中弹窗同框，均为系统真实像素）\n");
            } else {
                sb.append("  提示: 当前截图不含弹窗本身；若要让弹窗效果出现在图里，请让 payload 在页面内产生可见变化（例如 document.write / 修改 DOM）。\n");
            }
        }
        ToolResult tr = ToolResult.text(sb.toString());
        if (returnImage) {
            if (png.length <= 4 * 1024 * 1024) {
                tr.content.add(Json.obj("type", "image", "data", SwingOps.toBase64(png), "mimeType", "image/png"));
            } else {
                tr.appendText(String.format(Locale.ROOT, "（图片 %.1f MB 超过内联限制，仅保存到磁盘；可减小 width/device_scale_factor/max_width）", png.length / 1048576.0));
            }
        }
        return tr;
    }

    // ------------------------------------------------------------------ burp_ui

    String toolUi(Map<String, Object> args) throws Exception {
        String action = Json.str(args, "action", "list_tabs").trim();
        switch (action) {
            case "list_tabs": {
                Map<String, Object> d = swing.toolTabsInfo();
                if (!Json.bool(d, "ok", false)) throw new IllegalArgumentException(s(d.get("error") != null ? d.get("error") : "无法定位工具标签页"));
                List<?> titles = d.get("titles") instanceof List ? (List<?>) d.get("titles") : new ArrayList<>();
                int sel = (int) Json.num(d, "selected", -1);
                StringBuilder sb = new StringBuilder("工具标签页（当前: " + s(d.get("selected_title")) + "）:");
                for (int i = 0; i < titles.size(); i++) {
                    sb.append("\n  [").append(i).append("] ").append(s(titles.get(i))).append(i == sel ? "   ← 当前" : "");
                }
                return sb.toString();
            }
            case "select_tool": {
                String tool = Json.str(args, "tool", null);
                if (tool == null || tool.trim().isEmpty()) throw new IllegalArgumentException("select_tool 需要 'tool' 参数（如 repeater / proxy / target / 重放器）");
                Map<String, Object> d = routes.doSelectTool(tool);
                if (!Json.bool(d, "ok", false)) throw new IllegalArgumentException(s(d.get("error")));
                return "已切换到工具页: " + s(d.get("selected_title"));
            }
            case "list_repeater_tabs": {
                Map<String, Object> d = swing.repeaterTabsInfo();
                if (!Json.bool(d, "ok", false)) return "当前无法读取 Repeater 标签页列表：" + s(d.get("error") != null ? d.get("error") : "未知原因");
                List<?> titles = d.get("titles") instanceof List ? (List<?>) d.get("titles") : new ArrayList<>();
                if (titles.isEmpty()) return "Repeater 目前没有打开的标签页。可用 burp_repeater_send 创建一个。";
                int sel = (int) Json.num(d, "selected", -1);
                StringBuilder sb = new StringBuilder("Repeater 标签页（当前: " + s(d.get("selected_title")) + "）:");
                for (int i = 0; i < titles.size(); i++) {
                    sb.append("\n  [").append(i).append("] ").append(s(titles.get(i))).append(i == sel ? "   ← 当前" : "");
                }
                return sb.toString();
            }
            case "select_repeater_tab": {
                String tab = Json.str(args, "tab", null);
                if (tab == null || tab.trim().isEmpty()) throw new IllegalArgumentException("select_repeater_tab 需要 'tab' 参数");
                Map<String, Object> d = routes.doSelectRepeaterTab(tab);
                if (!Json.bool(d, "ok", false)) throw new IllegalArgumentException(s(d.get("error")));
                return "已选中 Repeater 标签页: " + s(d.get("selected_title"));
            }
            case "select_proxy_tab": {
                String tab = Json.str(args, "tab", "http history");
                Map<String, Object> d = routes.doProxySubTab(tab);
                if (!Json.bool(d, "ok", false)) throw new IllegalArgumentException(s(d.get("error")));
                return "已切换到 代理 → " + s(d.get("selected_title")) + "（可选: " + joinTitles(d.get("tabs")) + "）";
            }
            case "windows": {
                List<Map<String, Object>> wins = swing.windows();
                StringBuilder sb = new StringBuilder("Burp 进程窗口列表:");
                for (int i = 0; i < wins.size(); i++) {
                    Map<String, Object> w = wins.get(i);
                    String cls = s(w.get("class"));
                    int dot = cls.lastIndexOf('.');
                    if (dot >= 0) cls = cls.substring(dot + 1);
                    sb.append("\n  [").append(i).append("] ").append(cls).append(" \"").append(s(w.get("title"))).append("\" ")
                            .append(s(w.get("width"))).append("x").append(s(w.get("height"))).append(" @(")
                            .append(s(w.get("x"))).append(",").append(s(w.get("y"))).append(") visible=").append(s(w.get("visible")))
                            .append(" showing=").append(s(w.get("showing")));
                    if (w.get("iconified") != null) sb.append(" iconified=").append(s(w.get("iconified")));
                    if (Json.bool(w, "main", false)) sb.append(" ← Burp 主窗口");
                }
                return sb.toString();
            }
            case "click": {
                String query = Json.str(args, "query", null);
                String tip = Json.str(args, "tip", null);
                if ((query == null || query.trim().isEmpty()) && (tip == null || tip.trim().isEmpty())) {
                    throw new IllegalArgumentException("click 需要 'query'（标签页/按钮/文本）或 'tip'（tooltip 关键字）");
                }
                String clicked = swing.clickControl(query, tip);
                return "已点击: " + clicked;
            }
            case "tree": {
                String scope = Json.str(args, "scope", "tool");
                int depth = (int) Json.num(args, "depth", 8);
                int max = (int) Json.num(args, "max", 3000);
                String filter = Json.str(args, "filter", "");
                String dump = routes.doToolTree(scope, depth, max, filter);
                return truncate(dump, (int) Json.num(args, "max_chars", 15000));
            }
            default:
                throw new IllegalArgumentException("未知 action: " + action);
        }
    }

    // ------------------------------------------------------------------ burp_http_history

    String toolHttpHistory(Map<String, Object> args) throws Exception {
        String action = Json.str(args, "action", "list").trim();
        switch (action) {
            case "list": {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("url_contains", Json.str(args, "url_contains", ""));
                body.put("method", Json.str(args, "method", ""));
                body.put("status", Json.str(args, "status", ""));
                body.put("mime", Json.str(args, "mime", ""));
                body.put("only_with_response", Json.bool(args, "only_with_response", false));
                body.put("limit", Json.num(args, "limit", 20));
                body.put("offset", Json.num(args, "offset", 0));
                body.put("order", Json.str(args, "order", "desc"));
                Map<String, Object> d = routes.doHistory(body);
                List<?> items = d.get("items") instanceof List ? (List<?>) d.get("items") : new ArrayList<>();
                StringBuilder sb = new StringBuilder();
                sb.append("HTTP 历史记录: 共 ").append(s(d.get("total"))).append(" 条，匹配 ").append(s(d.get("matched")))
                        .append(" 条，返回 ").append(s(d.get("count"))).append(" 条（index 可用于 get/select）");
                for (Object o : items) {
                    Map<String, Object> it = Json.asObj(o);
                    String time = s(it.get("time"));
                    if (time.length() > 19) time = time.substring(0, 19);
                    sb.append("\n  index=").append(s(it.get("index"))).append(" id=").append(s(it.get("id")))
                            .append(" ").append(s(it.get("method"))).append(" ").append(s(it.get("url")))
                            .append(" -> ").append(s(it.get("status"))).append("  ").append(time)
                            .append(Json.bool(it, "has_response", false) ? "" : " (无响应)");
                }
                if (items.isEmpty()) {
                    sb.append("\n  （没有匹配条目；注意抓到的流量来自 Burp 代理监听器，burp_send_http 不会写入 HTTP 历史）");
                } else if (Json.bool(d, "has_more", false)) {
                    sb.append("\n  ... 还有更多（可用 offset 翻页）");
                }
                return sb.toString();
            }
            case "get": {
                Object idxObj = args.get("index");
                if (idxObj == null) throw new IllegalArgumentException("action=get 需要 'index' 参数（来自 action=list）");
                int index = (int) Json.num(args, "index", -1);
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("index", index);
                body.put("max_text", 400000L);
                Map<String, Object> d = routes.doHistoryGet(body);
                if (!Json.bool(d, "ok", false)) throw new IllegalArgumentException(s(d.get("error")));
                int maxChars = (int) Json.num(args, "max_chars", 12000);
                String[] rq = previewHttp(Json.str(d, "request_text", ""), maxChars);
                String[] rs = previewHttp(Json.str(d, "response_text", ""), maxChars);
                boolean hasResp = Json.bool(d, "has_response", false);
                StringBuilder sb = new StringBuilder();
                sb.append("index=").append(s(d.get("index"))).append(" id=").append(s(d.get("id"))).append(" ")
                        .append(s(d.get("method"))).append(" ").append(s(d.get("url"))).append(" -> ").append(s(d.get("status"))).append("\n");
                sb.append("--- 请求 ---\n").append(rq[0]).append("\n\n").append(rq[1]).append(rq[2]).append("\n");
                sb.append("--- 响应").append(hasResp ? "" : "（无响应）").append(" ---\n").append(rs[0]).append("\n\n").append(rs[1]).append(rs[2]);
                return sb.toString();
            }
            case "select": {
                Object idxObj = args.get("index");
                if (idxObj == null) throw new IllegalArgumentException("action=select 需要 'index' 参数（来自 action=list）");
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("index", (int) Json.num(args, "index", -1));
                Map<String, Object> d = routes.doHistorySelect(body);
                if (!Json.bool(d, "ok", false)) throw new IllegalArgumentException(s(d.get("error") != null ? d.get("error") : "选中失败"));
                return "已在『代理 → HTTP历史记录』中选中并点击第 " + ((int) Json.num(d, "row", 0) + 1) + " 行（共 " + s(d.get("row_count"))
                        + " 行）: " + s(d.get("method")) + " " + s(d.get("url")) + "\n现在可用 burp_screenshot 截图。";
            }
            default:
                throw new IllegalArgumentException("未知 action: " + action);
        }
    }

    // ------------------------------------------------------------------ tool schemas

    private static Map<String, Object> reqProps() {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("url", Json.obj("type", "string", "description", "完整 URL（含 http:// 或 https://）。与 raw 二选一（raw 优先）。"));
        p.put("method", Json.obj("type", "string", "description", "HTTP 方法，默认 GET（使用 url 时生效）"));
        p.put("headers", Json.obj("description", "额外请求头：对象 {\"X-Foo\":\"bar\"} 或 [\"X-Foo: bar\"] 列表。Host / Content-Length 会自动补齐。"));
        p.put("body", Json.obj("description", "请求体（字符串；若传对象/数组则自动 JSON 序列化并补 Content-Type: application/json）"));
        p.put("body_base64", Json.obj("type", "string", "description", "二进制请求体（base64 编码，可选；与 body 二选一）"));
        p.put("raw", Json.obj("type", "string", "description", "完整原始 HTTP 请求文本（如 \"GET /a HTTP/1.1\\r\\nHost: x\\r\\n\\r\\n\"），与 url 二选一，优先使用"));
        p.put("secure", Json.obj("type", "boolean", "description", "仅 raw 模式且未提供 url 时使用：目标是否为 TLS（默认 false）"));
        return p;
    }

    private static Map<String, Object> props(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(String.valueOf(kv[i]), kv[i + 1]);
        return m;
    }

    public static List<Object> toolDefinitions() {
        List<Object> tools = new ArrayList<>();

        tools.add(Json.obj(
                "name", "burp_status",
                "description", "检查 BurpShot 扩展连接状态：Burp 版本、监听端口、主窗口标题/尺寸/是否最小化、当前工具页与工具标签页列表。调用其他工具前可先用它确认 Burp 与扩展已就绪。",
                "inputSchema", Json.obj("type", "object", "properties", props())));

        tools.add(Json.obj(
                "name", "burp_send_http",
                "description", "通过 Burp 的 HTTP 引擎直接发送一个 HTTP 请求（不切换 Burp 界面、不产生截图），返回状态码、响应头和响应体。适合快速探测接口/验证 payload；确定要留证时再用 burp_repeater_send 发到 Repeater 界面截图。",
                "inputSchema", Json.obj("type", "object", "properties", props(
                        "url", reqProps().get("url"), "method", reqProps().get("method"), "headers", reqProps().get("headers"),
                        "body", reqProps().get("body"), "body_base64", reqProps().get("body_base64"), "raw", reqProps().get("raw"),
                        "secure", reqProps().get("secure"),
                        "max_response_chars", Json.obj("type", "integer", "description", "返回给模型的响应体最大字符数，默认 20000")))));

        tools.add(Json.obj(
                "name", "burp_repeater_send",
                "description", "把请求放入 Burp Repeater 的命名标签页，自动切换到 Repeater 工具并真实点击『发送』按钮，等待响应出现在界面中，返回状态行与响应预览。同名标签默认先关闭再新建（replace=true）。之后可用 burp_screenshot 截取证明图；也可设 screenshot=true 在本次调用中直接返回截图。",
                "inputSchema", Json.obj("type", "object", "properties", props(
                        "url", reqProps().get("url"), "method", reqProps().get("method"), "headers", reqProps().get("headers"),
                        "body", reqProps().get("body"), "body_base64", reqProps().get("body_base64"), "raw", reqProps().get("raw"),
                        "secure", reqProps().get("secure"),
                        "tab", Json.obj("type", "string", "description", "Repeater 标签页名称（建议语义化，如 \"sqli-proof-1\"）；默认自动生成"),
                        "send", Json.obj("type", "boolean", "description", "是否自动点击发送，默认 true；false 时只创建标签页显示请求"),
                        "replace", Json.obj("type", "boolean", "description", "同名标签页已存在时是否替换，默认 true"),
                        "wait_seconds", Json.obj("type", "number", "description", "等待响应出现在界面的最长时间（秒），默认 20，最大 120"),
                        "screenshot", Json.obj("type", "boolean", "description", "发送完成后是否立即截图并返回图片，默认 false"),
                        "screenshot_target", Json.obj("type", "string", "enum", Json.arr("window", "tool", "repeater_tab"), "description", "screenshot=true 时的截图区域，默认 window"),
                        "save_path", Json.obj("type", "string", "description", "screenshot=true 时的截图保存路径（可选）"),
                        "max_response_chars", Json.obj("type", "integer", "description", "响应体预览最大字符数，默认 6000")),
                        "required", Json.arr("tab"))));

        tools.add(Json.obj(
                "name", "burp_screenshot",
                "description", "截取 Burp Suite 的真实界面为 PNG：保存到磁盘并在结果中返回图片供直接查看。截图由 Burp 进程内 Swing 组件树离屏渲染（printAll）生成，即使 Burp 窗口被遮挡、在后台、最小化或不在当前屏幕，也能得到完整的 Burp 界面截图（非模拟绘制）。target: window=整个主窗口内容（默认，含工具标签栏与状态栏）；tool=仅当前工具面板；repeater_tab=仅当前 Repeater 标签页内容。可在截图前用 tool / repeater_tab 切换界面。",
                "inputSchema", Json.obj("type", "object", "properties", props(
                        "target", Json.obj("type", "string", "enum", Json.arr("window", "tool", "repeater_tab"), "description", "截图区域，默认 window"),
                        "tool", Json.obj("type", "string", "description", "截图前切换到的工具页（如 repeater / proxy / target / organizer / 中文名）"),
                        "repeater_tab", Json.obj("type", "string", "description", "截图前选中的 Repeater 标签页名"),
                        "save_path", Json.obj("type", "string", "description", "PNG 保存路径（绝对路径，或相对于输出目录 " + outDir() + "）。默认自动命名"),
                        "label", Json.obj("type", "string", "description", "自动文件名里的标签（可选，如 \"sqli-proof\"）"),
                        "scale", Json.obj("type", "number", "description", "渲染倍率 0.5–3，默认 2（矢量级清晰，Retina 原生 2x）"),
                        "max_width", Json.obj("type", "integer", "description", "输出图片最大宽度（像素），默认 3200（1512 宽窗口在 scale=2 下为原生 3024px，不再被压缩；设 0 表示不限制）"),
                        "return_image", Json.obj("type", "boolean", "description", "是否在结果中内联图片，默认 true")))));

        tools.add(Json.obj(
                "name", "burp_ui",
                "description", "查看/控制 Burp 界面。action: list_tabs=列出顶层工具标签页与当前页；select_tool=切换到工具页（tool 参数，如 repeater/proxy/target/重放器）；list_repeater_tabs=列出 Repeater 标签页；select_repeater_tab=选中 Repeater 标签页（tab）；select_proxy_tab=切换代理子页（tab，如 http history / 拦截）；windows=列出 Burp 的所有窗口；click=点击界面上的控件（query=标签页标题/按钮文字/标签文字，如 \"页面渲染\"、\"Raw\"；或 tip=tooltip 关键字，如 \"Open pre-configured browser\"）；tree=导出可见 Swing 组件树摘要（调试用，scope/depth/filter）。",
                "inputSchema", Json.obj("type", "object", "properties", props(
                        "action", Json.obj("type", "string", "enum", Json.arr("list_tabs", "select_tool", "list_repeater_tabs", "select_repeater_tab", "select_proxy_tab", "windows", "click", "tree"), "description", "操作类型"),
                        "tool", Json.obj("type", "string", "description", "select_tool 的目标工具页"),
                        "tab", Json.obj("type", "string", "description", "select_repeater_tab / select_proxy_tab 的目标标签"),
                        "query", Json.obj("type", "string", "description", "click 的目标：当前可见的标签页标题 / 按钮文字 / 标签文字（精确匹配，忽略空白与标点）"),
                        "tip", Json.obj("type", "string", "description", "click 的目标：当前可见控件的 tooltip 关键字（包含匹配）"),
                        "scope", Json.obj("type", "string", "enum", Json.arr("root", "tool", "repeater"), "description", "tree 的起点范围，默认 tool"),
                        "depth", Json.obj("type", "integer", "description", "tree 最大深度，默认 8"),
                        "filter", Json.obj("type", "string", "description", "tree 过滤关键词（逗号分隔，如 'JButton,发送'）"),
                        "max_chars", Json.obj("type", "integer", "description", "tree 输出最大字符数，默认 15000")),
                        "required", Json.arr("action"))));

        tools.add(Json.obj(
                "name", "burp_http_history",
                "description", "查询 Burp Proxy 的 HTTP 历史记录（只读，来自经过 Burp 代理监听器的流量）。action=list（默认）：按 url_contains/method/status（如 '200'、'200-299'、'>=400'、'200,302'）/mime/only_with_response 过滤，返回带 index 的列表（默认最新在前）；action=get：按 index 取完整请求与响应文本；action=select：在 Burp『代理 → HTTP历史记录』表格中选中并点击该条目，展示请求/响应详情，随后可用 burp_screenshot 截图（若条目被历史视图过滤器隐藏会报错说明）。",
                "inputSchema", Json.obj("type", "object", "properties", props(
                        "action", Json.obj("type", "string", "enum", Json.arr("list", "get", "select"), "description", "操作类型，默认 list"),
                        "index", Json.obj("type", "integer", "description", "记录索引（list 返回的 index），get/select 需要"),
                        "url_contains", Json.obj("type", "string", "description", "URL 包含的子串（不区分大小写）"),
                        "method", Json.obj("type", "string", "description", "HTTP 方法过滤，如 GET/POST"),
                        "status", Json.obj("type", "string", "description", "状态码过滤：'200'、'200-299'、'>=400'、'200,302' 等"),
                        "mime", Json.obj("type", "string", "description", "MIME 类型包含的子串，如 json / html"),
                        "only_with_response", Json.obj("type", "boolean", "description", "仅返回有响应的条目"),
                        "limit", Json.obj("type", "integer", "description", "返回条数，默认 20，最大 200"),
                        "offset", Json.obj("type", "integer", "description", "偏移量，默认 0"),
                        "order", Json.obj("type", "string", "enum", Json.arr("desc", "asc"), "description", "排序：desc=最新在前（默认），asc=最早在前"),
                        "max_chars", Json.obj("type", "integer", "description", "get 时请求/响应正文各自的最大字符数，默认 12000")))));

        tools.add(Json.obj(
                "name", "burp_browser_screenshot",
                "description", "用 Burp 自带的 Chromium（burpbrowser，与 Burp 内置浏览器同一套引擎/二进制）打开指定 URL 并截取真实渲染的页面 PNG，自动走 Burp 正在运行的代理监听器（页面请求会进入 Burp HTTP 历史）。支持指定请求方法 method（默认 GET；POST/PUT/PATCH/DELETE 等会真实以该方法导航：CDP Fetch 拦截文档请求后以该 method + body + headers 继续，地址栏仍显示该 URL）、请求体 body、Cookie（cookies）和自定义 headers。两种模式：mode=\"window\"（默认）——以可见窗口启动 Chromium（有标签栏和地址栏，和真实浏览器一样），导航后用 macOS 窗口级截图（screencapture -l，经 CoreGraphics 定位窗口）截取整个浏览器窗口，含地址栏/标签栏/页面；若页面弹出 alert/confirm/prompt，会在弹窗出现时把主窗口拉前、等弹窗绘制完成后用 screencapture 对主窗口所在屏幕区域做系统级合成截图（整窗 + 地址栏 + 弹窗同框），并在文本里报告弹窗内容；需要给 Burp 授予「屏幕录制」权限（系统设置 → 隐私与安全性 → 录屏与系统录音），截图期间浏览器窗口会在屏幕上短暂出现。mode=\"page\"——无头 Chromium + CDP Page.captureScreenshot，仅页面区域（无地址栏），不需要任何权限、Burp 最小化也能用。",
                "inputSchema", Json.obj("type", "object", "properties", props(
                        "url", Json.obj("type", "string", "description", "要打开的 URL（必填，含 http:// 或 https://）"),
                        "mode", Json.obj("type", "string", "enum", Json.arr("window", "page"), "description", "window（默认）：真实可见浏览器窗口截图，含 URL 地址栏/标签栏/弹窗，需要 macOS 屏幕录制权限；page：无头纯页面截图（CDP），无地址栏、无需权限"),
                        "method", Json.obj("type", "string", "enum", Json.arr("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS"), "description", "导航请求方法，默认 GET。POST 等会真实以该方法发起导航（不是 fetch/XHR，地址栏和页面就是该请求的响应）；GET/HEAD 不能带 body"),
                        "body", Json.obj("description", "请求体（配合 method=POST/PUT/PATCH/DELETE）：字符串原样发送；对象/数组会序列化为 JSON 并自动补 Content-Type: application/json"),
                        "cookies", Json.obj("description", "随请求发送的 Cookie：\"a=1; b=2\" 字符串、{\"a\":\"1\"} 对象或 [\"a=1\", ...] 列表。会写入浏览器 Cookie 存储（按 url 的域名），导航请求、页面 JS 与后续子请求都会带上"),
                        "headers", Json.obj("description", "额外 HTTP 请求头：对象 {\"X-Foo\":\"bar\"} 或 [\"X-Foo: bar\"] 列表，如 {\"Authorization\":\"Bearer ...\"}；GET 走 Network.setExtraHTTPHeaders，非 GET 合并进导航请求"),
                        "settle_ms", Json.obj("type", "integer", "description", "load 事件后再等待的毫秒数（让异步 JS 跑完），默认 400"),
                        "timeout_ms", Json.obj("type", "integer", "description", "页面加载超时（毫秒），默认 20000"),
                        "max_width", Json.obj("type", "integer", "description", "输出图片最大宽度（像素），默认 3200（保留 Retina 2x 原生像素，不再缩小；设 0 表示不限制）"),
                        "save_path", Json.obj("type", "string", "description", "PNG 保存路径（绝对路径，或相对于输出目录 " + outDir() + "）；默认自动命名"),
                        "label", Json.obj("type", "string", "description", "自动文件名里的标签（可选，如 \"xss-proof\"）"),
                        "return_image", Json.obj("type", "boolean", "description", "是否在结果中内联图片，默认 true")),
                        "required", Json.arr("url"))));

        tools.add(Json.obj(
                "name", "burp_editor_scroll",
                "description", "滚动 Burp Repeater 当前标签页的请求/响应文本编辑器（美化/Raw 文本视图），让长请求包/响应包里的关键内容进入可视区后再用 burp_screenshot 截图。纯进程内 Swing 操作（JViewport/caret/selection），不需要任何系统权限或屏幕控制权限；窗口最小化/后台同样有效。用法一（Agent 控制滚动距离）：delta_lines（正数向下/负数向上，行）、delta_pages（页，可小数）、delta_pixels（像素），或绝对位置 top_line（1 起的顶行号）/ percent（0–1）。用法二（关键词自动定位）：text 关键词（可 regex / case_sensitive），滚动到匹配处（align: top|center|bottom，默认 center；highlight:true 选中高亮文本）；多处匹配时默认命中第 1 处并在返回里列出全部匹配（行/列/片段），可用 occurrence（从 1 起，负数表示倒数）指定某一处，或 next:true 依次跳到下一处（到最后会回到第 1 处并提示）。也可用 line（1 起行号）或 offset（字符偏移）定位。返回滚动后视口顶/底行号、scroll_y/scroll_x 与匹配详情。",
                "inputSchema", Json.obj("type", "object", "properties", props(
                        "pane", Json.obj("type", "string", "enum", Json.arr("request", "response"), "description", "要滚动哪个编辑器：request 或 response，默认 response"),
                        "delta_lines", Json.obj("type", "integer", "description", "相对滚动：行数（正=向下，负=向上），滚动后顶行对齐到行首"),
                        "delta_pages", Json.obj("type", "number", "description", "相对滚动：页数（可小数，1 页 = 当前视口高度；正=向下）"),
                        "delta_pixels", Json.obj("type", "integer", "description", "相对滚动：像素数（正=向下，负=向上，可做微调）"),
                        "top_line", Json.obj("type", "integer", "description", "绝对位置：把第 N 行（1 起）放到视口最顶部"),
                        "percent", Json.obj("type", "number", "description", "绝对位置：0–1 的滚动比例（0=顶部，1=底部）"),
                        "text", Json.obj("type", "string", "description", "关键词/正则：滚动到匹配处（多处匹配默认第 1 处并在结果中列出全部匹配）"),
                        "regex", Json.obj("type", "boolean", "description", "text 是否按正则解释，默认 false（普通子串）"),
                        "case_sensitive", Json.obj("type", "boolean", "description", "text 是否区分大小写，默认 false"),
                        "occurrence", Json.obj("type", "integer", "description", "text 命中第几处：1 起；-1=最后一处，-2=倒数第二处"),
                        "next", Json.obj("type", "boolean", "description", "text 模式下跳到上一次命中之后的下一个匹配（循环回到第 1 处时返回提示）"),
                        "align", Json.obj("type", "string", "enum", Json.arr("top", "center", "bottom"), "description", "目标（text/line/offset）在视口中的对齐方式，默认 center"),
                        "highlight", Json.obj("type", "boolean", "description", "text 模式：选中匹配文本使其在截图中高亮；line 模式：选中整行"),
                        "line", Json.obj("type", "integer", "description", "定位到第 N 行（1 起）"),
                        "offset", Json.obj("type", "integer", "description", "定位到字符偏移（0 起）")))));

        return tools;
    }
}
