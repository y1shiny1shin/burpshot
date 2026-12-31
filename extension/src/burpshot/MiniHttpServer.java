package burpshot;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Minimal HTTP/1.1 server bound to loopback. Implemented on top of plain sockets because Burp's
 * bundled JRE does not ship the jdk.httpserver module. Supports plain responses and long-lived
 * streaming responses (text/event-stream, used by the MCP legacy SSE transport).
 */
public final class MiniHttpServer {
    public interface Handler {
        Response handle(Request req) throws Exception;
    }

    /** Long-lived response body writer (e.g. SSE). Runs after headers are sent; blocks until done. */
    public interface Streamer {
        void stream(InputStream in, OutputStream out, Socket socket) throws Exception;
    }

    public static final class Request {
        public String method;
        public String path;
        public String rawQuery;
        public Map<String, String> query = new LinkedHashMap<>();
        public Map<String, String> headers = new LinkedHashMap<>();
        public byte[] body = new byte[0];

        public String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }

        public String bodyText() {
            return new String(body, StandardCharsets.UTF_8);
        }

        public Map<String, Object> jsonBody() {
            String t = bodyText().trim();
            if (t.isEmpty()) return new LinkedHashMap<>();
            Object o = Json.parse(t);
            if (!(o instanceof Map)) throw new IllegalArgumentException("Request body must be a JSON object");
            return Json.asObj(o);
        }
    }

    public static final class Response {
        public int status = 200;
        public String contentType = "application/json; charset=utf-8";
        public byte[] body = new byte[0];
        public Map<String, String> extraHeaders = new LinkedHashMap<>();
        public Streamer streamer;

        public static Response json(int status, Object obj) {
            Response r = new Response();
            r.status = status;
            r.body = Json.stringify(obj).getBytes(StandardCharsets.UTF_8);
            return r;
        }

        public static Response ok(Object obj) {
            return json(200, obj);
        }

        public static Response error(int status, String message) {
            return json(status, Json.obj("ok", false, "error", message));
        }

        public static Response accepted() {
            Response r = new Response();
            r.status = 202;
            r.contentType = "application/json; charset=utf-8";
            r.body = new byte[0];
            return r;
        }
    }

    private final int requestedPort;
    private final Handler handler;
    private ServerSocket server;
    private volatile boolean running;
    private Thread acceptThread;
    private final ExecutorService pool = Executors.newFixedThreadPool(16, new ThreadFactory() {
        private final AtomicInteger n = new AtomicInteger(1);
        @Override public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "burpshot-http-" + n.getAndIncrement());
            t.setDaemon(true);
            return t;
        }
    });

    public MiniHttpServer(int port, Handler handler) {
        this.requestedPort = port;
        this.handler = handler;
    }

    /** Starts listening; tries requestedPort, then the next few ports if it is busy. Returns bound port. */
    public synchronized int start() throws IOException {
        IOException last = null;
        int port = requestedPort;
        for (int attempt = 0; attempt < 20; attempt++, port++) {
            try {
                ServerSocket ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 64);
                this.server = ss;
                this.running = true;
                acceptThread = new Thread(this::acceptLoop, "burpshot-accept");
                acceptThread.setDaemon(true);
                acceptThread.start();
                return port;
            } catch (IOException e) {
                last = e;
            }
        }
        throw last != null ? last : new IOException("Unable to bind port " + requestedPort);
    }

    public synchronized void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (IOException ignored) {}
        pool.shutdownNow();
    }

    public boolean isRunning() { return running; }

    private void acceptLoop() {
        while (running) {
            try {
                final Socket sock = server.accept();
                pool.submit(() -> handle(sock));
            } catch (IOException e) {
                if (running) {
                    // transient accept error; keep serving
                }
            }
        }
    }

    private void handle(Socket sock) {
        try (Socket s = sock) {
            s.setSoTimeout(30000);
            InputStream in = new BufferedInputStream(s.getInputStream(), 16384);
            OutputStream out = s.getOutputStream();

            byte[] headersBytes = readHeaders(in);
            if (headersBytes == null) return;
            String head = new String(headersBytes, StandardCharsets.ISO_8859_1);
            String[] lines = head.split("\r\n");
            if (lines.length == 0) return;
            String[] reqLine = lines[0].split(" ");
            if (reqLine.length < 2) { writeResponse(in, out, s, Response.error(400, "Malformed request line")); return; }

            Request req = new Request();
            req.method = reqLine[0].toUpperCase(Locale.ROOT);
            String target = reqLine[1];
            int q = target.indexOf('?');
            if (q >= 0) { req.path = target.substring(0, q); req.rawQuery = target.substring(q + 1); }
            else { req.path = target; req.rawQuery = ""; }
            if (req.rawQuery != null && !req.rawQuery.isEmpty()) {
                for (String pair : req.rawQuery.split("&")) {
                    if (pair.isEmpty()) continue;
                    int eq = pair.indexOf('=');
                    String k = eq >= 0 ? pair.substring(0, eq) : pair;
                    String v = eq >= 0 ? pair.substring(eq + 1) : "";
                    req.query.put(urlDecode(k), urlDecode(v));
                }
            }
            for (int i = 1; i < lines.length; i++) {
                int c = lines[i].indexOf(':');
                if (c > 0) {
                    req.headers.put(lines[i].substring(0, c).trim().toLowerCase(Locale.ROOT), lines[i].substring(c + 1).trim());
                }
            }

            int contentLength = 0;
            String cl = req.header("content-length");
            if (cl != null) {
                try { contentLength = Integer.parseInt(cl.trim()); } catch (NumberFormatException e) { writeResponse(in, out, s, Response.error(400, "Bad Content-Length")); return; }
            }
            if (contentLength < 0 || contentLength > 96 * 1024 * 1024) { writeResponse(in, out, s, Response.error(413, "Body too large")); return; }
            if (contentLength > 0) {
                byte[] body = new byte[contentLength];
                int off = 0;
                while (off < contentLength) {
                    int r = in.read(body, off, contentLength - off);
                    if (r < 0) break;
                    off += r;
                }
                req.body = body;
            }

            String origin = req.header("origin");
            Response resp;
            try {
                resp = guard(req);
            } catch (IllegalArgumentException iae) {
                resp = Response.error(400, String.valueOf(iae.getMessage()));
            } catch (Throwable t) {
                resp = Response.error(500, t.getClass().getSimpleName() + ": " + t.getMessage());
            }
            if (origin != null && isLoopbackOrigin(origin)) {
                resp.extraHeaders.put("Access-Control-Allow-Origin", origin);
                resp.extraHeaders.put("Vary", "Origin");
            }
            writeResponse(in, out, s, resp);
        } catch (SocketTimeoutException ignored) {
        } catch (IOException ignored) {
        }
    }

    private static boolean isLoopbackOrigin(String origin) {
        try {
            java.net.URI u = java.net.URI.create(origin.trim());
            String host = u.getHost();
            if (host == null) return false;
            host = host.toLowerCase(Locale.ROOT);
            return host.equals("localhost") || host.equals("127.0.0.1") || host.equals("[::1]") || host.equals("::1");
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Security guard: loopback Host only; browser Origin allowed only for loopback origins (CORS
     * preflight handled); JSON content type for POST bodies.
     */
    private Response guard(Request req) throws Exception {
        String host = req.header("host");
        if (host == null) return Response.error(400, "Missing Host header");
        String h = host.toLowerCase(Locale.ROOT);
        boolean hostOk = h.equals("127.0.0.1") || h.startsWith("127.0.0.1:") || h.equals("localhost") || h.startsWith("localhost:")
                || h.equals("[::1]") || h.startsWith("[::1]:");
        if (!hostOk) return Response.error(403, "Host not allowed (loopback only)");

        String origin = req.header("origin");
        if (origin != null) {
            if (!isLoopbackOrigin(origin)) return Response.error(403, "Origin not allowed (loopback only)");
        } else if (req.header("sec-fetch-site") != null) {
            return Response.error(403, "Browser-originated requests are not allowed");
        }

        if ("OPTIONS".equals(req.method)) {
            Response r = new Response();
            r.status = 204;
            r.contentType = "text/plain; charset=utf-8";
            r.extraHeaders.put("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS");
            String acrh = req.header("access-control-request-headers");
            r.extraHeaders.put("Access-Control-Allow-Headers", acrh != null ? acrh : "Content-Type, Accept, Mcp-Session-Id, MCP-Protocol-Version");
            r.extraHeaders.put("Access-Control-Max-Age", "600");
            return r;
        }
        if ("POST".equals(req.method)) {
            String ct = req.header("content-type");
            if (ct == null || !ct.toLowerCase(Locale.ROOT).startsWith("application/json")) {
                return Response.error(415, "Content-Type must be application/json");
            }
        } else if (!"GET".equals(req.method) && !"DELETE".equals(req.method)) {
            return Response.error(405, "Method not allowed");
        }
        return handler.handle(req);
    }

    private static String urlDecode(String s) {
        try { return URLDecoder.decode(s, "UTF-8"); } catch (Exception e) { return s; }
    }

    private static byte[] readHeaders(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream(1024);
        int match = 0; // how many bytes of "\r\n\r\n" are currently matched at the tail
        while (b.size() < 65536) {
            int c = in.read();
            if (c < 0) return null;
            b.write(c);
            if ((match == 0 || match == 2) && c == '\r') match++;
            else if ((match == 1 || match == 3) && c == '\n') match++;
            else if (c == '\r') match = 1;
            else match = 0;
            if (match == 4) {
                byte[] all = b.toByteArray();
                return java.util.Arrays.copyOf(all, all.length - 4);
            }
        }
        throw new IOException("Headers too large");
    }

    private static void writeResponse(InputStream in, OutputStream out, Socket sock, Response r) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(r.status).append(' ').append(reasonPhrase(r.status)).append("\r\n");
        sb.append("Content-Type: ").append(r.contentType).append("\r\n");
        if (r.streamer == null) {
            sb.append("Content-Length: ").append(r.body.length).append("\r\n");
        }
        sb.append("Cache-Control: no-store\r\n");
        sb.append("X-Content-Type-Options: nosniff\r\n");
        for (Map.Entry<String, String> e : r.extraHeaders.entrySet()) {
            sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
        }
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
        if (r.streamer != null) {
            try {
                r.streamer.stream(in, out, sock);
            } catch (Exception ignored) {
                // client went away or stream error; nothing else to do
            }
            return;
        }
        out.write(r.body);
        out.flush();
    }

    private static String reasonPhrase(int code) {
        switch (code) {
            case 200: return "OK";
            case 202: return "Accepted";
            case 204: return "No Content";
            case 400: return "Bad Request";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 410: return "Gone";
            case 413: return "Payload Too Large";
            case 415: return "Unsupported Media Type";
            case 500: return "Internal Server Error";
            case 504: return "Gateway Timeout";
            default: return "Status";
        }
    }
}
