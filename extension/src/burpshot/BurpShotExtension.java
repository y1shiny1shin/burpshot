package burpshot;

import burp.api.montoya.BurpExtension;
import burp.api.montoya.MontoyaApi;

import java.io.File;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * BurpShot — Burp Suite extension that bridges Burp's real UI and HTTP engine to a local MCP server.
 *
 * It starts a loopback-only HTTP server (default 127.0.0.1:17707) exposing:
 *   - raw HTTP sending through Burp's HTTP stack
 *   - named Repeater tabs with real UI "Send" + response capture
 *   - screenshots of Burp's real Swing window via offscreen printAll (works when minimized/covered)
 *   - Proxy HTTP history search
 *   - UI control (switch tool tabs / Repeater tabs, inspect component tree)
 */
public final class BurpShotExtension implements BurpExtension, BurpShotTab.Controller {
    public static final int DEFAULT_PORT = 17707;

    private MontoyaApi api;
    private SwingOps swing;
    private BurpShotApi routes;
    private MiniHttpServer server;
    private BurpShotTab tab;

    private volatile int desiredPort = DEFAULT_PORT;
    private volatile int boundPort = -1;
    private volatile String lastError = "";
    private String projectDir = "";

    @Override
    public void initialize(MontoyaApi api) {
        this.api = api;
        this.swing = new SwingOps(api);
        this.projectDir = detectProjectDir();
        try { api.extension().setName("BurpShot"); } catch (Throwable ignored) {}

        int initial = DEFAULT_PORT;
        String sysPort = System.getProperty("burpshot.port");
        if (sysPort != null) {
            try { initial = Integer.parseInt(sysPort.trim()); } catch (Exception ignored) {}
        } else {
            try {
                Integer saved = api.persistence().preferences().getInteger("burpshot.port");
                if (saved != null && saved >= 1024 && saved <= 65535) initial = saved;
            } catch (Throwable ignored) {}
        }
        this.desiredPort = initial;
        this.routes = new BurpShotApi(api, swing, initial);
        startServer(initial);

        try {
            this.tab = new BurpShotTab(api.userInterface(), this);
            api.userInterface().registerSuiteTab("BurpShot", tab.component());
        } catch (Throwable t) {
            api.logging().logToError("[BurpShot] failed to register suite tab: " + t);
        }
        api.extension().registerUnloadingHandler(this::unload);

        if (boundPort > 0) {
            String msg = "[BurpShot] MCP ready: http://127.0.0.1:" + boundPort + "/mcp (Streamable HTTP) | /sse (legacy SSE)";
            api.logging().logToOutput(msg);
            try { api.logging().raiseInfoEvent(msg); } catch (Throwable ignored) {}
        } else {
            String msg = "[BurpShot] failed to start listener: " + lastError;
            api.logging().logToError(msg);
            try { api.logging().raiseErrorEvent(msg); } catch (Throwable ignored) {}
        }
    }

    private String detectProjectDir() {
        String sys = System.getProperty("burpshot.project");
        if (sys != null && !sys.trim().isEmpty()) return sys.trim();
        try {
            URI loc = BurpShotExtension.class.getProtectionDomain().getCodeSource().getLocation().toURI();
            File f = new File(loc);
            if (f.isFile()) { // <project>/dist/burpshot-extension.jar
                File parent = f.getParentFile();
                if (parent != null && parent.getParentFile() != null) return parent.getParentFile().getAbsolutePath();
            }
        } catch (Throwable ignored) {}
        return System.getProperty("user.dir");
    }

    private synchronized void startServer(int port) {
        stopServer();
        desiredPort = port;
        MiniHttpServer s = new MiniHttpServer(port, routes);
        try {
            int actual = s.start();
            this.server = s;
            this.boundPort = actual;
            this.routes.setPort(actual);
            this.lastError = "";
            writeRuntimeFile(actual);
        } catch (Exception e) {
            this.server = null;
            this.boundPort = -1;
            this.lastError = String.valueOf(e.getMessage());
        }
    }

    private synchronized void stopServer() {
        if (server != null) {
            try { server.stop(); } catch (Throwable ignored) {}
            server = null;
        }
        boundPort = -1;
    }

    private void unload() {
        stopServer();
        deleteRuntimeFile();
        try { api.logging().logToOutput("[BurpShot] unloaded"); } catch (Throwable ignored) {}
    }

    private Path runtimeFile() {
        return Paths.get(System.getProperty("user.home"), ".burpshot", "runtime.json");
    }

    private void writeRuntimeFile(int port) {
        try {
            Path p = runtimeFile();
            Files.createDirectories(p.getParent());
            String json = Json.stringify(Json.obj(
                    "port", port,
                    "host", "127.0.0.1",
                    "pid", ProcessHandle.current().pid(),
                    "version", BurpShotApi.VERSION,
                    "started_at_ms", System.currentTimeMillis()));
            Files.write(p, json.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {}
    }

    private void deleteRuntimeFile() {
        try {
            Path p = runtimeFile();
            if (Files.exists(p)) {
                String s = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
                if (s.contains("\"pid\":" + ProcessHandle.current().pid())) Files.deleteIfExists(p);
            }
        } catch (Throwable ignored) {}
    }

    // ------------------------------------------------------------------ BurpShotTab.Controller

    @Override public int port() { return boundPort > 0 ? boundPort : desiredPort; }

    @Override public boolean listening() { return server != null && boundPort > 0; }

    @Override public String lastError() { return lastError; }

    @Override public int applyPort(int port) {
        startServer(port);
        if (boundPort > 0) {
            try { api.persistence().preferences().setInteger("burpshot.port", boundPort); } catch (Throwable ignored) {}
            try { api.logging().logToOutput("[BurpShot] MCP ready: http://127.0.0.1:" + boundPort + "/mcp"); } catch (Throwable ignored) {}
        }
        return boundPort;
    }

    @Override public String mcpCommand() {
        File f = new File(projectDir, "mcp_server/server.py");
        return "python3.9 " + f.getAbsolutePath();
    }

    @Override public String burpVersion() {
        try { return String.valueOf(api.burpSuite().version()); } catch (Throwable t) { return "unknown"; }
    }

    @Override public long pid() { return ProcessHandle.current().pid(); }

    @Override public boolean screenRecording() { return MacWindows.preflight(); }

    @Override public boolean requestScreenRecording() { return MacWindows.request(); }
}
