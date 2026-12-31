package burpshot;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * MCP transports served directly by the Burp extension (no sidecar process needed):
 *
 *   1. Streamable HTTP (MCP 2025-03-26 / 2025-06-18):  POST /mcp
 *      - JSON-RPC requests  -> application/json response (or SSE response is optional; we use JSON)
 *      - JSON-RPC notifications -> 202 Accepted, empty body
 *      - GET /mcp -> 405 (no server-initiated stream), DELETE /mcp -> 200 (stateless server)
 *
 *   2. Legacy HTTP+SSE transport (MCP 2024-11-05):     GET /sse  +  POST /messages?sessionId=...
 *      - GET /sse keeps an event stream open and first announces the message endpoint
 *        ("event: endpoint / data: /messages?sessionId=...")
 *      - POST /messages runs the JSON-RPC call and pushes "event: message" responses on the stream
 */
public final class McpHttpTransport {
    public interface RpcHandler {
        /** Returns the JSON-RPC response object, or null for notifications. */
        Map<String, Object> handle(Map<String, Object> message);
    }

    private static final byte[] SSE_PING = ": ping\n\n".getBytes(StandardCharsets.UTF_8);

    private final RpcHandler rpc;
    private final ConcurrentHashMap<String, SseSession> sessions = new ConcurrentHashMap<>();

    public McpHttpTransport(RpcHandler rpc) {
        this.rpc = rpc;
    }

    private static final class SseSession {
        final String id;
        final OutputStream out;
        final Object lock = new Object();
        volatile boolean open = true;

        SseSession(String id, OutputStream out) {
            this.id = id;
            this.out = out;
        }
    }

    // ------------------------------------------------------------------ Streamable HTTP (POST /mcp)

    public MiniHttpServer.Response handleStreamable(MiniHttpServer.Request req) {
        String body = req.bodyText().trim();
        if (body.isEmpty()) return jsonRpcError(null, -32600, "Empty request body", 400);
        Object parsed;
        try {
            parsed = Json.parse(body);
        } catch (Exception e) {
            return jsonRpcError(null, -32700, "Parse error: " + e.getMessage(), 400);
        }
        List<Map<String, Object>> messages = new ArrayList<>();
        boolean batch = false;
        if (parsed instanceof Map) {
            messages.add(Json.asObj(parsed));
        } else if (parsed instanceof List) {
            batch = true;
            for (Object o : (List<?>) parsed) if (o instanceof Map) messages.add(Json.asObj(o));
            if (messages.isEmpty()) return jsonRpcError(null, -32600, "Invalid JSON-RPC batch", 400);
        } else {
            return jsonRpcError(null, -32600, "Invalid JSON-RPC message", 400);
        }
        List<Object> responses = new ArrayList<>();
        // Hold the global ops lock across the whole request (reentrant): a JSON-RPC batch runs
        // atomically and nothing else can interleave between its messages.
        BurpShotApi.lockOps();
        try {
            for (Map<String, Object> m : messages) {
                Map<String, Object> resp;
                try {
                    resp = rpc.handle(m);
                } catch (Throwable t) {
                    Object id = m.get("id");
                    resp = id == null ? null : jsonRpcErrorObj(id, -32603, "Internal error: " + t);
                }
                if (resp != null) responses.add(resp);
            }
        } finally {
            BurpShotApi.unlockOps();
        }
        if (responses.isEmpty()) return MiniHttpServer.Response.accepted();
        if (!batch) return MiniHttpServer.Response.ok(responses.get(0));
        return MiniHttpServer.Response.ok(responses);
    }

    private static Map<String, Object> jsonRpcErrorObj(Object id, int code, String message) {
        return Json.obj("jsonrpc", "2.0", "id", id, "error", Json.obj("code", code, "message", message));
    }

    private static MiniHttpServer.Response jsonRpcError(Object id, int code, String message, int httpStatus) {
        return MiniHttpServer.Response.json(httpStatus, jsonRpcErrorObj(id, code, message));
    }

    // ------------------------------------------------------------------ Legacy SSE (GET /sse + POST /messages)

    public MiniHttpServer.Response openSse(MiniHttpServer.Request req) {
        final String id = UUID.randomUUID().toString().replace("-", "");
        MiniHttpServer.Response r = new MiniHttpServer.Response();
        r.status = 200;
        r.contentType = "text/event-stream; charset=utf-8";
        r.extraHeaders.put("X-Accel-Buffering", "no");
        r.streamer = (InputStream in, OutputStream out, Socket sock) -> {
            SseSession s = new SseSession(id, out);
            sessions.put(id, s);
            try {
                sock.setSoTimeout(12000);
                writeEvent(out, "endpoint", "/messages?sessionId=" + id);
                while (s.open) {
                    try {
                        int c = in.read();
                        if (c < 0) break; // client closed the stream
                    } catch (SocketTimeoutException te) {
                        synchronized (s.lock) {
                            out.write(SSE_PING);
                            out.flush();
                        }
                    }
                }
            } catch (Exception ignored) {
                // stream closed / write failed
            } finally {
                s.open = false;
                sessions.remove(id);
            }
        };
        return r;
    }

    private static void writeEvent(OutputStream out, String event, String data) throws java.io.IOException {
        String frame = "event: " + event + "\ndata: " + data + "\n\n";
        out.write(frame.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    public MiniHttpServer.Response postLegacy(MiniHttpServer.Request req) {
        String sid = req.query.get("sessionId");
        if (sid == null) sid = req.query.get("sessionid");
        if (sid == null || sid.trim().isEmpty()) {
            return MiniHttpServer.Response.error(400, "Missing sessionId (GET /sse first)");
        }
        SseSession s = sessions.get(sid.trim());
        if (s == null || !s.open) {
            return MiniHttpServer.Response.error(404, "Unknown or closed SSE session; reconnect GET /sse");
        }
        String body = req.bodyText().trim();
        if (body.isEmpty()) return MiniHttpServer.Response.error(400, "Empty request body");
        Object parsed;
        try {
            parsed = Json.parse(body);
        } catch (Exception e) {
            return MiniHttpServer.Response.error(400, "Parse error: " + e.getMessage());
        }
        if (!(parsed instanceof Map)) return MiniHttpServer.Response.error(400, "Request body must be a JSON object");
        Map<String, Object> resp;
        try {
            resp = rpc.handle(Json.asObj(parsed));
        } catch (Throwable t) {
            Object id = Json.asObj(parsed).get("id");
            resp = id == null ? null : jsonRpcErrorObj(id, -32603, "Internal error: " + t);
        }
        if (resp != null) {
            try {
                synchronized (s.lock) {
                    writeEvent(s.out, "message", Json.stringify(resp));
                }
            } catch (Exception e) {
                s.open = false;
                sessions.remove(sid.trim());
                return MiniHttpServer.Response.error(410, "SSE stream is closed; reconnect GET /sse");
            }
        }
        return MiniHttpServer.Response.accepted();
    }

    /** Number of open legacy SSE sessions (diagnostics). */
    public int openSseSessions() {
        return sessions.size();
    }

    /** Builds the 405 response for GET/DELETE on the streamable endpoint where unsupported. */
    public static MiniHttpServer.Response methodNotAllowed(String allow) {
        MiniHttpServer.Response r = MiniHttpServer.Response.error(405, "Method not allowed; use POST /mcp (Streamable HTTP) or GET /sse (legacy SSE)");
        r.extraHeaders.put("Allow", allow);
        return r;
    }

    public static Map<String, Object> emptyObj() {
        return new LinkedHashMap<>();
    }
}
