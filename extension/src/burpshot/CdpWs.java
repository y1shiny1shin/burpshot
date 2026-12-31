package burpshot;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;

/**
 * Minimal RFC 6455 WebSocket client (text frames, ping/pong, close) implemented on a plain socket.
 * Used to talk Chrome DevTools Protocol to Burp's bundled Chromium, whose patched DevTools
 * endpoints additionally require an "x-burp-authorization" header carrying the token printed in
 * its "DevTools listening on ... with token ..." log line.
 */
public final class CdpWs implements AutoCloseable {
    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private final SecureRandom random = new SecureRandom();

    private CdpWs(Socket socket, InputStream in, OutputStream out) {
        this.socket = socket;
        this.in = in;
        this.out = out;
    }

    public static CdpWs connect(String wsUrl, Map<String, String> extraHeaders, int timeoutMs) throws IOException {
        URI u = URI.create(wsUrl);
        String host = u.getHost();
        if (host == null) throw new IOException("Bad WebSocket URL: " + wsUrl);
        int port = u.getPort() > 0 ? u.getPort() : 80;
        String path = u.getRawPath();
        if (path == null || path.isEmpty()) path = "/";
        if (u.getRawQuery() != null) path += "?" + u.getRawQuery();

        Socket s = new Socket();
        s.connect(new InetSocketAddress(host, port), Math.max(1000, Math.min(timeoutMs, 15000)));
        s.setSoTimeout(timeoutMs);
        s.setTcpNoDelay(true);
        try {
            byte[] keyBytes = new byte[16];
            new SecureRandom().nextBytes(keyBytes);
            String key = Base64.getEncoder().encodeToString(keyBytes);
            StringBuilder req = new StringBuilder();
            req.append("GET ").append(path).append(" HTTP/1.1\r\n");
            req.append("Host: ").append(host).append(':').append(port).append("\r\n");
            req.append("Upgrade: websocket\r\n");
            req.append("Connection: Upgrade\r\n");
            req.append("Sec-WebSocket-Key: ").append(key).append("\r\n");
            req.append("Sec-WebSocket-Version: 13\r\n");
            if (extraHeaders != null) {
                for (Map.Entry<String, String> e : extraHeaders.entrySet()) {
                    req.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
                }
            }
            req.append("\r\n");
            OutputStream o = s.getOutputStream();
            o.write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
            o.flush();

            BufferedInputStream bin = new BufferedInputStream(s.getInputStream(), 65536);
            ByteArrayOutputStream hb = new ByteArrayOutputStream();
            int state = 0;
            while (true) {
                int c = bin.read();
                if (c < 0) throw new IOException("WebSocket handshake: connection closed");
                hb.write(c);
                if ((state == 0 || state == 2) && c == '\r') state++;
                else if ((state == 1 || state == 3) && c == '\n') {
                    state++;
                    if (state == 4) break;
                } else if (c == '\r') state = 1;
                else state = 0;
                if (hb.size() > 65536) throw new IOException("WebSocket handshake: headers too large");
            }
            String head = new String(hb.toByteArray(), StandardCharsets.ISO_8859_1);
            String status = head.split("\r\n")[0];
            if (!status.contains(" 101")) throw new IOException("WebSocket handshake rejected: " + status);
            return new CdpWs(s, bin, o);
        } catch (IOException e) {
            try { s.close(); } catch (IOException ignored) {}
            throw e;
        }
    }

    public void setSoTimeout(int ms) throws IOException {
        socket.setSoTimeout(Math.max(1, ms));
    }

    public synchronized void sendText(String text) throws IOException {
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        byte[] mask = new byte[4];
        random.nextBytes(mask);
        ByteArrayOutputStream f = new ByteArrayOutputStream(data.length + 14);
        f.write(0x81); // FIN + text frame
        int len = data.length;
        if (len < 126) {
            f.write(0x80 | len);
        } else if (len < 65536) {
            f.write(0x80 | 126);
            f.write((len >> 8) & 0xff);
            f.write(len & 0xff);
        } else {
            f.write(0x80 | 127);
            long l = len;
            for (int i = 7; i >= 0; i--) f.write((int) ((l >> (8 * i)) & 0xff));
        }
        f.write(mask, 0, 4);
        byte[] masked = new byte[len];
        for (int i = 0; i < len; i++) masked[i] = (byte) (data[i] ^ mask[i & 3]);
        f.write(masked, 0, len);
        out.write(f.toByteArray());
        out.flush();
    }

    /**
     * Reads one complete text message (reassembling fragments and answering pings).
     * Throws SocketTimeoutException if no data starts arriving before the socket timeout.
     */
    public String readText() throws IOException {
        ByteArrayOutputStream acc = new ByteArrayOutputStream();
        while (true) {
            int b0 = readByte();
            int b1 = readByte();
            boolean fin = (b0 & 0x80) != 0;
            int op = b0 & 0x0f;
            boolean masked = (b1 & 0x80) != 0;
            long len = b1 & 0x7f;
            if (len == 126) {
                len = ((long) readByte() << 8) | readByte();
            } else if (len == 127) {
                len = 0;
                for (int i = 0; i < 8; i++) len = (len << 8) | readByte();
            }
            if (len < 0 || len > 64L * 1024 * 1024) throw new IOException("WebSocket frame too large: " + len);
            byte[] mask = masked ? readFully(4) : null;
            byte[] payload = readFully((int) len);
            if (mask != null) for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
            if (op == 0x9) { // ping -> pong
                sendControl(0xA, payload);
                continue;
            }
            if (op == 0xA) continue; // pong
            if (op == 0x8) throw new EOFException("WebSocket closed by peer");
            if (op == 0x1 || op == 0x0) {
                acc.write(payload);
                if (fin) return acc.toString("UTF-8");
            }
            // ignore binary frames (op 0x2) and unknown opcodes
        }
    }

    private void sendControl(int opcode, byte[] payload) throws IOException {
        byte[] mask = new byte[4];
        random.nextBytes(mask);
        byte[] frame = new byte[2 + 4 + payload.length];
        frame[0] = (byte) (0x80 | opcode);
        frame[1] = (byte) (0x80 | (payload.length & 0x7f));
        System.arraycopy(mask, 0, frame, 2, 4);
        for (int i = 0; i < payload.length; i++) frame[6 + i] = (byte) (payload[i] ^ mask[i & 3]);
        synchronized (this) {
            out.write(frame);
            out.flush();
        }
    }

    private int readByte() throws IOException {
        int c = in.read();
        if (c < 0) throw new EOFException("WebSocket stream closed");
        return c;
    }

    private byte[] readFully(int n) throws IOException {
        byte[] b = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(b, off, n - off);
            if (r < 0) throw new EOFException("WebSocket stream closed");
            off += r;
        }
        return b;
    }

    @Override
    public void close() {
        try { socket.close(); } catch (IOException ignored) {}
    }
}
