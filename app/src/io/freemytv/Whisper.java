package io.freemytv;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Speech to text through a whisper.cpp server on your computer (whisper-server, POST /inference).
 * Uses a plain socket for local `http://` (because `usesCleartextTraffic="false"` blocks HTTP via HttpURLConnection)
 * and `HttpURLConnection` for `https://`. Supports query strings, HTTP/1.0, chunked transfer encoding, and cancellation.
 */
final class Whisper {
    private Whisper() {}

    private static final AtomicReference<Socket> activeSocket = new AtomicReference<>();
    private static final AtomicReference<HttpURLConnection> activeConn = new AtomicReference<>();

    static void abort() {
        Socket s = activeSocket.getAndSet(null);
        if (s != null) {
            try { s.close(); } catch (IOException ignored) {}
        }
        HttpURLConnection c = activeConn.getAndSet(null);
        if (c != null) {
            try { c.disconnect(); } catch (Exception ignored) {}
        }
    }

    static String transcribe(String url, byte[] pcm16, int rate) throws IOException {
        if (url.isEmpty()) throw new IOException("whisper_url не задан в config.properties");
        if (pcm16.length < 8000) return "";   // under 0.25 s: the server rejects such a file
        URL u = new URL(url);
        byte[] wav = wav(pcm16, rate);
        String boundary = "----freemytv" + System.nanoTime();
        String lang = Ui.language == null || Ui.language.isEmpty() || "auto".equals(Ui.language) ? "ru" : Ui.language;
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        field(body, boundary, "response_format", "json");
        field(body, boundary, "language", lang);
        field(body, boundary, "temperature", "0.0");
        body.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"speech.wav\"\r\n"
                + "Content-Type: audio/wav\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        body.write(wav);
        body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

        String raw;
        if ("https".equalsIgnoreCase(u.getProtocol())) {
            HttpURLConnection c = (HttpURLConnection) u.openConnection();
            c.setConnectTimeout(4000);
            c.setReadTimeout(60000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
            activeConn.set(c);
            try {
                try (OutputStream out = c.getOutputStream()) {
                    body.writeTo(out);
                }
                int code = c.getResponseCode();
                if (code != 200) throw new IOException("whisper: HTTP " + code);
                ByteArrayOutputStream resp = new ByteArrayOutputStream();
                try (InputStream in = c.getInputStream()) {
                    byte[] buf = new byte[8192];
                    for (int n; (n = in.read(buf)) > 0; ) resp.write(buf, 0, n);
                }
                raw = resp.toString("UTF-8");
            } finally {
                activeConn.compareAndSet(c, null);
                c.disconnect();
            }
        } else {
            int port = u.getPort() > 0 ? u.getPort() : 80;
            String path = u.getFile().isEmpty() ? "/" : u.getFile();
            try (Socket s = new Socket()) {
                activeSocket.set(s);
                s.connect(new InetSocketAddress(u.getHost(), port), 4000);
                s.setSoTimeout(60000);
                OutputStream out = s.getOutputStream();
                out.write(("POST " + path + " HTTP/1.1\r\nHost: " + u.getHost() + ":" + port
                        + "\r\nContent-Type: multipart/form-data; boundary=" + boundary + "\r\nContent-Length: " + body.size()
                        + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                body.writeTo(out);
                out.flush();
                InputStream in = s.getInputStream();
                ByteArrayOutputStream resp = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                for (int n; (n = in.read(buf)) > 0; ) resp.write(buf, 0, n);
                String text = resp.toString("UTF-8");
                int split = text.indexOf("\r\n\r\n");
                if (split < 0) throw new IOException("whisper: empty response");
                String headers = text.substring(0, split);
                String statusLine = headers.split("\r\n")[0];
                if (!statusLine.matches("HTTP/1\\.[01] 200\\b.*")) throw new IOException("whisper: " + statusLine);
                raw = text.substring(split + 4);
                if (headers.toLowerCase(Locale.ROOT).contains("transfer-encoding: chunked")) {
                    raw = decodeChunked(raw);
                }
            } finally {
                activeSocket.set(null);
            }
        }
        try {
            int a = raw.indexOf('{'), b = raw.lastIndexOf('}');
            if (a < 0 || b < a) throw new IOException("whisper: ответ не разобран");
            return new JSONObject(raw.substring(a, b + 1)).optString("text", "").trim();
        } catch (org.json.JSONException e) {
            throw new IOException("whisper: ответ не разобран");
        }
    }

    private static String decodeChunked(String body) {
        StringBuilder out = new StringBuilder();
        int i = 0, len = body.length();
        while (i < len) {
            int lineEnd = body.indexOf("\r\n", i);
            if (lineEnd < 0) break;
            String sizeStr = body.substring(i, lineEnd).split(";", 2)[0].trim();
            int size;
            try {
                size = Integer.parseInt(sizeStr, 16);
            } catch (NumberFormatException e) {
                break;
            }
            if (size == 0) break;
            int start = lineEnd + 2;
            int end = Math.min(len, start + size);
            out.append(body, start, end);
            i = end + 2;
        }
        return out.toString();
    }

    private static void field(ByteArrayOutputStream out, String boundary, String name, String value) throws IOException {
        out.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n\r\n" + value + "\r\n")
                .getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] wav(byte[] pcm, int rate) {
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(44 + pcm.length).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes()).putInt(36 + pcm.length).put("WAVE".getBytes()).put("fmt ".getBytes()).putInt(16)
                .putShort((short) 1).putShort((short) 1).putInt(rate).putInt(rate * 2).putShort((short) 2).putShort((short) 16)
                .put("data".getBytes()).putInt(pcm.length).put(pcm);
        return b.array();
    }
}
