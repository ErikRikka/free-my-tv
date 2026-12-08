package io.freemytv;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Sleep timer shared across processes (`main` for TvTools/alarm, `:home` for HomeView) via atomic `files/sleep.json`.
 * Each press on the home screen steps off -> 15 -> 30 -> 60 -> 90 min -> off.
 */
public class SleepTimer extends BroadcastReceiver {
    static final int[] MINUTES = {0, 15, 30, 60, 90};
    private static final Object LOCK = new Object();

    private static File file(Context c) {
        return new File(c.getApplicationContext().getFilesDir(), "sleep.json");
    }

    private static long bootId() {
        return System.currentTimeMillis() - SystemClock.elapsedRealtime();
    }

    private static JSONObject read(Context c) {
        synchronized (LOCK) {
            File f = file(c);
            if (!f.exists()) return new JSONObject();
            try {
                JSONObject o = new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
                long savedBoot = o.optLong("boot", 0);
                // If TV rebooted (boot wall time shifted > 60 s), AlarmManager dropped the alarm -> treat as off
                if (savedBoot > 0 && Math.abs(savedBoot - bootId()) > 60_000L) {
                    write(c, 0, 0);
                    return new JSONObject();
                }
                return o;
            } catch (Exception e) {
                return new JSONObject();
            }
        }
    }

    private static void write(Context c, long until, int index) {
        synchronized (LOCK) {
            File f = file(c);
            File tmp = new File(f.getPath() + "." + android.os.Process.myPid() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                String json = new JSONObject().put("until", until).put("index", index).put("boot", until == 0 ? 0 : bootId()).toString();
                out.write(json.getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
                if (!tmp.renameTo(f)) {
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                }
            } catch (Exception ignored) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
    }

    /** Minutes left, or 0 when off. */
    static int left(Context c) {
        long until = read(c).optLong("until", 0);
        long ms = until - System.currentTimeMillis();
        return ms <= 0 ? 0 : (int) Math.ceil(ms / 60_000.0);
    }

    /** The next step after the current one; returns its minutes (0 = off). */
    static int step(Context c) {
        JSONObject o = read(c);
        long ms = o.optLong("until", 0) - System.currentTimeMillis();
        int index = ms <= 0 ? 0 : o.optInt("index", 0);
        int next = index + 1 < MINUTES.length ? MINUTES[index + 1] : 0;
        set(c, next, next == 0 ? 0 : index + 1);
        return next;
    }

    /** Starts the timer for that many minutes (0 turns it off), for the voice assistant. */
    static void startMinutes(Context c, int minutes) {
        int idx = 0;
        if (minutes > 0) {
            idx = 1;
            int bestDiff = Integer.MAX_VALUE;
            for (int i = 1; i < MINUTES.length; i++) {
                int diff = Math.abs(MINUTES[i] - minutes);
                if (diff < bestDiff) {
                    bestDiff = diff;
                    idx = i;
                }
            }
        }
        set(c, minutes, idx);
    }

    private static void set(Context c, int minutes, int index) {
        Context app = c.getApplicationContext();
        AlarmManager am = (AlarmManager) app.getSystemService(Context.ALARM_SERVICE);
        PendingIntent pi = PendingIntent.getBroadcast(app, 0, new Intent(app, SleepTimer.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        am.cancel(pi);
        long until = minutes == 0 ? 0 : System.currentTimeMillis() + minutes * 60_000L;
        write(app, until, index);
        if (until != 0) am.setWindow(AlarmManager.RTC_WAKEUP, until, 30_000, pi);
    }

    @Override public void onReceive(Context context, Intent intent) {
        Context app = context.getApplicationContext();
        write(app, 0, 0);
        PendingResult result = goAsync();
        new Thread(() -> {
            try (Adb adb = Adb.connect(app, 4_000, null)) {
                adb.shell("input keyevent KEYCODE_SLEEP");
                AppLog.w("sleep timer: standby");
            } catch (Exception e) {
                AppLog.w("sleep timer: " + e.getMessage());
            } finally {
                result.finish();
            }
        }).start();
    }
}
