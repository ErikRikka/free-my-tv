package io.freemytv;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.SoundPool;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Soft click for the home screen (moving focus and opening). The app synthesizes the sound itself (a short, low
 * "tock"), writes it once as a WAV in the cache and plays it quietly through SoundPool. It only plays on the home
 * screen, never inside apps.
 */
final class Click {
    private static final int RATE = 48_000;
    private SoundPool pool;
    private volatile int move, open;
    private volatile boolean moveOwn, released;

    Click(Context c) {
        final Context app = c.getApplicationContext();
        new Thread(() -> {
            SoundPool p = null;
            try {
                p = new SoundPool.Builder().setMaxStreams(3).setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()).build();
                int m = own(app, p, "click-move.wav");
                if (m == 0) m = p.load(wav(app, "click-move.wav", 1450f, 0.009f, 0.030f), 1);
                int o = p.load(wav(app, "click-open.wav", 880f, 0.022f, 0.090f), 1);
                synchronized (Click.this) {
                    if (released) {
                        p.release();
                    } else {
                        pool = p;
                        move = m;
                        open = o;
                    }
                }
            } catch (IOException | RuntimeException e) {
                AppLog.w("click sound unavailable: " + e.getMessage());
                if (p != null) p.release();
                release();
            }
        }, "click-init").start();
    }

    /** local-assets/<name> (built into the APK, never committed): your own sound for the focus move; 0 when absent. */
    private int own(Context c, SoundPool p, String name) {
        try (android.content.res.AssetFileDescriptor fd = c.getAssets().openFd(name)) {
            moveOwn = true;
            return p.load(fd, 1);
        } catch (IOException e) {
            return 0;
        }
    }

    void move() {
        SoundPool p = pool;
        int id = move;
        if (p != null && id != 0) p.play(id, moveOwn ? 0.15f : 0.14f, moveOwn ? 0.15f : 0.14f, 1, 0, 1f);
    }

    void open() {
        SoundPool p = pool;
        int id = open;
        if (p != null && id != 0) p.play(id, 0.18f, 0.18f, 1, 0, 1f);
    }

    synchronized void release() {
        released = true;
        if (pool != null) pool.release();
        pool = null;
        move = open = 0;
    }

    /** Sine wave plus one harmonic, 1.5 ms attack (no pop) and exponential decay. */
    private static String wav(Context c, String name, float freq, float decay, float seconds) throws IOException {
        File f = new File(c.getCacheDir(), name);
        if (f.exists() && f.length() > 44) return f.getPath();
        int n = Math.round(RATE * seconds);
        ByteBuffer b = ByteBuffer.allocate(44 + n * 2).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes("US-ASCII")).putInt(36 + n * 2).put("WAVE".getBytes("US-ASCII"));
        b.put("fmt ".getBytes("US-ASCII")).putInt(16).putShort((short) 1).putShort((short) 1)
                .putInt(RATE).putInt(RATE * 2).putShort((short) 2).putShort((short) 16);
        b.put("data".getBytes("US-ASCII")).putInt(n * 2);
        for (int i = 0; i < n; i++) {
            double t = (double) i / RATE;
            double env = Math.min(1, t / 0.0015) * Math.exp(-t / decay);
            double s = 0.75 * Math.sin(2 * Math.PI * freq * t) + 0.25 * Math.sin(2 * Math.PI * freq * 2.01 * t);
            b.putShort((short) Math.round(s * env * 0.7 * Short.MAX_VALUE));
        }
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(b.array());
        }
        return f.getPath();
    }
}
