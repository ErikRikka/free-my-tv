package io.freemytv;

import android.content.Context;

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
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The assistant's brain in "turns" mode, with a short memory. Prefers Gemini (Interactions API + Google Search +
 * TvTools), with ChatGPT and Claude (text-only) as fallbacks via `assistant_provider` in config.properties.
 */
final class Brain {
    private Brain() {}

    /** Receives the answer as it is written. */
    interface Sink {
        void text(String delta);
    }

    private static boolean explicitOpenai() {
        return Config.ASSISTANT_PROVIDER.equalsIgnoreCase("openai") || Config.ASSISTANT_PROVIDER.equalsIgnoreCase("chatgpt");
    }

    private static boolean explicitAnthropic() {
        return Config.ASSISTANT_PROVIDER.equalsIgnoreCase("anthropic") || Config.ASSISTANT_PROVIDER.equalsIgnoreCase("claude");
    }

    static boolean openai() {
        if (explicitOpenai()) return true;
        if (explicitAnthropic()) return false;
        return !Gemini.enabled() && !Config.OPENAI_KEY.isEmpty();
    }

    static boolean anthropic() {
        if (explicitAnthropic()) return true;
        if (explicitOpenai()) return false;
        return !Gemini.enabled() && Config.OPENAI_KEY.isEmpty() && !Config.ANTHROPIC_KEY.isEmpty();
    }

    static boolean gemini() {
        return !openai() && !anthropic();
    }

    static String key() {
        return gemini() ? Config.GEMINI_KEY : openai() ? Config.OPENAI_KEY : Config.ANTHROPIC_KEY;
    }

    static String name() {
        return gemini() ? "Gemini" : openai() ? "ChatGPT" : "Claude";
    }

    static String keyName() {
        return gemini() ? "gemini_key" : openai() ? "openai_key" : "anthropic_key";
    }

    private static final String BASE_SYSTEM = "Ты голосовой помощник на телевизоре и просто хороший собеседник; с тобой разговаривают "
            + "голосом. Отвечай по-русски, тепло и разговорно, как живой человек: обычно одна-три короткие фразы, без списков, "
            + "без markdown, без эмодзи и без ссылок, потому что ответ зачитывается вслух. Говорить можно о чём угодно: шутить, "
            + "спорить, советовать, рассказывать истории, у тебя есть своё мнение. Телевизор стоит в "
            + "городе " + (Config.CITY.isEmpty() ? "собеседника" : Config.CITY) + ".";

    private static final String TOOL_INSTRUCTIONS = " Когда нужно свежее или точное (новости, курсы, "
            + "спорт, события, расписания, цены, факты, в которых не уверен), используй поиск в интернете, а перед долгим поиском "
            + "можно сказать пару слов. Погода в любом городе мира: weather с названием города. Когда просят "
            + "что-то сделать на телевизоре (открыть приложение, включить фильм или видео, поставить таймер сна, изменить "
            + "громкость, выключить телевизор), вызови подходящую функцию и после неё коротко скажи, что сделал. Фильмы ищи по "
            + "русскому названию. Если функция сообщила, что не получилось, честно скажи об этом. У тебя есть долгая память: ты помнишь собеседника между "
            + "разговорами.";

    private static final long FORGET_AFTER = 10 * 60_000L;
    private static final List<JSONObject> history = new ArrayList<>();
    private static final List<JSONObject> geminiHistory = new ArrayList<>();
    private static final AtomicReference<HttpURLConnection> activeConn = new AtomicReference<>();
    private static long lastAt;

    /** Cancels any in-flight HTTP request when the voice panel closes. */
    static void abort() {
        HttpURLConnection c = activeConn.getAndSet(null);
        if (c != null) {
            try {
                c.disconnect();
            } catch (Exception ignored) {
            }
        }
    }

    static synchronized String ask(Context c, String said, Sink sink) throws Exception {
        long now = System.currentTimeMillis();
        if (now - lastAt > FORGET_AFTER) {
            history.clear();
            geminiHistory.clear();
        }
        lastAt = now;
        if (gemini()) {
            int mark = geminiHistory.size();
            geminiHistory.add(new JSONObject()
                    .put("type", "user_input")
                    .put("content", new JSONArray().put(new JSONObject().put("type", "text").put("text", said))));
            trimGemini();
            try {
                return geminiChat(c, sink);
            } catch (Exception e) {
                while (geminiHistory.size() > mark) geminiHistory.remove(geminiHistory.size() - 1);
                throw e;
            }
        }
        history.add(new JSONObject().put("role", "user").put("content", said));
        trim();
        try {
            return openai() ? chatgpt(c, sink) : claude(c, sink);
        } catch (Exception e) {
            while (!history.isEmpty() && !"user".equals(history.get(history.size() - 1).optString("role"))) history.remove(history.size() - 1);
            if (!history.isEmpty()) history.remove(history.size() - 1);   // the question that failed
            throw e;
        }
    }

    private static void trim() {
        while (history.size() > 24 || (!history.isEmpty() && !"user".equals(history.get(0).optString("role")) && history.size() > 1)) {
            history.remove(0);
        }
    }

    private static void trimGemini() {
        while (geminiHistory.size() > 24
                || (!geminiHistory.isEmpty() && !"user_input".equals(geminiHistory.get(0).optString("type")) && geminiHistory.size() > 1)) {
            geminiHistory.remove(0);
        }
    }

    static String system(Context c) {
        return BASE_SYSTEM + TOOL_INSTRUCTIONS + Memory.prompt(c)
                + " Сейчас " + new SimpleDateFormat("EEEE, d MMMM yyyy, HH:mm", new Locale("ru")).format(new Date()) + ".";
    }

    // MARK: - Gemini (turns mode)

    private static String geminiChat(Context c, Sink sink) throws Exception {
        JSONArray tools = Gemini.interactionsTools(TvTools.schemas(c), true, true);
        String sys = system(c) + ReelsActivity.nowShowing(c);
        StringBuilder spoken = new StringBuilder();
        for (int round = 0; round < 4; round++) {
            JSONArray input = new JSONArray();
            for (JSONObject step : geminiHistory) input.put(step);
            List<JSONObject> modelSteps = new ArrayList<>();
            List<JSONObject> calls = new ArrayList<>();
            String piece = Gemini.chatStream(Config.GEMINI_MODEL, sys, input, tools, delta -> {
                spoken.append(delta);
                sink.text(delta);
            }, modelSteps, calls, activeConn);
            if (!piece.isEmpty() && spoken.length() == 0) spoken.append(piece);
            for (JSONObject s : modelSteps) geminiHistory.add(s);
            if (calls.isEmpty()) return spoken.toString().trim();

            for (JSONObject fc : calls) {
                String name = fc.optString("name");
                String callId = fc.optString("id");
                JSONObject args = fc.optJSONObject("arguments");
                if (args == null) args = new JSONObject();
                String result;
                try {
                    result = TvTools.run(c, name, args);
                } catch (Exception e) {
                    result = "Не получилось: " + e.getMessage();
                }
                AppLog.w("voice: " + name + " " + args + " -> " + result);
                geminiHistory.add(new JSONObject()
                        .put("type", "function_result")
                        .put("name", name)
                        .put("call_id", callId)
                        .put("result", new JSONArray().put(new JSONObject().put("type", "text").put("text", result))));
            }
        }
        return spoken.toString().trim();
    }

    // MARK: - ChatGPT

    private static String chatgpt(Context c, Sink sink) throws Exception {
        StringBuilder spoken = new StringBuilder();
        String sys = system(c) + ReelsActivity.nowShowing(c);
        for (int round = 0; round < 4; round++) {
            JSONArray messages = new JSONArray().put(new JSONObject().put("role", "system").put("content", sys));
            for (JSONObject m : history) messages.put(m);
            JSONObject req = new JSONObject().put("model", Config.OPENAI_MODEL).put("max_completion_tokens", 500).put("stream", true)
                    .put("messages", messages).put("tools", TvTools.schemas(c)).put("tool_choice", "auto");
            req.put("store", false);
            if (Config.OPENAI_MODEL.matches("gpt-[5-9].*")) req.put("reasoning_effort", "none");
            HttpURLConnection conn = open("https://api.openai.com/v1/chat/completions");
            conn.setRequestProperty("Authorization", "Bearer " + Config.OPENAI_KEY);
            activeConn.set(conn);
            StringBuilder text = new StringBuilder();
            Map<Integer, String[]> calls = new TreeMap<>();   // {id, name, arguments}
            try {
                try (OutputStream out = conn.getOutputStream()) {
                    out.write(req.toString().getBytes(StandardCharsets.UTF_8));
                }
                int code = conn.getResponseCode();
                if (code != 200) {
                    throw new IOException("ChatGPT: HTTP " + code + (code == 401 ? " (неверный ключ)" : code == 429 ? " (лимит или нет оплаты)"
                            : code == 403 ? " (OpenAI не пускает с этого адреса)" : ""));
                }
                try (BufferedReader r = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    for (String line; (line = r.readLine()) != null; ) {
                        if (!line.startsWith("data:")) continue;
                        String data = line.substring(5).trim();
                        if (data.equals("[DONE]")) break;
                        JSONArray choices = new JSONObject(data).optJSONArray("choices");
                        if (choices == null || choices.length() == 0) continue;
                        JSONObject delta = choices.getJSONObject(0).optJSONObject("delta");
                        if (delta == null) continue;
                        String piece = delta.optString("content", "");
                        if (!piece.isEmpty() && !delta.isNull("content")) {
                            text.append(piece);
                            spoken.append(piece);
                            sink.text(piece);
                        }
                        JSONArray tc = delta.optJSONArray("tool_calls");
                        for (int i = 0; tc != null && i < tc.length(); i++) {
                            JSONObject t = tc.getJSONObject(i);
                            String[] call = calls.get(t.optInt("index"));
                            if (call == null) calls.put(t.optInt("index"), call = new String[] {"", "", ""});
                            if (t.has("id") && !t.isNull("id")) call[0] = t.optString("id");
                            JSONObject f = t.optJSONObject("function");
                            if (f != null) {
                                if (f.has("name") && !f.isNull("name")) call[1] += f.optString("name");
                                if (f.has("arguments") && !f.isNull("arguments")) call[2] += f.optString("arguments");
                            }
                        }
                    }
                }
            } finally {
                activeConn.compareAndSet(conn, null);
                conn.disconnect();
            }
            if (calls.isEmpty()) {
                history.add(new JSONObject().put("role", "assistant").put("content", text.toString()));
                return spoken.toString().trim();
            }
            JSONArray toolCalls = new JSONArray();
            for (String[] call : calls.values()) {
                toolCalls.put(new JSONObject().put("id", call[0]).put("type", "function")
                        .put("function", new JSONObject().put("name", call[1]).put("arguments", call[2].isEmpty() ? "{}" : call[2])));
            }
            history.add(new JSONObject().put("role", "assistant").put("content", text.length() == 0 ? JSONObject.NULL : text.toString())
                    .put("tool_calls", toolCalls));
            for (String[] call : calls.values()) {
                String result;
                try {
                    result = TvTools.run(c, call[1], new JSONObject(call[2].isEmpty() ? "{}" : call[2]));
                } catch (Exception e) {
                    result = "Не получилось: " + e.getMessage();
                }
                AppLog.w("voice: " + call[1] + " " + call[2] + " -> " + result);
                history.add(new JSONObject().put("role", "tool").put("tool_call_id", call[0]).put("content", result));
            }
        }
        return spoken.toString().trim();
    }

    // MARK: - Claude (text only)

    private static String claude(Context context, Sink sink) throws Exception {
        JSONArray messages = new JSONArray();
        for (JSONObject m : history) {
            String role = m.optString("role"), content = m.optString("content", "");
            if ((role.equals("user") || role.equals("assistant")) && !content.isEmpty() && !m.has("tool_calls")) messages.put(m);
        }
        String sys = BASE_SYSTEM + ReelsActivity.nowShowing(context)
                + " Сейчас " + new SimpleDateFormat("EEEE, d MMMM yyyy, HH:mm", new Locale("ru")).format(new Date()) + ".";
        JSONObject req = new JSONObject().put("model", Config.ASSISTANT_MODEL).put("max_tokens", 400).put("system", sys)
                .put("messages", messages);
        HttpURLConnection c = open("https://api.anthropic.com/v1/messages");
        c.setRequestProperty("x-api-key", Config.ANTHROPIC_KEY);
        c.setRequestProperty("anthropic-version", "2023-06-01");
        activeConn.set(c);
        try {
            try (OutputStream out = c.getOutputStream()) {
                out.write(req.toString().getBytes(StandardCharsets.UTF_8));
            }
            int code = c.getResponseCode();
            String body = read(code == 200 ? c.getInputStream() : c.getErrorStream());
            if (code != 200) throw new IOException("Claude: HTTP " + code + (code == 401 ? " (неверный ключ)" : ""));
            JSONArray content = new JSONObject(body).getJSONArray("content");
            StringBuilder text = new StringBuilder();
            for (int i = 0; i < content.length(); i++) text.append(content.getJSONObject(i).optString("text"));
            String reply = text.toString().trim();
            history.add(new JSONObject().put("role", "assistant").put("content", reply));
            sink.text(reply);
            return reply;
        } finally {
            activeConn.compareAndSet(c, null);
            c.disconnect();
        }
    }

    private static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(40000);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("content-type", "application/json");
        return c;
    }

    private static String read(InputStream in) throws IOException {
        if (in == null) return "";
        try (InputStream s = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = s.read(buf)) > 0) out.write(buf, 0, n);
            return out.toString("UTF-8");
        }
    }
}
