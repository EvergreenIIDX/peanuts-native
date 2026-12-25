package dev.nxnative.android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.IBinder;
import android.os.PowerManager;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicBoolean;

import dev.peanuts.importer.Native;

/**
 * Runs on-device profile generation inside the :pack process so embedded CPython 3.14
 * (libnxpack.so / libpython3.14.so) is never loaded into the launcher or :game process.
 */
public final class LocalProfileService extends Service {
    public static final String ACTION_START = "dev.peanuts.localprofile.START";
    public static final String ACTION_CANCEL = "dev.peanuts.localprofile.CANCEL";
    public static final String EXTRA_TITLE_ID = "title_id";
    public static final String EXTRA_NAME = "name";
    public static final String EXTRA_VERSION = "version";
    public static final String EXTRA_KEYS = "keys";
    public static final String EXTRA_BASE = "base";
    public static final String EXTRA_UPDATE = "update";
    public static final String EXTRA_EXEFS_DIR = "exefs_dir";

    private static final String CHANNEL = "local_profile";
    private static final int NOTIF_ID = 7702;

    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private volatile PackEngine engine;
    private Thread worker;
    private PowerManager.WakeLock wake;

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Profile builder", NotificationManager.IMPORTANCE_LOW));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_NOT_STICKY;
        if (ACTION_CANCEL.equals(intent.getAction())) {
            cancelled.set(true);
            try { Native.cancel(true); } catch (Throwable ignored) {}
            PackEngine e = engine;
            if (e != null) e.interrupt();
            writeStatus("cancel", 0, "Cancelling…", "");
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(intent.getAction())) {
            if (worker != null && worker.isAlive()) return START_NOT_STICKY;
            cancelled.set(false);
            startForeground(NOTIF_ID, notif("Preparing profile builder…", 0));
            PowerManager pm = getSystemService(PowerManager.class);
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Peanuts::LocalProfile");
            wake.acquire(60 * 60 * 1000L);
            String tid = intent.getStringExtra(EXTRA_TITLE_ID);
            String name = intent.getStringExtra(EXTRA_NAME);
            long ver = intent.getLongExtra(EXTRA_VERSION, 0L);
            String keys = intent.getStringExtra(EXTRA_KEYS);
            String base = intent.getStringExtra(EXTRA_BASE);
            String upd = intent.getStringExtra(EXTRA_UPDATE);
            String exefsOverride = intent.getStringExtra(EXTRA_EXEFS_DIR);
            worker = new Thread(() -> runJob(tid, name, ver, keys, base, upd, exefsOverride), "LocalProfileWorker");
            worker.start();
        }
        return START_NOT_STICKY;
    }

    private Notification notif(String text, int pct) {
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("Evergreen Forge — Profil")
                .setContentText(text)
                .setOngoing(true)
                .setProgress(100, Math.max(0, Math.min(100, pct)), pct <= 0)
                .build();
    }

    private File statusDir() {
        File d = new File(getFilesDir(), "local_profile");
        if (!d.isDirectory()) d.mkdirs();
        return d;
    }

    private void writeStatus(String stage, int pct, String msg, String extra) {
        try {
            File f = new File(statusDir(), "status.tsv");
            File tmp = new File(statusDir(), "status.tmp");
            String line = stage + "\t" + pct + "\t" + msg.replace('\t', ' ').replace('\n', ' ')
                    + "\t" + extra.replace('\t', ' ').replace('\n', ' ') + "\n";
            Files.write(tmp.toPath(), line.getBytes(StandardCharsets.UTF_8));
            tmp.renameTo(f);
            getSystemService(NotificationManager.class).notify(NOTIF_ID, notif(msg, pct));
        } catch (Throwable ignored) {}
    }

    private void runJob(String tidRaw, String name, long ver, String keys, String base, String upd, String exefsOverride) {
        String tid = tidRaw == null ? "" : tidRaw.trim().toUpperCase(java.util.Locale.ROOT);
        File root = statusDir();
        File work = new File(root, "work_" + tid);
        File direct = new File(work, "direct");
        File log = new File(root, "log.txt");
        File outZip = new File(root, "kit-" + tid + "-local.zip");
        try {
            Job.deleteTree(work);
            direct.mkdirs();
            if (outZip.exists()) outZip.delete();
            Files.write(log.toPath(), new byte[0]);

            boolean isNup = base != null && base.toLowerCase(java.util.Locale.ROOT).endsWith(".nup");
            String sourceArg;
            if (isNup) {
                writeStatus("exefs", 8, "Using .nup directly (no decryption, zero RomFS copy)…", "");
                sourceArg = base;
            } else {
                writeStatus("exefs", 5, "Extracting ExeFS (zero RomFS copy)…", "");
                Native.cancel(false);
                if (Native.keys(keys) != 0) throw new IllegalStateException("Invalid prod.keys: " + Native.lastError());
                String[] inputs = upd != null && !upd.isEmpty() ? new String[]{base, upd} : new String[]{base};
                int rcEx = Native.extractExefs(direct.getAbsolutePath(), inputs, tid.toLowerCase(java.util.Locale.ROOT), (step, done, total) -> {
                    int p = total > 0 ? 5 + (int) ((done * 10L) / total) : 8;
                    writeStatus("exefs", p, "Extracting " + step + "…", "");
                });
                if (cancelled.get()) { writeStatus("error", 0, "Cancelled.", ""); return; }
                if (rcEx != 0) throw new IllegalStateException("ExeFS extraction failed: " + Native.lastError());
                sourceArg = direct.getAbsolutePath();
            }

            writeStatus("survey", 16, "Starting embedded Python 3.14…", "");
            PackEngine e = PackEngine.create(this);
            engine = e;
            PackEngine.setenv("DM_NXIMPORT_LIB", getApplicationInfo().nativeLibraryDir + "/libnximport.so");
            if (keys != null && !keys.isEmpty()) PackEngine.setenv("DM_NX_KEYS", keys);
            PackEngine.setenv("DM_OVERRIDE_EXEFS_DIR", exefsOverride != null ? exefsOverride : "");
            PackEngine.setenv("PYTHONUNBUFFERED", "1");
            PackEngine.setenv("PYTHONDONTWRITEBYTECODE", "1");

            File statusFile = new File(root, "status.tsv");
            String[] argv = new String[]{
                    sourceArg,
                    outZip.getAbsolutePath(),
                    tid,
                    name == null || name.isEmpty() ? tid : name,
                    Long.toString(ver),
                    keys == null ? "" : keys,
                    statusFile.getAbsolutePath()
            };
            int pyRc = e.run("peanuts/tools/profile_builder.py", argv, log.getAbsolutePath());
            if (cancelled.get() || pyRc == PackEngine.INTERRUPTED) {
                writeStatus("error", 0, "Cancelled.", "");
                return;
            }
            if (pyRc != 0 || !outZip.isFile()) {
                throw new IllegalStateException("profile_builder.py failed (exit " + pyRc + "). Check log.");
            }
            Job.deleteTree(work);
        } catch (Throwable t) {
            writeStatus("error", 0, t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage(), "");
        } finally {
            engine = null;
            if (wake != null && wake.isHeld()) wake.release();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
    }
}
