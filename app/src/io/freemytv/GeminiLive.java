package io.freemytv;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.AudioEffect;
import android.os.Build;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Live bidirectional voice conversation via Gemini Live API (`BidiGenerateContent` over TLS WebSocket):
 * streams 16 kHz PCM mic audio in, plays 24 kHz PCM voice out, supports Google Search grounding and TvTools.
 */
final class GeminiLive implements LiveSession {
    private static final int MIC_RATE = 16000;
    private static final int OUT_RATE = 24000;
    private static final byte[] FLUSH = new byte[0];

    private final Context context;
    private final Live.Screen screen;
    private final BlockingQueue<byte[]> audio = new LinkedBlockingQueue<>();
    private final ExecutorService sender = Executors.newSingleThreadExecutor();
    private final Object writing = new Object(), lines = new Object(), micLock = new Object();
    private final Set<String> cancelledTools = Collections.synchronizedSet(new HashSet<>());
    private final SecureRandom random = new SecureRandom();

    private volatile boolean closed, setupReady, interrupted, leaving, saidBye, micAsleep, micOff, responding;
    private volatile long lastSpoke, playUntil, lastHeard = System.currentTimeMillis();
    private volatile SSLSocket socket;
    private volatile OutputStream out;
    private volatile AudioTrack track;
    private volatile boolean echoCancel;

    private final StringBuilder heardTurn = new StringBuilder(), answerTurn = new StringBuilder();
    private final JSONArray transcript = new JSONArray();
    private final long[] tokens = new long[3]; // input, output, total
    private long pingAt;

    GeminiLive(Context c, Live.Screen s) {
        context = c;
        screen = s;
    }

    @Override public void run() throws Exception {
        log("gemini live start, " + Config.GEMINI_LIVE_MODEL);
        Thread player = null, mic = null;
        try {
            connect();
            track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setAudioFormat(new AudioFormat.Builder().setSampleRate(OUT_RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setBufferSizeInBytes(Math.max(AudioTrack.getMinBufferSize(OUT_RATE, AudioFormat.CHANNEL_OUT_MONO,
                            AudioFormat.ENCODING_PCM_16BIT) * 2, OUT_RATE / 5 * 2))
                    .setTransferMode(AudioTrack.MODE_STREAM).build();
            track.play();
            player = new Thread(this::play, "gemini-live-player");
            mic = new Thread(this::listen, "gemini-live-mic");
            player.start();
            send(setupMessage());
            mic.start();
            read();
        } catch (IOException e) {
            if (!closed) throw e;
        } finally {
            close();
            if (mic != null) mic.join(1500);
            if (player != null) player.join(3000);
            AudioTrack t = track;
            if (t != null && (player == null || !player.isAlive())) {
                try {
                    t.release();
                } catch (RuntimeException ignored) {
                }
            }
            sender.shutdownNow();
            log("gemini live tokens: in " + tokens[0] + ", out " + tokens[1] + ", total " + tokens[2]);
            save();
        }
    }

    @Override public void button() {
        if (micAsleep) {
            wake();
            return;
        }
        if (speaking() || !audio.isEmpty() || responding) {
            log("gemini mic button: cut off, listening");
            interrupted = true;
            audio.clear();
            audio.add(FLUSH);
            lastSpoke = 0;
            responding = false;
            micOff = false;
            lastHeard = System.currentTimeMillis();
            screen.show("● Слушаю…", "", "");
        } else if (micOff) {
            micOff = false;
            lastHeard = System.currentTimeMillis();
            log("gemini mic on");
            screen.show("● Слушаю…", "", "");
        } else {
            micOff = true;
            lastHeard = System.currentTimeMillis();
            log("gemini mic off");
            screen.show("Микрофон выключен", "", "Нажми кнопку микрофона, чтобы говорить");
            sendAsync(() -> {
                try {
                    send(new JSONObject().put("realtimeInput", new JSONObject().put("audioStreamEnd", true)));
                } catch (Exception ignored) {
                }
            });
        }
    }

    @Override public void close() {
        closed = true;
        interrupted = true;
        audio.clear();
        audio.add(FLUSH);
        synchronized (micLock) {
            micAsleep = false;
            micLock.notifyAll();
        }
        SSLSocket s = socket;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    @Override public boolean leftForApp() {
        return leaving;
    }

    private void sendAsync(Runnable r) {
        if (closed || sender.isShutdown()) return;
        try {
            sender.execute(r);
        } catch (Exception ignored) {
        }
    }

    private JSONObject setupMessage() throws Exception {
        JSONArray fnDecls = Gemini.liveFunctionDeclarations(TvTools.schemas(context), true);
        fnDecls.put(new JSONObject()
                .put("name", "end_conversation")
                .put("description", "Закончить разговор, когда собеседник прощается или просит замолчать. Перед этим попрощайся."));

        JSONArray tools = new JSONArray()
                .put(new JSONObject().put("googleSearch", new JSONObject()))
                .put(new JSONObject().put("functionDeclarations", fnDecls));

        String instructions = Brain.system(context) + ReelsActivity.nowShowing(context)
                + " Это живой голосовой разговор: говори естественно, с интонацией, как человек, коротко, не повторяй вопрос."
                + " Если тебя перебили, не извиняйся, просто слушай. Для свежих фактов, новостей, курсов и спорта используй встроенный поиск Google.";

        JSONObject setup = new JSONObject()
                .put("model", "models/" + Config.GEMINI_LIVE_MODEL)
                .put("generationConfig", new JSONObject()
                        .put("responseModalities", new JSONArray().put("AUDIO"))
                        .put("speechConfig", new JSONObject().put("voiceConfig",
                                new JSONObject().put("prebuiltVoiceConfig", new JSONObject().put("voiceName", Config.GEMINI_VOICE)))))
                .put("systemInstruction", new JSONObject().put("parts",
                        new JSONArray().put(new JSONObject().put("text", instructions))))
                .put("inputAudioTranscription", new JSONObject())
                .put("outputAudioTranscription", new JSONObject())
                .put("contextWindowCompression", new JSONObject().put("slidingWindow", new JSONObject()))
                .put("tools", tools);
        return new JSONObject().put("setup", setup);
    }

    private void handle(JSONObject e) throws Exception {
        if (e.has("setupComplete")) {
            setupReady = true;
            log("gemini live setupComplete");
            screen.show("● Говорите", "", "");
            return;
        }
        JSONObject usage = e.optJSONObject("usageMetadata");
        if (usage != null) {
            tokens[0] = Math.max(tokens[0], usage.optLong("promptTokenCount"));
            tokens[1] = Math.max(tokens[1], usage.optLong("responseTokenCount"));
            tokens[2] = Math.max(tokens[2], usage.optLong("totalTokenCount"));
        }
        if (e.has("goAway")) {
            log("gemini live goAway: " + e.optJSONObject("goAway"));
            close();
            return;
        }
        JSONObject cancel = e.optJSONObject("toolCallCancellation");
        if (cancel != null) {
            JSONArray ids = cancel.optJSONArray("ids");
            for (int i = 0; ids != null && i < ids.length(); i++) {
                String id = ids.optString(i);
                if (!id.isEmpty()) cancelledTools.add(id);
            }
        }
        JSONObject toolCall = e.optJSONObject("toolCall");
        if (toolCall != null) {
            JSONArray fcs = toolCall.optJSONArray("functionCalls");
            if (fcs != null && fcs.length() > 0) runTools(fcs);
        }
        JSONObject sc = e.optJSONObject("serverContent");
        if (sc == null) return;

        if (sc.optBoolean("interrupted")) {
            interrupted = true;
            audio.clear();
            audio.add(FLUSH);
            lastSpoke = 0;
            responding = false;
            answerTurn.setLength(0);
            screen.show("● Слушаю…", heardTurn.length() > 0 ? "«" + heardTurn.toString().trim() + "»" : "", "");
        }

        JSONObject inTr = sc.optJSONObject("inputTranscription");
        if (inTr != null) {
            String t = inTr.optString("text");
            if (!t.isEmpty()) {
                lastHeard = System.currentTimeMillis();
                heardTurn.append(t);
                screen.show("", "«" + heardTurn.toString().trim() + "»", answerTurn.toString().trim());
            }
        }

        JSONObject outTr = sc.optJSONObject("outputTranscription");
        if (outTr != null) {
            String t = outTr.optString("text");
            if (!t.isEmpty()) {
                responding = true;
                interrupted = false;
                answerTurn.append(t);
                String h = heardTurn.length() > 0 ? "«" + heardTurn.toString().trim() + "»" : "";
                screen.show("", h, answerTurn.toString().trim());
            }
        }

        JSONObject modelTurn = sc.optJSONObject("modelTurn");
        if (modelTurn != null) {
            JSONArray parts = modelTurn.optJSONArray("parts");
            for (int i = 0; parts != null && i < parts.length(); i++) {
                JSONObject part = parts.optJSONObject(i);
                if (part == null) continue;
                JSONObject inline = part.optJSONObject("inlineData");
                if (inline != null && !interrupted) {
                    String data = inline.optString("data");
                    if (!data.isEmpty()) {
                        responding = true;
                        audio.add(Base64.decode(data, Base64.DEFAULT));
                    }
                }
            }
        }

        if (sc.optBoolean("turnComplete")) {
            responding = false;
            if (!interrupted) audio.add(new byte[OUT_RATE / 3 * 2]);
            String u = heardTurn.toString().trim();
            String a = answerTurn.toString().trim();
            if (!u.isEmpty()) {
                log("live heard «" + u + "»");
                said("user", u);
            }
            if (!a.isEmpty()) said("assistant", a);
            heardTurn.setLength(0);
            answerTurn.setLength(0);
            if (leaving) {
                new Thread(() -> {
                    drain();
                    close();
                }, "gemini-live-leave").start();
            }
        }
    }

    private void runTools(JSONArray fcs) {
        new Thread(() -> {
            try {
                JSONArray responses = new JSONArray();
                for (int i = 0; i < fcs.length(); i++) {
                    JSONObject fc = fcs.optJSONObject(i);
                    if (fc == null) continue;
                    String id = fc.optString("id");
                    String name = fc.optString("name");
                    if (cancelledTools.remove(id)) continue;
                    JSONObject args = fc.optJSONObject("args");
                    if (args == null) args = fc.optJSONObject("arguments");
                    if (args == null) args = new JSONObject();

                    String result;
                    if ("end_conversation".equals(name)) {
                        saidBye = true;
                        result = "Разговор закончен.";
                    } else {
                        try {
                            TvTools.left = false;
                            result = TvTools.run(context, name, args);
                            if (TvTools.left) leaving = true;
                        } catch (Exception ex) {
                            result = "Не получилось: " + ex.getMessage();
                        }
                    }
                    log(name + " " + args + " -> " + result);
                    said("assistant", "[" + name + " " + args + " -> " + result + "]");
                    if (cancelledTools.remove(id)) continue;
                    JSONObject respObj = new JSONObject().put("name", name).put("response", new JSONObject().put("result", result));
                    if (!id.isEmpty()) respObj.put("id", id);
                    responses.put(respObj);
                }
                if (responses.length() > 0 && !closed) {
                    send(new JSONObject().put("toolResponse", new JSONObject().put("functionResponses", responses)));
                }
                if (saidBye) {
                    sleep(300);
                    drain();
                    close();
                }
            } catch (Exception ex) {
                log("gemini live tools " + ex);
            }
        }, "gemini-live-tools").start();
    }

    private void drain() {
        long until = System.currentTimeMillis() + 15_000;
        while (!closed && System.currentTimeMillis() < until && (!audio.isEmpty() || speaking())) sleep(50);
    }

    private boolean speaking() {
        return System.currentTimeMillis() < playUntil;
    }

    private void said(String role, String text) {
        if (text.trim().isEmpty()) return;
        synchronized (lines) {
            try {
                transcript.put(new JSONObject().put("role", role).put("content", text.trim()));
            } catch (Exception ignored) {
            }
        }
    }

    private void save() {
        final String dump;
        final int count;
        synchronized (lines) {
            if (transcript.length() == 0) return;
            dump = transcript.toString();
            count = transcript.length();
        }
        new Thread(() -> {
            try {
                String sys = "Это запись голосового разговора с помощником на телевизоре. Верни ТОЛЬКО JSON-объект вида "
                        + "{\"title\":\"...\",\"summary\":\"...\",\"new_facts\":[\"...\"]}. "
                        + "title: название в 3-6 слов; summary: одно короткое предложение о чём говорили (для памяти помощника); "
                        + "new_facts: новые долговременные факты о собеседнике и его близких (имя, вкусы, привычки, планы, просьбы), "
                        + "каждый короткой фразой от третьего лица, без того, что уже есть в памяти, и без сиюминутного (погода, фильмы). "
                        + "Если новых фактов нет, верни пустой массив []. Память сейчас:" + Memory.prompt(context);
                String out = Gemini.text(Config.GEMINI_MODEL, sys, dump, 600, false, 30_000);
                int a = out.indexOf('{'), b = out.lastIndexOf('}');
                if (a >= 0 && b > a) {
                    JSONObject memo = new JSONObject(out.substring(a, b + 1));
                    Memory.afterConversation(context, memo.optString("summary"), memo.optJSONArray("new_facts"));
                    log("gemini memory saved (" + count + " lines): " + memo.optString("summary"));
                }
            } catch (Exception e) {
                log("conversation not saved: " + e);
            }
        }, "gemini-live-save").start();
    }

    // MARK: - Mic & Playback

    private void listen() {
        long reopened = 0;
        while (!closed) {
            if (!setupReady) {
                sleep(30);
                continue;
            }
            if (!record()) return;
            if (System.currentTimeMillis() - reopened > 8000) {
                log("gemini mic went silent, reopening");
                sleep(1500);
                reopened = System.currentTimeMillis();
                continue;
            }
            log("gemini mic asleep, waiting for mic button");
            micAsleep = true;
            screen.show("Микрофон пульта уснул", "", "Нажми кнопку микрофона, чтобы продолжить");
            long until = System.currentTimeMillis() + 180_000;
            while (micAsleep && !closed && System.currentTimeMillis() < until) {
                ping();
                synchronized (micLock) {
                    try {
                        if (micAsleep) micLock.wait(1000);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
            if (micAsleep) {
                close();
                return;
            }
            reopened = 0;
            lastHeard = System.currentTimeMillis();
            screen.show("● Говорите", "", "");
        }
    }

    private void wake() {
        log("gemini mic button: waking mic");
        synchronized (micLock) {
            micAsleep = false;
            micLock.notifyAll();
        }
    }

    private boolean record() {
        echoCancel = false;
        int size = Math.max(AudioRecord.getMinBufferSize(MIC_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), 8192);
        AudioRecord r = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, MIC_RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, size * 2);
        AcousticEchoCanceler aec = null;
        try {
            if (r.getState() != AudioRecord.STATE_INITIALIZED) throw new IllegalStateException("микрофон недоступен");
            AudioDeviceInfo usb = usbMic();
            if (usb != null) r.setPreferredDevice(usb);
            if (AcousticEchoCanceler.isAvailable() && (aec = AcousticEchoCanceler.create(r.getAudioSessionId())) != null) {
                echoCancel = aec.setEnabled(true) == AudioEffect.SUCCESS;
            }
            log("gemini mic, echo cancel " + echoCancel);
            r.startRecording();
            short[] in = new short[MIC_RATE / 10]; // 100 ms
            byte[] pcm16 = new byte[in.length * 2];
            long levelAt = System.currentTimeMillis(), lastSound = levelAt;
            double loudest = 0;
            while (!closed) {
                int n = r.read(in, 0, in.length);
                if (n < 0) {
                    log("gemini mic read error " + n);
                    return false;
                }
                if (n == 0) {
                    sleep(10);
                    continue;
                }
                int peak = 0;
                for (int i = 0; i < n; i++) {
                    short v = in[i];
                    peak = Math.max(peak, Math.abs(v));
                    pcm16[2 * i] = (byte) v;
                    pcm16[2 * i + 1] = (byte) (v >> 8);
                }
                loudest = Math.max(loudest, peak);
                long now = System.currentTimeMillis();
                if (peak > 60 || usb != null || micOff) lastSound = now;
                else if (now - lastSound > 3000) return true;

                if (now - levelAt > 2000) {
                    log("gemini mic level " + (int) loudest + (micOff ? " (muted)" : ""));
                    loudest = 0;
                    levelAt = now;
                }
                if (!interrupted && (speaking() || !audio.isEmpty())) lastSpoke = now;
                ping();

                boolean deaf = micOff || (!echoCancel && now - lastSpoke < 400);
                if (!deaf) {
                    send(new JSONObject().put("realtimeInput", new JSONObject().put("audio", new JSONObject()
                            .put("mimeType", "audio/pcm;rate=16000")
                            .put("data", Base64.encodeToString(pcm16, 0, n * 2, Base64.NO_WRAP)))));
                }
                long idleLimit = micOff ? 300_000 : 180_000;
                if (!speaking() && audio.isEmpty() && now - lastHeard > idleLimit) {
                    log("gemini live, idle timeout");
                    close();
                }
            }
        } catch (Exception e) {
            if (!closed) log("gemini mic " + e);
            close();
        } finally {
            r.release();
            if (aec != null) aec.release();
        }
        return false;
    }

    private AudioDeviceInfo usbMic() {
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
            int t = d.getType();
            if (t == AudioDeviceInfo.TYPE_USB_DEVICE || t == AudioDeviceInfo.TYPE_USB_HEADSET) return d;
        }
        return null;
    }

    private void play() {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        try {
            while (!closed || !audio.isEmpty()) {
                byte[] chunk = audio.poll(200, TimeUnit.MILLISECONDS);
                if (chunk == null) {
                    if (head.size() > 0) {
                        write(head.toByteArray());
                        head.reset();
                    }
                    continue;
                }
                if (chunk == FLUSH) {
                    head.reset();
                    track.pause();
                    track.flush();
                    playUntil = 0;
                    track.play();
                    continue;
                }
                if (!speaking() && head.size() < OUT_RATE / 4 * 2) {
                    head.write(chunk, 0, chunk.length);
                    if (head.size() < OUT_RATE / 4 * 2) continue;
                    chunk = head.toByteArray();
                    head.reset();
                }
                write(chunk);
            }
        } catch (InterruptedException | IllegalStateException ignored) {
        } finally {
            AudioTrack t = track;
            if (t != null) {
                try {
                    t.release();
                } catch (RuntimeException ignored) {
                }
            }
        }
    }

    private void write(byte[] pcm) {
        int len = pcm.length & ~1;
        for (int off = 0; off < len && !interrupted; ) {
            int n = track.write(pcm, off, len - off);
            if (n <= 0) break;
            long now = System.currentTimeMillis(), startsAt = Math.max(playUntil, now);
            off += n;
            playUntil = startsAt + n / 2 * 1000L / OUT_RATE;
        }
    }

    // MARK: - WebSocket

    private void connect() throws IOException {
        String host = "generativelanguage.googleapis.com";
        Socket plain = new Socket();
        plain.connect(new InetSocketAddress(host, 443), 8000);
        socket = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault()).createSocket(plain, host, 443, true);
        socket.setSoTimeout(10_000);
        socket.startHandshake();
        if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, socket.getSession())) {
            socket.close();
            throw new IOException("Gemini live: сертификат не от " + host);
        }
        out = socket.getOutputStream();
        byte[] nonce = new byte[16];
        random.nextBytes(nonce);
        String path = "/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=" + Config.GEMINI_KEY.trim();
        out.write(("GET " + path + " HTTP/1.1\r\nHost: " + host
                + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Key: "
                + Base64.encodeToString(nonce, Base64.NO_WRAP) + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
        InputStream in = socket.getInputStream();
        StringBuilder head = new StringBuilder();
        while (!head.toString().endsWith("\r\n\r\n")) {
            int b = in.read();
            if (b < 0) throw new IOException("gemini live: connection closed");
            head.append((char) b);
            if (head.length() > 16384) throw new IOException("gemini live: header too large");
        }
        socket.setSoTimeout(45_000);
        String status = head.substring(0, head.indexOf("\r\n"));
        if (!status.contains(" 101 ")) {
            throw new IOException("Gemini live: " + status + (status.contains(" 401 ") || status.contains(" 403 ")
                    ? " (неверный gemini_key)" : ""));
        }
    }

    private void read() throws Exception {
        InputStream in = socket.getInputStream();
        ByteArrayOutputStream msg = new ByteArrayOutputStream();
        while (!closed) {
            int b0 = in.read(), b1 = in.read();
            if (b0 < 0 || b1 < 0) break;
            long n = b1 & 0x7F;
            if (n == 126) n = (next(in) << 8) | next(in);
            else if (n == 127) {
                n = 0;
                for (int i = 0; i < 8; i++) n = (n << 8) | next(in);
            }
            if (n < 0 || n > 16_000_000) throw new IOException("gemini live: frame of " + n + " bytes");
            byte[] p = new byte[(int) n];
            for (int off = 0; off < n; ) {
                int r = in.read(p, off, (int) n - off);
                if (r < 0) throw new IOException("gemini live: connection closed");
                off += r;
            }
            int op = b0 & 0x0F;
            if (op == 8) break;
            if (op == 9) {
                frame(0xA, p);
                continue;
            }
            if (op == 0xA) continue;
            msg.write(p);
            if ((b0 & 0x80) != 0) {
                handle(new JSONObject(msg.toString("UTF-8")));
                msg.reset();
            }
        }
    }

    private void ping() {
        long now = System.currentTimeMillis();
        if (now - pingAt < 15_000) return;
        pingAt = now;
        try {
            frame(0x9, new byte[0]);
        } catch (IOException e) {
            close();
        }
    }

    private static int next(InputStream in) throws IOException {
        int b = in.read();
        if (b < 0) throw new IOException("gemini live: connection closed");
        return b;
    }

    private void send(JSONObject o) throws IOException {
        frame(0x1, o.toString().getBytes(StandardCharsets.UTF_8));
    }

    private void frame(int op, byte[] data) throws IOException {
        synchronized (writing) {
            if (out == null) return;
            ByteArrayOutputStream f = new ByteArrayOutputStream(data.length + 14);
            f.write(0x80 | op);
            if (data.length < 126) f.write(0x80 | data.length);
            else if (data.length < 65536) {
                f.write(0x80 | 126);
                f.write(data.length >> 8);
                f.write(data.length);
            } else {
                f.write(0x80 | 127);
                for (int i = 7; i >= 0; i--) f.write((int) ((long) data.length >> (8 * i)));
            }
            byte[] mask = new byte[4];
            random.nextBytes(mask);
            f.write(mask, 0, 4);
            for (int i = 0; i < data.length; i++) f.write(data[i] ^ mask[i & 3]);
            f.writeTo(out);
            out.flush();
        }
    }

    private void log(String message) {
        Live.note(context, message);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }
}
