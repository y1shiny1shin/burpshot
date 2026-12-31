package burpshot;

import burp.api.montoya.MontoyaApi;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Captures real screenshots of pages rendered by Burp's own bundled Chromium.
 *
 * Burp's managed browser window exposes no DevTools port, so we launch the very same Chromium
 * binary (from Burp's burpbrowser/ directory) ourselves in headless mode with an ephemeral
 * debugging port, route it through Burp's running proxy listener (so the page load lands in Burp's
 * HTTP history), drive it over the Chrome DevTools Protocol (WebSocket + JSON-RPC) and grab
 * Page.captureScreenshot. Burp's patched Chromium requires the auth token printed on its
 * "DevTools listening on ws://... with token ..." log line as an x-burp-authorization header.
 */
public final class BurpBrowser {
    // Burp 自带 Chromium: "DevTools listening on ws://... with token <uuid>"；原生 Chromium/Chrome: 无 token 部分
    private static final Pattern DEVTOOLS_LINE = Pattern.compile("DevTools listening on (ws://\\S+)(?: with token (\\S+))?");
    private final MontoyaApi api;

    public BurpBrowser(MontoyaApi api) {
        this.api = api;
    }

    public static final class Result {
        public byte[] png;
        public int width, height;
        public String title = "";
        public String finalUrl = "";
        public final List<Map<String, Object>> dialogs = new ArrayList<>();
        public int proxyPort; // 0 = direct (no running Burp proxy listener found)
        public String browserBinary = "";
        public long elapsedMs;
        public boolean dialogVisibleInShot;
        public boolean windowMode;
    }

    /** Navigation request options shared by page mode and window mode. */
    public static final class NavOpts {
        public String method = "GET";
        public byte[] body; // null = no body; only allowed for non-GET/HEAD
        public Map<String, String> headers = new LinkedHashMap<>();
        public Map<String, String> cookies = new LinkedHashMap<>();

        public boolean isGet() {
            return method == null || method.trim().isEmpty() || "GET".equalsIgnoreCase(method.trim());
        }
    }

    public static final String SCREEN_PERMISSION_HINT =
            "窗口级浏览器截图需要 macOS「屏幕录制」权限：打开 系统设置 → 隐私与安全性 → 录屏与系统录音，"
                    + "勾选运行 Burp 的应用（Burp Suite Professional；若 Burp 从终端/Claude 启动则勾选对应终端应用），然后重启该应用再试；"
                    + "也可以给 burp_browser_screenshot 传 mode:\"page\" 获取不含地址栏的纯页面截图（无需权限）。";

    // ------------------------------------------------------------------ discovery

    private static long parseVersion(String s) {
        try {
            String[] parts = s.trim().split("\\.");
            long v = 0;
            for (int i = 0; i < 3 && i < parts.length; i++) v = v * 10000 + Long.parseLong(parts[i].replaceAll("[^0-9].*$", ""));
            return v;
        } catch (Exception e) {
            return -1;
        }
    }

    private static void addBurpAppRoots(List<File> roots, File appDir) {
        if (appDir == null) return;
        roots.add(new File(appDir, "Contents/Resources/app/burpbrowser"));
        roots.add(new File(appDir, "burpbrowser"));
    }

    /** Locates Burp's bundled Chromium binary (burpbrowser/<ver>/Chromium.app/.../Chromium). */
    public static String findChromiumBinary() {
        String override = System.getProperty("burpshot.chromium");
        if (override == null || override.trim().isEmpty()) override = System.getenv("BURPSHOT_CHROMIUM");
        if (override != null && !override.trim().isEmpty()) {
            File f = new File(override.trim());
            if (f.isFile() && f.canExecute()) return f.getAbsolutePath();
        }
        List<File> roots = new ArrayList<>();
        // Burp's own working directory / classpath (burpsuite_pro.jar lives next to burpbrowser/)
        try {
            File cwd = new File(System.getProperty("user.dir", "."));
            addBurpAppRoots(roots, cwd);
            String cp = System.getProperty("java.class.path", "");
            for (String entry : cp.split(File.pathSeparator)) {
                if (entry.toLowerCase(Locale.ROOT).endsWith("burpsuite_pro.jar")) {
                    File jar = new File(entry);
                    if (jar.isAbsolute()) addBurpAppRoots(roots, jar.getParentFile());
                    else addBurpAppRoots(roots, new File(cwd, entry).getParentFile());
                }
            }
        } catch (Throwable ignored) {}
        roots.add(new File("/Applications/Burp Suite Professional.app/Contents/Resources/app/burpbrowser"));
        roots.add(new File("/Applications/Burp Suite Community Edition.app/Contents/Resources/app/burpbrowser"));
        // Linux 常见安装位置（另外 user.dir / classpath 推导通常已覆盖：Burp 在安装目录内启动）
        roots.add(new File("/opt/BurpSuitePro/burpbrowser"));
        roots.add(new File("/opt/burpsuite/burpbrowser"));
        roots.add(new File("/opt/burpsuite_pro/burpbrowser"));
        roots.add(new File(System.getProperty("user.home", "."), "BurpSuitePro/burpbrowser"));
        try {
            File apps = new File("/Applications");
            File[] list = apps.listFiles();
            if (list != null) {
                for (File f : list) {
                    if (f.isDirectory() && f.getName().toLowerCase(Locale.ROOT).contains("burp")
                            && f.getName().endsWith(".app")) {
                        addBurpAppRoots(roots, f);
                    }
                }
            }
        } catch (Throwable ignored) {}

        String best = null;
        long bestVer = -1;
        for (File root : roots) {
            File[] vers = root.listFiles();
            if (vers == null) continue;
            for (File v : vers) {
                if (!v.isDirectory()) continue;
                File bin = findChromiumUnder(v, 0);
                if (bin == null) continue;
                long ver = parseVersion(v.getName());
                if (ver > bestVer) { bestVer = ver; best = bin.getAbsolutePath(); }
            }
        }
        return best;
    }

    /** Relative locations of the Chromium executable inside one burpbrowser/<version> directory. */
    private static final String[] REL_BIN_PATHS = {
            "Chromium.app/Contents/MacOS/Chromium", // macOS
            "chrome-linux/chrome",                   // Linux (常见布局)
            "chrome-linux64/chrome",
            "chrome", "chromium", "Chromium",
            "Chrome/chrome.exe", "chrome-win/chrome.exe", "chrome-win64/chrome.exe", // Windows（page 模式）
    };

    private static File findChromiumUnder(File dir, int depth) {
        for (String rel : REL_BIN_PATHS) {
            File b = new File(dir, rel);
            if (b.isFile() && b.canExecute()) return b;
        }
        if (depth >= 3) return null;
        File[] kids = dir.listFiles();
        if (kids == null) return null;
        java.util.Arrays.sort(kids, java.util.Comparator.comparing(File::getName));
        for (File k : kids) {
            if (!k.isDirectory()) continue;
            File b = findChromiumUnder(k, depth + 1);
            if (b != null) return b;
        }
        return null;
    }

    private static String chromiumVersion(String binaryPath) {
        try {
            // macOS: .../burpbrowser/<version>/Chromium.app/Contents/MacOS/Chromium
            // Linux: .../burpbrowser/<version>/chrome-linux/chrome （或其它布局）
            File f = new File(binaryPath).getAbsoluteFile();
            for (int i = 0; i < 6 && f != null; i++) {
                f = f.getParentFile();
                if (f == null) break;
                if (parseVersion(f.getName()) > 0) return f.getName();
            }
        } catch (Throwable ignored) {}
        return "143.0.0.0";
    }

    /** Port of the first running Burp Proxy listener (via Montoya project options export), or 0. */
    public int burpProxyPort() {
        try {
            String json = api.burpSuite().exportProjectOptionsAsJson();
            Object o = Json.parse(json);
            if (!(o instanceof Map)) return 0;
            Map<String, Object> root = Json.asObj(o);
            Map<String, Object> proxy = Json.optObj(root, "proxy");
            if (proxy == null) return 0;
            Object rl = proxy.get("request_listeners");
            if (!(rl instanceof List)) return 0;
            for (Object item : (List<?>) rl) {
                if (!(item instanceof Map)) continue;
                Map<String, Object> m = Json.asObj(item);
                if (!Json.bool(m, "running", false)) continue;
                int port = (int) Json.num(m, "listener_port", 0);
                if (port > 0) return port;
            }
        } catch (Throwable ignored) {}
        return 0;
    }

    // ------------------------------------------------------------------ CDP session

    private static final class Cdp {
        final CdpWs ws;
        int nextId = 0;
        final Deque<Map<String, Object>> events = new ArrayDeque<>();

        Cdp(CdpWs ws) { this.ws = ws; }

        Map<String, Object> call(String method, Map<String, Object> params, int timeoutMs) throws IOException {
            int id = ++nextId;
            ws.setSoTimeout(Math.max(200, timeoutMs));
            ws.sendText(Json.stringify(Json.obj("id", id, "method", method, "params", params == null ? Json.obj() : params)));
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (true) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) throw new SocketTimeoutException("CDP call timed out: " + method);
                Map<String, Object> msg;
                try {
                    msg = Json.asObj(Json.parse(ws.readText()));
                } catch (SocketTimeoutException ste) {
                    continue;
                }
                Object mid = msg.get("id");
                if (mid != null && Json.num(msg, "id", -1) == id) {
                    Map<String, Object> err = Json.optObj(msg, "error");
                    if (err != null) throw new IOException("CDP error in " + method + ": " + Json.str(err, "message", String.valueOf(err)));
                    Map<String, Object> res = Json.optObj(msg, "result");
                    return res == null ? new LinkedHashMap<>() : res;
                }
                if (msg.get("method") != null) {
                    events.addLast(msg);
                    if (events.size() > 500) events.removeFirst();
                }
            }
        }

        /** Sends a CDP command without waiting for its response (late responses are dropped by call()). */
        void send(String method, Map<String, Object> params) throws IOException {
            int id = ++nextId;
            ws.sendText(Json.stringify(Json.obj("id", id, "method", method, "params", params == null ? Json.obj() : params)));
        }

        /** Returns the next queued/incoming event, or null if none arrives within timeoutMs. */
        Map<String, Object> nextEvent(int timeoutMs) throws IOException {
            if (!events.isEmpty()) return events.pollFirst();
            ws.setSoTimeout(Math.max(1, timeoutMs));
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (true) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) return null;
                try {
                    ws.setSoTimeout((int) Math.max(1, remaining));
                    Map<String, Object> msg = Json.asObj(Json.parse(ws.readText()));
                    if (msg.get("method") != null) return msg;
                } catch (SocketTimeoutException ste) {
                    return null;
                }
            }
        }
    }

    private static List<Object> httpJsonList(String host, int port, String token) throws IOException {
        URL u = new URL("http://" + host + ":" + port + "/json/list");
        HttpURLConnection c = (HttpURLConnection) u.openConnection();
        c.setConnectTimeout(5000);
        c.setReadTimeout(5000);
        if (token != null) c.setRequestProperty("x-burp-authorization", token);
        try {
            if (c.getResponseCode() != 200) throw new IOException("CDP /json/list HTTP " + c.getResponseCode());
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try (java.io.InputStream in = c.getInputStream()) {
                byte[] buf = new byte[8192];
                int r;
                while ((r = in.read(buf)) > 0) bos.write(buf, 0, r);
            }
            Object parsed = Json.parse(new String(bos.toByteArray(), StandardCharsets.UTF_8));
            if (!(parsed instanceof List)) throw new IOException("Unexpected /json/list response");
            @SuppressWarnings("unchecked") List<Object> l = (List<Object>) parsed;
            return l;
        } finally {
            c.disconnect();
        }
    }

    private static String evalString(Cdp cdp, String expr) {
        try {
            Map<String, Object> r = cdp.call("Runtime.evaluate", Json.obj("expression", expr, "returnByValue", true), 5000);
            Map<String, Object> res = Json.optObj(r, "result");
            if (res == null) return "";
            Object v = res.get("value");
            return v == null ? "" : String.valueOf(v);
        } catch (Exception e) {
            return "";
        }
    }

    private static void handleEvent(Cdp cdp, Map<String, Object> ev, Result result) {
        String method = Json.str(ev, "method", "");
        if ("Page.javascriptDialogOpening".equals(method)) {
            Map<String, Object> p = Json.optObj(ev, "params");
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("type", p == null ? "alert" : Json.str(p, "type", "alert"));
            d.put("message", p == null ? "" : Json.str(p, "message", ""));
            result.dialogs.add(d);
            try {
                cdp.call("Page.handleJavaScriptDialog", Json.obj("accept", true), 5000);
            } catch (Exception ignored) {}
        }
    }

    // ------------------------------------------------------------------ navigation (shared by both modes)

    private static String urlOrigin(String url) {
        try {
            java.net.URI u = java.net.URI.create(url);
            String scheme = u.getScheme() == null ? "http" : u.getScheme();
            String host = u.getHost();
            if (host == null) return url;
            int port = u.getPort();
            return scheme + "://" + host + (port > 0 ? ":" + port : "");
        } catch (Exception e) {
            return url;
        }
    }

    /**
     * Prepares the navigation request (before Page.navigate) for both capture modes:
     *  - cookies are stored in the browser cookie jar for the target origin (Network.setCookie);
     *  - GET: custom headers go through Network.setExtraHTTPHeaders, then plain Page.navigate;
     *  - non-GET (POST/PUT/PATCH/DELETE/...): CDP has no "navigate with body" call, so enable the
     *    Fetch domain at Request stage and rewrite the document request when it is paused
     *    (see handleFetchPaused): real method + postData + merged headers, then continue it.
     */
    private static void prepareNavigation(Cdp cdp, String url, NavOpts nav) throws Exception {
        cdp.call("Network.enable", null, 5000);
        Map<String, String> headers = new LinkedHashMap<>();
        if (nav != null && nav.headers != null) headers.putAll(nav.headers);
        if (nav != null && nav.cookies != null && !nav.cookies.isEmpty()) {
            String origin = urlOrigin(url);
            StringBuilder fallback = new StringBuilder();
            int failed = 0;
            for (Map.Entry<String, String> c : nav.cookies.entrySet()) {
                String val = c.getValue() == null ? "" : c.getValue();
                Map<String, Object> p = Json.obj("name", c.getKey(), "value", val, "url", origin, "path", "/");
                try {
                    cdp.call("Network.setCookie", p, 5000);
                } catch (Exception e) {
                    failed++;
                    if (fallback.length() > 0) fallback.append("; ");
                    fallback.append(c.getKey()).append('=').append(val);
                }
            }
            if (failed > 0) {
                boolean hasCookie = false;
                for (String k : headers.keySet()) if ("cookie".equalsIgnoreCase(k)) hasCookie = true;
                if (!hasCookie) headers.put("Cookie", fallback.toString());
            }
        }
        if (nav == null || nav.isGet()) {
            if (!headers.isEmpty()) {
                Map<String, Object> h = new LinkedHashMap<>();
                h.putAll(headers);
                cdp.call("Network.setExtraHTTPHeaders", Json.obj("headers", h), 5000);
            }
            return;
        }
        // Keep the effective headers on nav so handleFetchPaused can merge them into the paused request.
        if (nav.headers == null) nav.headers = new LinkedHashMap<>();
        nav.headers.clear();
        nav.headers.putAll(headers);
        Map<String, Object> pattern = Json.obj("urlPattern", "*", "requestStage", "Request");
        cdp.call("Fetch.enable", Json.obj("patterns", java.util.Arrays.asList(pattern)), 5000);
    }

    /**
     * Handles a Fetch.requestPaused event: continues non-document requests untouched; for the
     * document navigation request of a non-GET navigation, continues it with the configured method,
     * body (base64 postData) and merged headers. Returns true if it was the document request.
     */
    private static boolean handleFetchPaused(Cdp cdp, Map<String, Object> ev, NavOpts nav) throws IOException {
        Map<String, Object> p = Json.optObj(ev, "params");
        if (p == null) return false;
        String requestId = Json.str(p, "requestId", null);
        if (requestId == null) return false;
        Map<String, Object> req = Json.optObj(p, "request");
        String resourceType = Json.str(p, "resourceType", "");
        String reqUrl = req == null ? "" : Json.str(req, "url", "");
        boolean isDoc = "Document".equalsIgnoreCase(resourceType) && (reqUrl.startsWith("http://") || reqUrl.startsWith("https://"));
        Map<String, Object> cont = new LinkedHashMap<>();
        cont.put("requestId", requestId);
        if (isDoc && nav != null && !nav.isGet()) {
            // Merge original request headers with custom headers (case-insensitive override).
            LinkedHashMap<String, String[]> merged = new LinkedHashMap<>(); // lower name -> {name, value}
            Map<String, Object> orig = req == null ? null : Json.optObj(req, "headers");
            if (orig != null) {
                for (Map.Entry<String, Object> e : orig.entrySet()) {
                    String k = e.getKey();
                    if (e.getValue() == null || k.startsWith(":")) continue;
                    if ("content-length".equalsIgnoreCase(k)) continue; // recomputed from postData below
                    merged.put(k.toLowerCase(Locale.ROOT), new String[]{k, String.valueOf(e.getValue())});
                }
            }
            if (nav.headers != null) {
                for (Map.Entry<String, String> e : nav.headers.entrySet()) {
                    if (e.getValue() == null) continue;
                    if ("content-length".equalsIgnoreCase(e.getKey())) continue;
                    merged.put(e.getKey().toLowerCase(Locale.ROOT), new String[]{e.getKey(), e.getValue()});
                }
            }
            // NOTE: Content-Length must NOT be set here — Chrome rejects it as an unsafe header;
            // it is derived automatically from postData when the request is sent.
            List<Object> hdrList = new ArrayList<>();
            for (String[] kv : merged.values()) hdrList.add(Json.obj("name", kv[0], "value", kv[1]));
            cont.put("method", nav.method.trim().toUpperCase(Locale.ROOT));
            if (nav.body != null && nav.body.length > 0) {
                cont.put("postData", Base64.getEncoder().encodeToString(nav.body));
            }
            cont.put("headers", hdrList);
        }
        cdp.call("Fetch.continueRequest", cont, 8000);
        return isDoc;
    }

    // ------------------------------------------------------------------ capture

    public Result capture(String url, int width, int height, double dsf, boolean fullPage, long settleMs, long timeoutMs, NavOpts nav) throws Exception {
        long t0 = System.currentTimeMillis();
        String bin = findChromiumBinary();
        if (bin == null) {
            throw new IllegalStateException("未找到 Burp 自带的 Chromium（burpbrowser 目录）；可用环境变量 BURPSHOT_CHROMIUM 指定 Chromium 可执行文件路径");
        }
        int proxyPort = burpProxyPort();
        Path tmp = Files.createTempDirectory("burpshot-browser-");
        Process proc = null;
        CdpWs ws = null;
        Result result = new Result();
        try {
            String ver = chromiumVersion(bin);
            String major = ver.split("\\.")[0];
            String ua = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/" + major + ".0.0.0 Safari/537.36";
            List<String> cmd = new ArrayList<>();
            cmd.add(bin);
            cmd.add("--headless=new");
            cmd.add("--remote-debugging-port=0");
            cmd.add("--user-data-dir=" + tmp.resolve("profile"));
            String osName = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            if (osName.contains("linux")) {
                // 无头 Linux 服务器/容器常见要求：关闭 Chromium 沙箱；/dev/shm 太小会导致崩溃
                cmd.add("--no-sandbox");
                cmd.add("--disable-setuid-sandbox");
                cmd.add("--disable-dev-shm-usage");
            }
            cmd.add("--no-first-run");
            cmd.add("--no-default-browser-check");
            cmd.add("--disable-background-networking");
            cmd.add("--disable-default-apps");
            cmd.add("--disable-sync");
            cmd.add("--disable-breakpad");
            cmd.add("--disable-crash-reporter");
            cmd.add("--disable-features=Translate,BackForwardCache,msEdgeIdentity");
            cmd.add("--ignore-certificate-errors");
            cmd.add("--window-size=" + width + "," + height);
            cmd.add("--user-agent=" + ua);
            if (proxyPort > 0) {
                cmd.add("--proxy-server=http://127.0.0.1:" + proxyPort);
                cmd.add("--proxy-bypass-list=<-loopback>"); // also proxy loopback targets, like Burp's browser
            }
            cmd.add("about:blank");

            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            proc = pb.start();
            final Process fproc = proc;

            final Object lock = new Object();
            final String[] announce = new String[2];
            final StringBuilder logTail = new StringBuilder();
            Thread reader = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(fproc.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        Matcher m = DEVTOOLS_LINE.matcher(line);
                        if (m.find()) {
                            synchronized (lock) {
                                announce[0] = m.group(1);
                                announce[1] = m.group(2);
                                lock.notifyAll();
                            }
                        } else if (!line.isEmpty()) {
                            synchronized (logTail) {
                                logTail.append(line).append('\n');
                                if (logTail.length() > 4000) logTail.delete(0, logTail.length() - 4000);
                            }
                        }
                    }
                } catch (IOException ignored) {}
            }, "burpshot-browser-log");
            reader.setDaemon(true);
            reader.start();

            long startDeadline = System.currentTimeMillis() + Math.min(timeoutMs, 20000);
            synchronized (lock) {
                while (announce[0] == null && System.currentTimeMillis() < startDeadline && proc.isAlive()) {
                    lock.wait(200);
                }
            }
            if (announce[0] == null) {
                String tail;
                synchronized (logTail) { tail = logTail.toString(); }
                throw new IllegalStateException("Burp 内置 Chromium 未在限定时间内开启 DevTools 调试端口（可能被系统策略阻止、启动失败，或无法以无头模式运行）。" + (tail.isEmpty() ? "" : " 日志: " + tail.substring(Math.max(0, tail.length() - 400))));
            }
            java.net.URI wsUri = java.net.URI.create(announce[0]);
            String host = wsUri.getHost();
            int port = wsUri.getPort();
            String token = announce[1];

            List<Object> targets = httpJsonList(host, port, token);
            String pageWs = null;
            for (Object t : targets) {
                if (!(t instanceof Map)) continue;
                Map<String, Object> m = Json.asObj(t);
                if ("page".equals(Json.str(m, "type", ""))) {
                    pageWs = Json.str(m, "webSocketDebuggerUrl", null);
                    if (pageWs != null) break;
                }
            }
            if (pageWs == null) throw new IllegalStateException("未找到可用的浏览器页面 target");

            Map<String, String> wsHeaders = new LinkedHashMap<>();
            if (token != null && !token.isEmpty()) wsHeaders.put("x-burp-authorization", token);
            ws = CdpWs.connect(pageWs, wsHeaders, (int) Math.min(timeoutMs, 15000));
            Cdp cdp = new Cdp(ws);

            cdp.call("Page.enable", null, 5000);
            cdp.call("Runtime.enable", null, 5000);
            prepareNavigation(cdp, url, nav);
            cdp.call("Emulation.setDeviceMetricsOverride",
                    Json.obj("width", width, "height", height, "deviceScaleFactor", dsf, "mobile", false), 5000);
            if (nav != null && !nav.isGet()) {
                // Non-GET: the document request is paused by Fetch, so Page.navigate's response only
                // arrives after we continue it. Send it fire-and-forget and let the event loop below
                // handle Fetch.requestPaused -> Fetch.continueRequest.
                cdp.send("Page.navigate", Json.obj("url", url));
            } else {
                cdp.call("Page.navigate", Json.obj("url", url), 8000);
            }

            boolean loaded = false;
            boolean fetchResolved = nav == null || nav.isGet();
            long loadDeadline = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < loadDeadline) {
                Map<String, Object> ev = cdp.nextEvent(200);
                if (ev == null) {
                    if (!proc.isAlive()) break;
                    continue;
                }
                if ("Fetch.requestPaused".equals(ev.get("method"))) {
                    if (!fetchResolved) {
                        try {
                            if (handleFetchPaused(cdp, ev, nav)) {
                                fetchResolved = true;
                                try { cdp.call("Fetch.disable", null, 5000); } catch (Exception ignored) {}
                            }
                        } catch (Exception e) {
                            throw new IllegalStateException("POST 导航请求改写失败: " + e.getMessage());
                        }
                    }
                    continue;
                }
                handleEvent(cdp, ev, result);
                if ("Page.loadEventFired".equals(ev.get("method"))) { loaded = true; break; }
            }
            long settleEnd = System.currentTimeMillis() + Math.max(0, settleMs);
            while (System.currentTimeMillis() < settleEnd) {
                Map<String, Object> ev = cdp.nextEvent(100);
                if (ev == null) continue;
                if ("Fetch.requestPaused".equals(ev.get("method"))) {
                    if (!fetchResolved) {
                        try {
                            if (handleFetchPaused(cdp, ev, nav)) {
                                fetchResolved = true;
                                try { cdp.call("Fetch.disable", null, 5000); } catch (Exception ignored) {}
                            }
                        } catch (Exception ignored) {}
                    }
                    continue;
                }
                handleEvent(cdp, ev, result);
            }
            if (!loaded) {
                throw new IllegalStateException("页面加载超时（" + timeoutMs + " ms）。若 Burp 代理开启了拦截（Intercept），请先关闭拦截；也可能是目标不可达。");
            }

            result.title = evalString(cdp, "document.title");
            result.finalUrl = evalString(cdp, "location.href");

            Map<String, Object> shotParams = Json.obj("format", "png");
            if (fullPage) {
                try {
                    Map<String, Object> metrics = cdp.call("Page.getLayoutMetrics", null, 5000);
                    Map<String, Object> css = Json.optObj(metrics, "cssContentSize");
                    if (css == null) css = Json.optObj(metrics, "contentSize");
                    if (css != null) {
                        double w = Json.dbl(css, "width", width);
                        double h = Math.min(Json.dbl(css, "height", height), 16000.0);
                        shotParams.put("clip", Json.obj("x", 0, "y", 0, "width", w, "height", h, "scale", 1));
                        shotParams.put("captureBeyondViewport", true);
                    }
                } catch (Exception ignored) {}
            }
            Map<String, Object> shot = cdp.call("Page.captureScreenshot", shotParams, (int) Math.max(10000, timeoutMs));
            String b64 = Json.str(shot, "data", null);
            if (b64 == null || b64.isEmpty()) throw new IllegalStateException("Page.captureScreenshot 未返回图片数据");
            result.png = Base64.getDecoder().decode(b64);
            int[] dims = pngSize(result.png);
            result.width = dims[0];
            result.height = dims[1];
            result.proxyPort = proxyPort;
            result.browserBinary = bin;
            result.elapsedMs = System.currentTimeMillis() - t0;
            return result;
        } finally {
            if (ws != null) ws.close();
            if (proc != null) {
                try {
                    proc.destroy();
                    if (!proc.waitFor(1500, TimeUnit.MILLISECONDS)) {
                        proc.destroyForcibly();
                        proc.waitFor(2000, TimeUnit.MILLISECONDS);
                    }
                } catch (Throwable ignored) {}
            }
            deleteRecursively(tmp);
        }
    }

    private static void deleteRecursively(Path dir) {
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
            });
        } catch (Throwable ignored) {}
    }

    // ------------------------------------------------------------------ headed window capture (macOS)

    /**
     * Window mode: launches Burp's bundled Chromium as a REAL visible window (tab strip + URL bar),
     * navigates via CDP, then captures the actual macOS window (and any JS dialog window) with
     * `screencapture -l<windowid>` located through CoreGraphics. Requires Screen Recording permission.
     */
    public Result captureWindow(String url, int winW, int winH, long settleMs, long timeoutMs, NavOpts nav) throws Exception {
        long t0 = System.currentTimeMillis();
        if (!MacWindows.available()) {
            throw new IllegalStateException("窗口级浏览器截图目前仅支持 macOS（依赖 CoreGraphics 与 screencapture）；可传 mode:\"page\" 获取纯页面截图。");
        }
        if (!MacWindows.preflight()) throw new IllegalStateException(SCREEN_PERMISSION_HINT);
        String bin = findChromiumBinary();
        if (bin == null) throw new IllegalStateException("未找到 Burp 自带的 Chromium（burpbrowser 目录）；可用环境变量 BURPSHOT_CHROMIUM 指定 Chromium 可执行文件路径");
        int proxyPort = burpProxyPort();
        Path tmp = Files.createTempDirectory("burpshot-browser-win-");
        Process proc = null;
        CdpWs ws = null;
        Result result = new Result();
        result.windowMode = true;
        try {
            String ver = chromiumVersion(bin);
            String major = ver.split("\\.")[0];
            String ua = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/" + major + ".0.0.0 Safari/537.36";
            List<String> cmd = new ArrayList<>();
            cmd.add(bin);
            cmd.add("--remote-debugging-port=0");
            cmd.add("--user-data-dir=" + tmp.resolve("profile"));
            cmd.add("--no-first-run");
            cmd.add("--no-default-browser-check");
            cmd.add("--disable-session-crashed-bubble");
            cmd.add("--disable-background-networking");
            cmd.add("--disable-default-apps");
            cmd.add("--disable-sync");
            cmd.add("--disable-breakpad");
            cmd.add("--disable-crash-reporter");
            cmd.add("--ignore-certificate-errors");
            cmd.add("--window-size=" + winW + "," + winH);
            cmd.add("--window-position=60,40");
            cmd.add("--user-agent=" + ua);
            if (proxyPort > 0) {
                cmd.add("--proxy-server=http://127.0.0.1:" + proxyPort);
                cmd.add("--proxy-bypass-list=<-loopback>");
            }
            cmd.add("about:blank");

            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            proc = pb.start();
            final Process fproc = proc;

            final Object lock = new Object();
            final String[] announce = new String[2];
            final StringBuilder logTail = new StringBuilder();
            Thread reader = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(fproc.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        Matcher m = DEVTOOLS_LINE.matcher(line);
                        if (m.find()) {
                            synchronized (lock) {
                                announce[0] = m.group(1);
                                announce[1] = m.group(2);
                                lock.notifyAll();
                            }
                        } else if (!line.isEmpty()) {
                            synchronized (logTail) {
                                logTail.append(line).append('\n');
                                if (logTail.length() > 4000) logTail.delete(0, logTail.length() - 4000);
                            }
                        }
                    }
                } catch (IOException ignored) {}
            }, "burpshot-browser-log");
            reader.setDaemon(true);
            reader.start();

            long startDeadline = System.currentTimeMillis() + Math.min(timeoutMs, 20000);
            synchronized (lock) {
                while (announce[0] == null && System.currentTimeMillis() < startDeadline && proc.isAlive()) lock.wait(200);
            }
            if (announce[0] == null) {
                throw new IllegalStateException("Burp 内置 Chromium 未在限定时间内开启 DevTools 调试端口（可能未能启动窗口）。");
            }
            java.net.URI wsUri = java.net.URI.create(announce[0]);
            String host = wsUri.getHost();
            int port = wsUri.getPort();
            String token = announce[1];

            List<Object> targets = httpJsonList(host, port, token);
            String pageWs = null;
            for (Object t : targets) {
                if (!(t instanceof Map)) continue;
                Map<String, Object> m = Json.asObj(t);
                if ("page".equals(Json.str(m, "type", ""))) {
                    pageWs = Json.str(m, "webSocketDebuggerUrl", null);
                    if (pageWs != null) break;
                }
            }
            if (pageWs == null) throw new IllegalStateException("未找到可用的浏览器页面 target");

            Map<String, String> wsHeaders = new LinkedHashMap<>();
            if (token != null && !token.isEmpty()) wsHeaders.put("x-burp-authorization", token);
            ws = CdpWs.connect(pageWs, wsHeaders, (int) Math.min(timeoutMs, 15000));
            Cdp cdp = new Cdp(ws);

            cdp.call("Page.enable", null, 5000);
            cdp.call("Runtime.enable", null, 5000);
            try { cdp.call("Page.bringToFront", null, 3000); } catch (Exception ignored) {}
            prepareNavigation(cdp, url, nav);
            if (nav != null && !nav.isGet()) {
                // Non-GET: paused by Fetch — don't wait for Page.navigate's response, handle
                // Fetch.requestPaused in the event loop below.
                cdp.send("Page.navigate", Json.obj("url", url));
            } else {
                cdp.call("Page.navigate", Json.obj("url", url), 8000);
            }

            byte[] dialogShot = null;
            String captureError = null;
            boolean loaded = false;
            boolean fetchResolved = nav == null || nav.isGet();
            long loadDeadline = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < loadDeadline) {
                Map<String, Object> ev = cdp.nextEvent(200);
                if (ev == null) {
                    if (!proc.isAlive()) break;
                    continue;
                }
                String evMethod = Json.str(ev, "method", "");
                if ("Fetch.requestPaused".equals(evMethod)) {
                    if (!fetchResolved) {
                        try {
                            if (handleFetchPaused(cdp, ev, nav)) {
                                fetchResolved = true;
                                try { cdp.call("Fetch.disable", null, 5000); } catch (Exception ignored) {}
                            }
                        } catch (Exception e) {
                            throw new IllegalStateException("非 GET 导航请求改写失败: " + e.getMessage());
                        }
                    }
                    continue;
                }
                if ("Page.javascriptDialogOpening".equals(evMethod)) {
                    recordDialog(ev, result);
                    try {
                        byte[] shot = captureDialogState(proc, cdp, tmp);
                        if (dialogShot == null) dialogShot = shot;
                    } catch (Exception e) {
                        captureError = e.getMessage();
                    }
                    try { cdp.call("Page.handleJavaScriptDialog", Json.obj("accept", true), 5000); } catch (Exception ignored) {}
                    continue;
                }
                if ("Page.loadEventFired".equals(evMethod)) { loaded = true; break; }
            }
            long settleEnd = System.currentTimeMillis() + Math.max(0, settleMs);
            while (System.currentTimeMillis() < settleEnd) {
                Map<String, Object> ev = cdp.nextEvent(100);
                if (ev == null) continue;
                if ("Fetch.requestPaused".equals(ev.get("method"))) {
                    if (!fetchResolved) {
                        try {
                            if (handleFetchPaused(cdp, ev, nav)) {
                                fetchResolved = true;
                                try { cdp.call("Fetch.disable", null, 5000); } catch (Exception ignored) {}
                            }
                        } catch (Exception ignored) {}
                    }
                    continue;
                }
                if ("Page.javascriptDialogOpening".equals(Json.str(ev, "method", ""))) {
                    recordDialog(ev, result);
                    try {
                        byte[] shot = captureDialogState(proc, cdp, tmp);
                        if (dialogShot == null) dialogShot = shot;
                    } catch (Exception e) {
                        captureError = e.getMessage();
                    }
                    try { cdp.call("Page.handleJavaScriptDialog", Json.obj("accept", true), 5000); } catch (Exception ignored) {}
                }
            }
            if (!loaded) {
                throw new IllegalStateException("页面加载超时（" + timeoutMs + " ms）。若 Burp 代理开启了拦截（Intercept），请先关闭拦截；也可能是目标不可达。");
            }
            result.title = evalString(cdp, "document.title");
            result.finalUrl = evalString(cdp, "location.href");

            byte[] finalShot = null;
            try {
                finalShot = captureCompositeWindow(proc.pid(), tmp, false);
            } catch (Exception e) {
                captureError = e.getMessage();
            }
            byte[] chosen = dialogShot != null ? dialogShot : finalShot;
            if (chosen == null) throw new IllegalStateException(captureError != null ? captureError : "窗口截图失败");
            result.dialogVisibleInShot = dialogShot != null;
            result.png = chosen;
            int[] dims = pngSize(result.png);
            result.width = dims[0];
            result.height = dims[1];
            result.proxyPort = proxyPort;
            result.browserBinary = bin;
            result.elapsedMs = System.currentTimeMillis() - t0;
            return result;
        } finally {
            if (ws != null) ws.close();
            if (proc != null) {
                try {
                    proc.destroy();
                    if (!proc.waitFor(1500, TimeUnit.MILLISECONDS)) {
                        proc.destroyForcibly();
                        proc.waitFor(2000, TimeUnit.MILLISECONDS);
                    }
                } catch (Throwable ignored) {}
            }
            deleteRecursively(tmp);
        }
    }

    private static void recordDialog(Map<String, Object> ev, Result result) {
        Map<String, Object> p = Json.optObj(ev, "params");
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("type", p == null ? "alert" : Json.str(p, "type", "alert"));
        d.put("message", p == null ? "" : Json.str(p, "message", ""));
        result.dialogs.add(d);
    }

    /**
     * Captures the browser's main CG window (and, if present, a separate JS dialog window composited
     * at its real on-screen offset) using `screencapture -l<windowid>`.
     */
    /**
     * Captures the whole browser window (real pixels, dialog included) while a JS dialog is open.
     *
     * Chrome's tab-modal dialog is drawn in a separate translucent window whose own backing store
     * only contains a downscaled "backdrop" snapshot of the browser — so per-window capture of the
     * dialog window is unusable. Instead we grab the composited on-screen rectangle of the main
     * window (screencapture -R) after bringing our window to the front; the OS window server
     * renders main window + dialog exactly as a human sees it. Falls back to the per-window
     * composite if region capture is unavailable.
     */
    private byte[] captureDialogState(Process proc, Cdp cdp, Path tmpDir) throws Exception {
        try { cdp.call("Page.bringToFront", null, 3000); } catch (Exception ignored) {}
        Thread.sleep(700); // let the dialog finish painting
        MacWindows.Win main = null;
        for (MacWindows.Win w : MacWindows.listWindowsForPid(proc.pid())) {
            if (w.layer != 0 || w.w < 200 || w.h < 150) continue;
            if (main == null || w.area() > main.area()) main = w;
        }
        if (main != null) {
            try {
                Path p = tmpDir.resolve("dialog-region-" + System.nanoTime() + ".png");
                byte[] png = screencaptureRegion(main, p, 15000);
                if (png != null && pngSize(png)[0] > 0) return png;
            } catch (Exception ignored) {
                // fall through to per-window composite
            }
        }
        return captureCompositeWindow(proc.pid(), tmpDir, true);
    }

    private static byte[] screencaptureRegion(MacWindows.Win win, Path outPng, int timeoutMs) throws Exception {
        Files.deleteIfExists(outPng);
        String rect = Math.round(win.x) + "," + Math.round(win.y) + "," + Math.round(win.w) + "," + Math.round(win.h);
        ProcessBuilder pb = new ProcessBuilder("screencapture", "-x", "-t", "png", "-R" + rect, outPng.toString());
        pb.redirectErrorStream(true);
        Process p = pb.start();
        ByteArrayOutputStream ob = new ByteArrayOutputStream();
        try (java.io.InputStream in = p.getInputStream()) {
            byte[] buf = new byte[4096];
            int r;
            while ((r = in.read(buf)) > 0) ob.write(buf, 0, r);
        }
        String output = new String(ob.toByteArray(), StandardCharsets.UTF_8).trim();
        if (!p.waitFor(Math.max(3000, timeoutMs), TimeUnit.MILLISECONDS)) {
            p.destroyForcibly();
            throw new IllegalStateException("screencapture -R 超时");
        }
        if (!Files.isRegularFile(outPng) || Files.size(outPng) < 512) {
            String low = output.toLowerCase(Locale.ROOT);
            if (low.contains("could not") || low.contains("permission") || !MacWindows.preflight()) {
                throw new IllegalStateException(SCREEN_PERMISSION_HINT);
            }
            throw new IllegalStateException("screencapture -R 失败: " + (output.isEmpty() ? "未生成图片文件" : output));
        }
        byte[] png = Files.readAllBytes(outPng);
        if (pngSize(png)[0] <= 0) throw new IllegalStateException("screencapture -R 输出不是有效 PNG");
        return png;
    }

    private byte[] captureCompositeWindow(long pid, Path tmpDir, boolean expectDialog) throws Exception {
        MacWindows.Win mainWin = null;
        MacWindows.Win dialogWin = null;
        List<MacWindows.Win> all = new ArrayList<>();
        for (int attempt = 0; attempt < 14; attempt++) {
            all = MacWindows.listWindowsForPid(pid);
            mainWin = null;
            dialogWin = null;
            for (MacWindows.Win w : all) {
                if (w.layer != 0 || w.w < 200 || w.h < 150) continue;
                if (mainWin == null || w.area() > mainWin.area()) mainWin = w;
            }
            if (mainWin != null) {
                for (MacWindows.Win w : all) {
                    if (w.id == mainWin.id || w.layer != 0 || !w.onscreen) continue;
                    if (w.w < 80 || w.h < 40) continue;
                    if (w.area() >= mainWin.area()) continue;
                    if (dialogWin == null || w.area() > dialogWin.area()) dialogWin = w;
                }
            }
            if (mainWin != null && mainWin.onscreen && (!expectDialog || dialogWin != null)) break;
            Thread.sleep(120);
        }
        if (mainWin == null) throw new IllegalStateException("未找到 Chromium 的主窗口（CoreGraphics 窗口列表为空）");
        if (expectDialog && dialogWin != null) {
            // Chrome 的标签页模态弹窗打开时有一段"主窗口快照 → 对话框"的形变动画；等它稳定后再截，
            // 否则截到的对话框窗口上半部分仍是缩小版浏览器窗口的过渡帧。
            Thread.sleep(900);
            List<MacWindows.Win> again = MacWindows.listWindowsForPid(pid);
            MacWindows.Win m2 = null, d2 = null;
            for (MacWindows.Win w : again) {
                if (w.layer != 0 || w.w < 200 || w.h < 150) continue;
                if (m2 == null || w.area() > m2.area()) m2 = w;
            }
            if (m2 != null) {
                for (MacWindows.Win w : again) {
                    if (w.id == m2.id || w.layer != 0 || !w.onscreen) continue;
                    if (w.w < 80 || w.h < 40 || w.area() >= m2.area()) continue;
                    if (d2 == null || w.area() > d2.area()) d2 = w;
                }
                mainWin = m2;
                dialogWin = d2;
            }
        }
        Path mainPngPath = tmpDir.resolve("main-" + System.nanoTime() + ".png");
        byte[] mainPng = screencaptureWindow(mainWin.id, mainPngPath, 15000);
        if (dialogWin == null) return mainPng;
        try {
            Path dlgPngPath = tmpDir.resolve("dialog-" + System.nanoTime() + ".png");
            byte[] dlgPng = null;
            // 连续两帧一致才用，避免截到对话框打开动画（主窗口快照 → 对话框形变）的中间帧
            for (int i = 0; i < 6; i++) {
                byte[] cur = screencaptureWindow(dialogWin.id, dlgPngPath, 15000);
                if (dlgPng != null && java.util.Arrays.equals(cur, dlgPng)) break;
                dlgPng = cur;
                if (i < 5) Thread.sleep(250);
            }
            if (dlgPng == null) return mainPng;
            return compositeWindows(mainPng, mainWin, dlgPng, dialogWin);
        } catch (Exception e) {
            return mainPng;
        }
    }

    private static byte[] screencaptureWindow(int winId, Path outPng, int timeoutMs) throws Exception {
        Files.deleteIfExists(outPng);
        ProcessBuilder pb = new ProcessBuilder("screencapture", "-x", "-o", "-t", "png", "-l" + winId, outPng.toString());
        pb.redirectErrorStream(true);
        Process p = pb.start();
        ByteArrayOutputStream ob = new ByteArrayOutputStream();
        try (java.io.InputStream in = p.getInputStream()) {
            byte[] buf = new byte[4096];
            int r;
            while ((r = in.read(buf)) > 0) ob.write(buf, 0, r);
        }
        String output = new String(ob.toByteArray(), StandardCharsets.UTF_8).trim();
        if (!p.waitFor(Math.max(3000, timeoutMs), TimeUnit.MILLISECONDS)) {
            p.destroyForcibly();
            throw new IllegalStateException("screencapture 超时");
        }
        if (!Files.isRegularFile(outPng) || Files.size(outPng) < 512) {
            String low = output.toLowerCase(Locale.ROOT);
            if (low.contains("could not create image") || low.contains("permission") || !MacWindows.preflight()) {
                throw new IllegalStateException(SCREEN_PERMISSION_HINT);
            }
            throw new IllegalStateException("screencapture 失败: " + (output.isEmpty() ? "未生成图片文件" : output));
        }
        byte[] png = Files.readAllBytes(outPng);
        if (pngSize(png)[0] <= 0) throw new IllegalStateException("screencapture 输出不是有效 PNG");
        return png;
    }

    /** Places the dialog-window screenshot onto the main-window screenshot at its real relative offset. */
    private static byte[] compositeWindows(byte[] mainPng, MacWindows.Win mainWin, byte[] dialogPng, MacWindows.Win dialogWin) {
        try {
            BufferedImage base = ImageIO.read(new ByteArrayInputStream(mainPng));
            BufferedImage dlg = ImageIO.read(new ByteArrayInputStream(dialogPng));
            if (base == null || dlg == null) return mainPng;
            double scale = base.getWidth() / Math.max(1.0, mainWin.w);
            int dx = (int) Math.round((dialogWin.x - mainWin.x) * scale);
            int dy = (int) Math.round((dialogWin.y - mainWin.y) * scale);
            int dw = (int) Math.round(dialogWin.w * scale);
            int dh = (int) Math.round(dialogWin.h * scale);
            BufferedImage out = new BufferedImage(base.getWidth(), base.getHeight(), BufferedImage.TYPE_INT_RGB);
            Graphics2D g = out.createGraphics();
            g.setColor(java.awt.Color.WHITE);
            g.fillRect(0, 0, out.getWidth(), out.getHeight());
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(base, 0, 0, null);
            g.drawImage(dlg, dx, dy, dw, dh, null);
            g.dispose();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            if (!ImageIO.write(out, "png", bos)) return mainPng;
            return bos.toByteArray();
        } catch (Throwable t) {
            return mainPng;
        }
    }

    // ------------------------------------------------------------------ PNG helpers

    public static int[] pngSize(byte[] data) {
        if (data != null && data.length >= 24 && data[0] == (byte) 0x89 && data[1] == 'P' && data[2] == 'N' && data[3] == 'G') {
            int w = ((data[16] & 0xff) << 24) | ((data[17] & 0xff) << 16) | ((data[18] & 0xff) << 8) | (data[19] & 0xff);
            int h = ((data[20] & 0xff) << 24) | ((data[21] & 0xff) << 16) | ((data[22] & 0xff) << 8) | (data[23] & 0xff);
            return new int[]{w, h};
        }
        return new int[]{0, 0};
    }

    /** Downscales a PNG so its width is at most maxWidth (no-op if already small enough). */
    public static byte[] scalePng(byte[] png, int maxWidth) {
        try {
            int[] dims = pngSize(png);
            if (dims[0] <= maxWidth || dims[0] <= 0) return png;
            BufferedImage src = ImageIO.read(new ByteArrayInputStream(png));
            if (src == null) return png;
            double ratio = (double) maxWidth / src.getWidth();
            int w = maxWidth;
            int h = Math.max(1, (int) Math.round(src.getHeight() * ratio));
            BufferedImage dst = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = dst.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.drawImage(src, 0, 0, w, h, null);
            g.dispose();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            if (!ImageIO.write(dst, "png", bos)) return png;
            return bos.toByteArray();
        } catch (Throwable t) {
            return png;
        }
    }
}
