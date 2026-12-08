package io.freemytv;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Speaks the answer sentence by sentence. Prefers Gemini TTS (`gemini_key`) or OpenAI TTS (`openai_key`):
 * raw 24 kHz PCM streamed straight into an AudioTrack while the next sentences fetch in parallel.
 * Falls back to the TV's built-in TTS when no cloud key is available or cloud synthesis fails.
 */
final class Speaker {
    private static final int RATE = 24000;
    private static final byte[] END = new byte[0];

    private final Context context;
    private final boolean useGemini = Gemini.enabled();
    private final boolean useOpenAi = !useGemini && !Config.OPENAI_KEY.trim().isEmpty();
    private final boolean cloud = useGemini || useOpenAi;
    private volatile boolean cloudBroken;
    private final ExecutorService fetchers = Executors.newFixedThreadPool(2);
    private final ExecutorService localTts = Executors.newSingleThreadExecutor();
    private final BlockingQueue<BlockingQueue<byte[]>> playlist = new LinkedBlockingQueue<>();
    private final Object ttsLock = new Object();

    private volatile boolean stopped;
    private volatile int queued, played;
    private volatile BlockingQueue<byte[]> activeChunks;
    private Thread player;
    private volatile AudioTrack track;
    private volatile TextToSpeech tts;
    private volatile boolean ttsReady, ttsStarting;
    private volatile long written, playUntil;

    private final String instructions, voiceName;

    Speaker(Context c) {
        this(c, "Говори по-русски, живо и тепло, как добрый знакомый в разговоре, бодрым темпом, без пафоса.",
                Gemini.enabled() ? Config.GEMINI_VOICE : Config.OPENAI_VOICE);
    }

    /** With its own voice and way of speaking (the news feed reads like a radio host, the assistant talks like a friend). */
    Speaker(Context c, String instructions, String voiceName) {
        this.instructions = instructions;
        this.voiceName = voiceName;
        this.context = c.getApplicationContext();
        if (cloud) {
            player = new Thread(this::play, "speaker");
            player.start();
        } else {
            ensureTts();
        }
    }

    private void ensureTts() {
        synchronized (ttsLock) {
            if (stopped || tts != null || ttsStarting) return;
            ttsStarting = true;
            TextToSpeech t = new TextToSpeech(context, st -> {
                synchronized (ttsLock) {
                    ttsStarting = false;
                    if (stopped) {
                        if (tts != null) {
                            try { tts.shutdown(); } catch (RuntimeException ignored) {}
                            tts = null;
                        }
                        return;
                    }
                    if (st == TextToSpeech.SUCCESS && tts != null) {
                        tts.setLanguage(ttsLocale());
                        ttsReady = true;
                    }
                }
            });
            t.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override public void onStart(String utteranceId) {}
                @Override public void onDone(String utteranceId) { played++; }
                @Override public void onError(String utteranceId) { played++; }
            });
            tts = t;
        }
    }

    private static Locale ttsLocale() {
        String lang = Ui.language;
        if ("ru".equals(lang)) return new Locale("ru", "RU");
        if ("pt".equals(lang)) return new Locale("pt", "BR");
        if ("es".equals(lang)) return new Locale("es", "ES");
        if ("de".equals(lang)) return Locale.GERMANY;
        if ("en".equals(lang)) return Locale.US;
        return Locale.getDefault();
    }

    void say(String sentence) {
        String text = sentence.trim();
        if (text.isEmpty() || stopped) return;
        queued++;
        if (!cloud || cloudBroken) {
            speakWithTvAsync(text);
            return;
        }
        BlockingQueue<byte[]> chunks = new LinkedBlockingQueue<>();
        playlist.add(chunks);
        fetchers.execute(() -> fetch(text, chunks));
    }

    /** Waits until everything said so far has been heard. */
    void finish() {
        if (!cloud) {
            long deadline = System.currentTimeMillis() + 90_000;
            while (!stopped && played < queued && System.currentTimeMillis() < deadline) sleep(80);
            return;
        }
        long deadline = System.currentTimeMillis() + 90_000;
        while (!stopped && played < queued && System.currentTimeMillis() < deadline) sleep(60);
        sleep(120);
        while (!stopped && cloudBroken && tts != null && tts.isSpeaking()) sleep(80);
        AudioTrack t = track;
        if (t != null && !stopped) {
            long until = System.currentTimeMillis() + 3000;
            while (!stopped && System.currentTimeMillis() < until
                    && (System.currentTimeMillis() < playUntil || t.getPlaybackHeadPosition() < written)) {
                sleep(40);
            }
        }
    }

    /** How many of the lines said so far have been heard to the end (the news feed follows the voice with it). */
    int played() {
        return played;
    }

    void stop() {
        stopped = true;
        BlockingQueue<byte[]> active = activeChunks;
        if (active != null) active.add(END);
        BlockingQueue<byte[]> sentinel = new LinkedBlockingQueue<>();
        sentinel.add(END);
        playlist.add(sentinel);
        TextToSpeech tTts = tts;
        if (tTts != null) {
            try { tTts.stop(); } catch (RuntimeException ignored) {}
        }
        AudioTrack t = track;
        if (t != null) {
            try {
                t.pause();
                t.flush();
            } catch (RuntimeException ignored) {
            }
        }
        playUntil = 0;
    }

    void release() {
        stop();
        fetchers.shutdownNow();
        localTts.shutdownNow();
        Thread p = player;
        if (p != null) {
            p.interrupt();
            try {
                p.join(1500);
            } catch (InterruptedException ignored) {
            }
        }
        synchronized (ttsLock) {
            TextToSpeech tTts = tts;
            tts = null;
            ttsReady = false;
            if (tTts != null) {
                try { tTts.shutdown(); } catch (RuntimeException ignored) {}
            }
        }
        AudioTrack t = track;
        track = null;
        if (t != null) {
            try {
                t.release();
            } catch (RuntimeException ignored) {
            }
        }
    }

    private void speakWithTvAsync(String text) {
        ensureTts();
        if (stopped || localTts.isShutdown()) return;
        try {
            localTts.execute(() -> {
                for (int i = 0; i < 25 && !ttsReady && !stopped; i++) sleep(100);
                TextToSpeech t = tts;
                if (!stopped && ttsReady && t != null) {
                    try {
                        t.speak(text, TextToSpeech.QUEUE_ADD, null, "s" + System.nanoTime());
                        return;
                    } catch (RuntimeException ignored) {
                    }
                }
                if (!stopped) played++;
            });
        } catch (Exception ignored) {
        }
    }

    private void fetch(String text, BlockingQueue<byte[]> chunks) {
        boolean ok = false;
        long t0 = System.currentTimeMillis();
        try {
            if (useGemini) {
                final boolean[] logged = {false};
                Gemini.ttsStream(Config.GEMINI_TTS_MODEL, voiceName, instructions, text, new Gemini.AudioSink() {
                    @Override public void onChunk(byte[] pcm) {
                        if (pcm == null || pcm.length < 2 || stopped) return;
                        if (!logged[0]) {
                            logged[0] = true;
                            AppLog.w("voice: gemini tts first audio after " + (System.currentTimeMillis() - t0) + " ms (" + voiceName + ")");
                        }
                        int even = pcm.length & ~1;
                        chunks.add(even == pcm.length ? pcm : Arrays.copyOf(pcm, even));
                    }

                    @Override public boolean isStopped() {
                        return stopped;
                    }
                });
                ok = logged[0];
            } else if (useOpenAi) {
                JSONObject req = new JSONObject().put("model", Config.OPENAI_TTS_MODEL).put("voice", voiceName).put("input", text)
                        .put("response_format", "pcm").put("speed", Config.OPENAI_VOICE_SPEED)
                        .put("instructions", instructions);
                HttpURLConnection c = (HttpURLConnection) new URL("https://api.openai.com/v1/audio/speech").openConnection();
                c.setConnectTimeout(8000);
                c.setReadTimeout(30000);
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setRequestProperty("Authorization", "Bearer " + Config.OPENAI_KEY);
                c.setRequestProperty("content-type", "application/json");
                try {
                    try (OutputStream out = c.getOutputStream()) {
                        out.write(req.toString().getBytes(StandardCharsets.UTF_8));
                    }
                    if (c.getResponseCode() != 200) throw new IOException("TTS HTTP " + c.getResponseCode());
                    try (InputStream in = c.getInputStream()) {
                        byte[] buf = new byte[4800];   // 100 ms of audio
                        int n, have = 0;
                        while ((n = in.read(buf, have, buf.length - have)) > 0 && !stopped) {
                            if (!ok) AppLog.w("voice: tts first audio after " + (System.currentTimeMillis() - t0) + " ms (" + voiceName + ")");
                            have += n;
                            int whole = have & ~1;
                            if (whole == 0) continue;
                            chunks.add(Arrays.copyOf(buf, whole));
                            if (have > whole) buf[0] = buf[whole];
                            have -= whole;
                            ok = true;
                        }
                    }
                } finally {
                    c.disconnect();
                }
            }
        } catch (Exception e) {
            AppLog.w("voice: tts: " + e.getMessage());
        } finally {
            if (!ok && !stopped) {
                cloudBroken = true;
                speakWithTvAsync(text);
            }
            chunks.add(END);
        }
    }

    private void play() {
        int size = Math.max(AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT), 9600);
        AudioTrack t = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(Math.max(size * 4, RATE * 2)).setTransferMode(AudioTrack.MODE_STREAM).build();
        track = t;
        if (stopped) {
            try { t.release(); } catch (RuntimeException ignored) {}
            return;
        }
        try {
            t.play();
            while (!stopped) {
                BlockingQueue<byte[]> chunks = playlist.poll(500, TimeUnit.MILLISECONDS);
                if (chunks == null) continue;
                activeChunks = chunks;
                ByteArrayOutputStream head = new ByteArrayOutputStream();
                byte[] chunk;
                while (!stopped && (chunk = chunks.poll(35, TimeUnit.SECONDS)) != null && chunk != END) {
                    if (head != null) {   // 0.25 s in hand before the first sound, so the stream never runs dry mid-word
                        head.write(chunk, 0, chunk.length);
                        if (head.size() < RATE / 2) continue;
                        chunk = head.toByteArray();
                        head = null;
                    }
                    write(t, chunk);
                }
                if (head != null && head.size() > 0 && !stopped) write(t, head.toByteArray());
                activeChunks = null;
                while (!stopped && System.currentTimeMillis() < playUntil) sleep(40);
                if (!stopped) played++;
            }
        } catch (InterruptedException | IllegalStateException ignored) {
        }
    }

    private void write(AudioTrack t, byte[] pcm) {
        for (int off = 0; off < pcm.length && !stopped; ) {
            int n = t.write(pcm, off, pcm.length - off);
            if (n <= 0) break;
            long now = System.currentTimeMillis(), startsAt = Math.max(playUntil, now);
            off += n;
            written += n / 2;
            playUntil = startsAt + n / 2 * 1000L / RATE;
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }
}
