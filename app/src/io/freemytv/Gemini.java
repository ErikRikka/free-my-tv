package io.freemytv;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Gemini Interactions API client (REST, zero libraries): text generation (with optional Google Search grounding),
 * streaming tool-calling chat (turns mode), and streaming 24 kHz PCM speech synthesis (TTS).
 */
final class Gemini {
    private Gemini() {}

    private static final String INTERACTIONS_URL = "https://generativelanguage.googleapis.com/v1beta/interactions";
    private static final int MAX_READ_BYTES = 4 * 1024 * 1024;

    interface AudioSink {
        void onChunk(byte[] pcm) throws InterruptedException;
        boolean isStopped();
    }

    static boolean enabled() {
        return !Config.GEMINI_KEY.trim().isEmpty();
    }

    /** Single-turn text request via Interactions API (`store: false`). Optionally enables Google Search grounding. */
    static String text(String model, String system, String user, int maxTokens, boolean googleSearch, int readTimeoutMs) throws Exception {
        JSONObject req = new JSONObject()
                .put("model", model)
                .put("input", user)
                .put("store", false)
                .put("generation_config", new JSONObject().put("max_output_tokens", maxTokens));
        if (system != null && !system.isEmpty()) req.put("system_instruction", system);
        if (googleSearch) req.put("tools", new JSONArray().put(new JSONObject().put("type", "google_search")));
        HttpURLConnection c = open(readTimeoutMs);
        try {
            writeJson(c, req);
            int code = c.getResponseCode();
            String body = readLimited(code == 200 ? c.getInputStream() : c.getErrorStream());
            if (code != 200) throw httpError(code);
            JSONObject res = new JSONObject(body);
            String out = extractText(res);
            if (out.isEmpty()) AppLog.w("gemini empty response");
            return out;
        } finally {
            c.disconnect();
        }
    }

    /** Streams 24 kHz 16-bit mono linear PCM chunks via `gemini-3.8-flash-lite-tts` (or configured TTS model). */
    static void ttsStream(String model, String voice, String style, String text, AudioSink sink) throws Exception {
        JSONObject textPart = new JSONObject().put("type", "text").put("text", text);
        if (style != null && !style.trim().isEmpty()) {
            textPart.put("annotations", new JSONArray().put(
                    new JSONObject().put("type", "speech_metadata").put("style", style.trim())));
        }
        JSONObject req = new JSONObject()
                .put("model", model)
                .put("input", new JSONArray().put(new JSONObject()
                        .put("type", "user_input")
                        .put("content", new JSONArray().put(textPart))))
                .put("response_format", new JSONObject()
                        .put("type", "audio")
                        .put("mime_type", "audio/l16")
                        .put("sample_rate", 24000))
                .put("generation_config", new JSONObject()
                        .put("speech_config", new JSONArray().put(new JSONObject().put("voice", voice))))
                .put("store", false)
                .put("stream", true);
        HttpURLConnection c = open(30_000);
        try {
            writeJson(c, req);
            int code = c.getResponseCode();
            if (code != 200) {
                readLimited(c.getErrorStream());
                throw httpError(code);
            }
            String contentType = c.getContentType();
            if (contentType != null && contentType.contains("application/json")) {
                // Unary fallback if server returns JSON directly
                JSONObject res = new JSONObject(readLimited(c.getInputStream()));
                emitUnaryAudio(res, sink);
                return;
            }
            try (BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                StringBuilder dataBuf = new StringBuilder();
                boolean[] gotDelta = {false};
                for (String line; !sink.isStopped() && (line = r.readLine()) != null; ) {
                    if (line.startsWith("data:")) {
                        if (dataBuf.length() > 0) dataBuf.append('\n');
                        dataBuf.append(line.substring(5).trim());
                    } else if (line.isEmpty() && dataBuf.length() > 0) {
                        handleTtsEvent(dataBuf.toString(), sink, gotDelta);
                        dataBuf.setLength(0);
                    }
                }
                if (!sink.isStopped() && dataBuf.length() > 0) {
                    handleTtsEvent(dataBuf.toString(), sink, gotDelta);
                }
            }
        } finally {
            c.disconnect();
        }
    }

    private static void handleTtsEvent(String jsonText, AudioSink sink, boolean[] gotDelta) throws Exception {
        if (jsonText.equals("[DONE]")) return;
        JSONObject ev = new JSONObject(jsonText);
        String type = ev.optString("event_type");
        if ("step.delta".equals(type)) {
            JSONObject delta = ev.optJSONObject("delta");
            if (delta != null && "audio".equals(delta.optString("type"))) {
                String b64 = delta.optString("data");
                if (!b64.isEmpty()) {
                    gotDelta[0] = true;
                    sink.onChunk(Base64.decode(b64, Base64.DEFAULT));
                }
            }
        } else if ("interaction.completed".equals(type)) {
            if (!gotDelta[0]) {
                JSONObject inter = ev.optJSONObject("interaction");
                if (inter != null) emitUnaryAudio(inter, sink);
            }
        }
    }

    private static void emitUnaryAudio(JSONObject res, AudioSink sink) throws Exception {
        JSONArray steps = res.optJSONArray("steps");
        if (steps == null) return;
        for (int i = 0; i < steps.length() && !sink.isStopped(); i++) {
            JSONObject step = steps.optJSONObject(i);
            if (step == null || !"model_output".equals(step.optString("type"))) continue;
            JSONArray content = step.optJSONArray("content");
            for (int j = 0; content != null && j < content.length() && !sink.isStopped(); j++) {
                JSONObject part = content.optJSONObject(j);
                if (part != null && "audio".equals(part.optString("type"))) {
                    String b64 = part.optString("data");
                    if (!b64.isEmpty()) sink.onChunk(Base64.decode(b64, Base64.DEFAULT));
                }
            }
        }
    }

    /**
     * Streaming multi-turn Interactions API call (`store: false`) for turns mode (`Brain.java`).
     * Appends all model-generated steps to `outModelSteps` and any `function_call` objects `{id, name, arguments}`
     * to `outCalls`, returning any streamed text output.
     */
    static String chatStream(String model, String system, JSONArray inputSteps, JSONArray tools,
                             Consumer<String> onTextDelta, List<JSONObject> outModelSteps,
                             List<JSONObject> outCalls, AtomicReference<HttpURLConnection> activeConn) throws Exception {
        JSONObject req = new JSONObject()
                .put("model", model)
                .put("input", inputSteps)
                .put("store", false)
                .put("stream", true)
                .put("generation_config", new JSONObject().put("max_output_tokens", 600));
        if (system != null && !system.isEmpty()) req.put("system_instruction", system);
        if (tools != null && tools.length() > 0) req.put("tools", tools);

        HttpURLConnection c = open(40_000);
        if (activeConn != null) activeConn.set(c);
        StringBuilder fullText = new StringBuilder();
        Map<Integer, JSONObject> startedSteps = new TreeMap<>();
        Map<Integer, StringBuilder> argChunks = new TreeMap<>();
        JSONArray completedSteps = null;
        try {
            writeJson(c, req);
            int code = c.getResponseCode();
            if (code != 200) {
                readLimited(c.getErrorStream());
                throw httpError(code);
            }
            try (BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                StringBuilder dataBuf = new StringBuilder();
                for (String line; (line = r.readLine()) != null; ) {
                    if (line.startsWith("data:")) {
                        if (dataBuf.length() > 0) dataBuf.append('\n');
                        dataBuf.append(line.substring(5).trim());
                    } else if (line.isEmpty() && dataBuf.length() > 0) {
                        JSONArray maybeSteps = handleChatEvent(dataBuf.toString(), onTextDelta, fullText, startedSteps, argChunks);
                        if (maybeSteps != null) completedSteps = maybeSteps;
                        dataBuf.setLength(0);
                    }
                }
                if (dataBuf.length() > 0) {
                    JSONArray maybeSteps = handleChatEvent(dataBuf.toString(), onTextDelta, fullText, startedSteps, argChunks);
                    if (maybeSteps != null) completedSteps = maybeSteps;
                }
            }
        } finally {
            if (activeConn != null) activeConn.compareAndSet(c, null);
            c.disconnect();
        }

        if (completedSteps != null && completedSteps.length() > 0) {
            int lastInput = -1;
            for (int i = 0; i < completedSteps.length(); i++) {
                JSONObject s = completedSteps.optJSONObject(i);
                if (s == null) continue;
                String t = s.optString("type");
                if ("user_input".equals(t) || "function_result".equals(t)) {
                    lastInput = i;
                }
            }
            for (int i = lastInput + 1; i < completedSteps.length(); i++) {
                JSONObject s = completedSteps.optJSONObject(i);
                if (s == null) continue;
                String t = s.optString("type");
                if (!"user_input".equals(t) && !"function_result".equals(t)) {
                    outModelSteps.add(s);
                    if ("function_call".equals(t)) outCalls.add(s);
                }
            }
        } else {
            for (Map.Entry<Integer, JSONObject> e : startedSteps.entrySet()) {
                JSONObject s = e.getValue();
                if ("function_call".equals(s.optString("type"))) {
                    StringBuilder ab = argChunks.get(e.getKey());
                    if (ab != null && ab.length() > 0 && !s.has("arguments")) {
                        try {
                            s.put("arguments", new JSONObject(ab.toString()));
                        } catch (Exception ignored) {
                            s.put("arguments", new JSONObject());
                        }
                    }
                    outCalls.add(s);
                }
                outModelSteps.add(s);
            }
            if (outModelSteps.isEmpty() && fullText.length() > 0) {
                outModelSteps.add(new JSONObject().put("type", "model_output")
                        .put("content", new JSONArray().put(new JSONObject().put("type", "text").put("text", fullText.toString()))));
            }
        }
        return fullText.toString().trim();
    }

    private static JSONArray handleChatEvent(String jsonText, Consumer<String> onTextDelta, StringBuilder fullText,
                                             Map<Integer, JSONObject> startedSteps, Map<Integer, StringBuilder> argChunks) throws Exception {
        if ("[DONE]".equals(jsonText)) return null;
        JSONObject ev = new JSONObject(jsonText);
        String type = ev.optString("event_type");
        if ("step.start".equals(type)) {
            int idx = ev.optInt("index", startedSteps.size());
            JSONObject step = ev.optJSONObject("step");
            if (step != null) startedSteps.put(idx, step);
        } else if ("step.delta".equals(type)) {
            int idx = ev.optInt("index", -1);
            JSONObject delta = ev.optJSONObject("delta");
            if (delta == null) return null;
            String dt = delta.optString("type");
            if ("text".equals(dt)) {
                String piece = delta.optString("text");
                if (!piece.isEmpty()) {
                    fullText.append(piece);
                    if (onTextDelta != null) onTextDelta.accept(piece);
                }
            } else if ("arguments_delta".equals(dt) && idx >= 0) {
                String chunk = delta.optString("arguments");
                if (!chunk.isEmpty()) {
                    StringBuilder sb = argChunks.get(idx);
                    if (sb == null) argChunks.put(idx, sb = new StringBuilder());
                    sb.append(chunk);
                }
            }
        } else if ("interaction.completed".equals(type)) {
            JSONObject inter = ev.optJSONObject("interaction");
            if (inter != null) return inter.optJSONArray("steps");
        }
        return null;
    }

    /**
     * Converts OpenAI-style TvTools.schemas(c) into Gemini Live `functionDeclarations`,
     * stripping empty `properties` objects that Gemini rejects.
     */
    static JSONArray liveFunctionDeclarations(JSONArray openAiTools, boolean excludeWebSearch) throws Exception {
        JSONArray out = new JSONArray();
        for (int i = 0; i < openAiTools.length(); i++) {
            JSONObject f = openAiTools.getJSONObject(i).getJSONObject("function");
            String name = f.getString("name");
            if (excludeWebSearch && "web_search".equals(name)) continue;
            JSONObject decl = new JSONObject()
                    .put("name", name)
                    .put("description", f.getString("description"));
            JSONObject params = cleanSchema(f.optJSONObject("parameters"));
            if (params != null) decl.put("parameters", params);
            out.put(decl);
        }
        return out;
    }

    /** Converts OpenAI-style TvTools.schemas(c) into Interactions API `tools` (plus `google_search`). */
    static JSONArray interactionsTools(JSONArray openAiTools, boolean includeGoogleSearch, boolean excludeWebSearch) throws Exception {
        JSONArray out = new JSONArray();
        if (includeGoogleSearch) out.put(new JSONObject().put("type", "google_search"));
        for (int i = 0; i < openAiTools.length(); i++) {
            JSONObject f = openAiTools.getJSONObject(i).getJSONObject("function");
            String name = f.getString("name");
            if (excludeWebSearch && "web_search".equals(name)) continue;
            JSONObject tool = new JSONObject()
                    .put("type", "function")
                    .put("name", name)
                    .put("description", f.getString("description"));
            JSONObject params = cleanSchema(f.optJSONObject("parameters"));
            if (params != null) tool.put("parameters", params);
            out.put(tool);
        }
        return out;
    }

    /** Strips empty `properties: {}` on `type: "object"` schemas; returns null for empty top-level parameter objects. */
    static JSONObject cleanSchema(JSONObject params) throws Exception {
        if (params == null) return null;
        JSONObject copy = new JSONObject(params.toString());
        if ("object".equals(copy.optString("type"))) {
            JSONObject props = copy.optJSONObject("properties");
            if (props == null || props.length() == 0) return null;
            JSONArray keys = props.names();
            if (keys != null) {
                for (int i = 0; i < keys.length(); i++) {
                    String k = keys.getString(i);
                    JSONObject child = props.optJSONObject(k);
                    if (child != null && "object".equals(child.optString("type"))) {
                        JSONObject cleaned = cleanSchema(child);
                        if (cleaned == null) props.remove(k);
                        else props.put(k, cleaned);
                    }
                }
            }
            if (props.length() == 0) return null;
            JSONArray req = copy.optJSONArray("required");
            if (req != null && req.length() == 0) copy.remove("required");
        }
        return copy;
    }

    private static String extractText(JSONObject res) {
        StringBuilder out = new StringBuilder();
        JSONArray steps = res.optJSONArray("steps");
        if (steps != null) {
            for (int i = 0; i < steps.length(); i++) {
                JSONObject step = steps.optJSONObject(i);
                if (step == null || !"model_output".equals(step.optString("type"))) continue;
                StringBuilder stepText = new StringBuilder();
                JSONArray content = step.optJSONArray("content");
                for (int j = 0; content != null && j < content.length(); j++) {
                    JSONObject part = content.optJSONObject(j);
                    if (part != null && "text".equals(part.optString("type"))) {
                        stepText.append(part.optString("text"));
                    }
                }
                if (stepText.length() > 0) {
                    out.setLength(0);
                    out.append(stepText);
                }
            }
            if (out.length() > 0) return out.toString().trim();
        }
        // Fallback for legacy outputs[] schema if ever returned
        JSONArray outputs = res.optJSONArray("outputs");
        if (outputs != null) {
            for (int i = 0; i < outputs.length(); i++) {
                JSONObject item = outputs.optJSONObject(i);
                if (item != null && "text".equals(item.optString("type"))) out.append(item.optString("text"));
            }
        }
        return out.toString().trim();
    }

    private static HttpURLConnection open(int readTimeoutMs) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(INTERACTIONS_URL).openConnection();
        c.setConnectTimeout(15_000);
        c.setReadTimeout(readTimeoutMs);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("x-goog-api-key", Config.GEMINI_KEY.trim());
        return c;
    }

    private static void writeJson(HttpURLConnection c, JSONObject body) throws IOException {
        try (OutputStream out = c.getOutputStream()) {
            out.write(body.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String readLimited(InputStream in) throws IOException {
        if (in == null) return "";
        try (InputStream s = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int total = 0;
            for (int n; (n = s.read(buf)) > 0; ) {
                if (total + n > MAX_READ_BYTES) {
                    out.write(buf, 0, MAX_READ_BYTES - total);
                    break;
                }
                out.write(buf, 0, n);
                total += n;
            }
            return out.toString("UTF-8");
        }
    }

    private static IOException httpError(int code) {
        return new IOException("Gemini: HTTP " + code
                + (code == 401 || code == 403 ? " (неверный ключ или нет доступа)"
                : code == 429 ? " (лимит запросов или квота)" : ""));
    }
}
