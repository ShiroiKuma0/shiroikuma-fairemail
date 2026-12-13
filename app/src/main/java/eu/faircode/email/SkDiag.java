package eu.faircode.email;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.documentfile.provider.DocumentFile;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

// shiroikuma fork: UI page -> Diagnostics. Every recording sits behind its
// own switch, all off by default: off means that nothing is written and, on
// the paths that run often, nothing is formatted.
//
// The lines go to the diag directory of the app,
// /sdcard/Android/data/<package>/files/diag/fairemail-wait_<day>.txt
// (never ".log": the nightly clean-up of EMUI deletes those as junk).
//
// SCREEN: how long a list screen waited for its first data. A wait that
// passes one second, and again four, writes what every working thread is
// doing at that moment, and the network the phone is on.
// DB: a transaction that waited long for the write connection, or held it
// long, with the place it was started from.
public final class SkDiag {
    private SkDiag() {
    }

    enum Group {
        SCREEN("screen", R.string.sk_diag_screen, R.string.sk_diag_screen_desc),
        DB("db", R.string.sk_diag_db, R.string.sk_diag_db_desc);

        final String key;
        final int titleRes;
        final int descRes;

        Group(String key, int titleRes, int descRes) {
            this.key = key;
            this.titleRes = titleRes;
            this.descRes = descRes;
        }
    }

    private static final String PREFS = "sk_diag";
    private static final String DIR = "diag";
    private static final String PREFIX = "fairemail-wait_";
    private static final String EXT = ".txt";
    private static final String KEY_KEEP_DAYS = "keep_days";
    private static final String CHANNEL = "sk_diag";
    private static final int NOTIFICATION_ID = 0x5D1A6;
    private static final long DAY_CAP = 64L * 1024 * 1024;

    static final String ACTION_MARK = BuildConfig.APPLICATION_ID + ".SK_DIAG_MARK";
    static final String ACTION_ALL_OFF = BuildConfig.APPLICATION_ID + ".SK_DIAG_ALL_OFF";

    // A wait is looked at when it has lasted this long, and once more later
    private static final long WATCH_FIRST_MS = 1000;
    private static final long WATCH_SECOND_MS = 4000;
    // Transactions: what counts as waiting long, and as holding long
    private static final long DB_WAIT_MS = 300;
    private static final long DB_HELD_MS = 500;
    private static final int FRAMES = 16;

    private static final boolean[] on = new boolean[Group.values().length];
    private static volatile boolean anyOn;
    private static volatile boolean screenOn;
    private static volatile boolean dbOn;
    private static volatile Context app;
    // Raised whenever files are deleted: the writer opens its file anew
    private static volatile int generation;
    private static int marks;

    // --- switches ---

    static void init(@NonNull Context context) {
        try {
            app = context.getApplicationContext();
            SharedPreferences p = prefs(app);
            for (Group g : Group.values())
                on[g.ordinal()] = p.getBoolean(g.key, false);
            update();
            updateNotification(app);
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        cleanup(app);
                    } catch (Throwable ex) {
                        Log.w(ex);
                    }
                }
            }, "sk-diag-cleanup");
            t.setDaemon(true);
            t.start();
        } catch (Throwable ex) {
            Log.e(ex);
        }
    }

    static boolean isOn(@NonNull Group g) {
        return on[g.ordinal()];
    }

    static boolean isAnyOn() {
        return anyOn;
    }

    static void set(@NonNull Context context, @NonNull Group g, boolean value) {
        on[g.ordinal()] = value;
        update();
        prefs(context).edit().putBoolean(g.key, value).apply();
        updateNotification(context);
        if (value)
            write("diag " + g.key + " on, " + BuildConfig.VERSION_NAME + BuildConfig.REVISION);
    }

    static void allOff(@NonNull Context context) {
        for (Group g : Group.values())
            if (on[g.ordinal()])
                write("diag " + g.key + " off from the notification");
        SharedPreferences.Editor e = prefs(context).edit();
        for (Group g : Group.values()) {
            on[g.ordinal()] = false;
            e.putBoolean(g.key, false);
        }
        e.apply();
        update();
        updateNotification(context);
    }

    private static void update() {
        boolean any = false;
        for (boolean b : on)
            any |= b;
        screenOn = on[Group.SCREEN.ordinal()];
        dbOn = on[Group.DB.ordinal()];
        anyOn = any;
    }

    private static SharedPreferences prefs(@NonNull Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // --- the writer ---

    private static Writer out;
    private static File outFile;
    private static String outDay;
    private static int outGeneration;

    @Nullable
    static File dir(@Nullable Context context) {
        Context c = (context != null ? context : app);
        File base = (c == null ? null : c.getExternalFilesDir(null));
        if (base == null)
            return null;
        File d = new File(base, DIR);
        return (d.isDirectory() || d.mkdirs() ? d : null);
    }

    private static synchronized void write(String text) {
        try {
            Date now = new Date();
            String day = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(now);
            // A file deleted under an open stream takes every later line with it
            if (out == null || !day.equals(outDay) || outGeneration != generation ||
                    outFile == null || !outFile.exists()) {
                close();
                File d = dir(null);
                if (d == null)
                    return;
                outFile = new File(d, PREFIX + day + EXT);
                out = new OutputStreamWriter(new FileOutputStream(outFile, true), StandardCharsets.UTF_8);
                outDay = day;
                outGeneration = generation;
            }
            if (outFile.length() > DAY_CAP)
                return;
            out.write(new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(now));
            out.write(' ');
            out.write(text);
            out.write('\n');
            out.flush();
        } catch (Throwable ex) {
            close();
        }
    }

    private static void close() {
        try {
            if (out != null)
                out.close();
        } catch (Throwable ignored) {
        }
        out = null;
    }

    // --- SCREEN: the wait of a list screen for its first data ---

    static final class Wait {
        final String what;
        final long start = SystemClock.elapsedRealtime();
        volatile boolean done;

        Wait(String what) {
            this.what = what;
        }
    }

    private static Handler watcher;

    private static synchronized Handler watcher() {
        if (watcher == null) {
            HandlerThread thread = new HandlerThread("sk-diag-watch");
            thread.setDaemon(true);
            thread.start();
            watcher = new Handler(thread.getLooper());
        }
        return watcher;
    }

    // Returns null when nothing records: every other call takes null
    @Nullable
    static Wait begin(String what) {
        if (!screenOn)
            return null;
        try {
            final Wait wait = new Wait(what);
            write("screen open " + what);
            Handler h = watcher();
            h.postDelayed(new Runnable() {
                @Override
                public void run() {
                    look(wait);
                }
            }, WATCH_FIRST_MS);
            h.postDelayed(new Runnable() {
                @Override
                public void run() {
                    look(wait);
                }
            }, WATCH_SECOND_MS);
            return wait;
        } catch (Throwable ex) {
            return null;
        }
    }

    static void end(@Nullable Wait wait, String result) {
        if (wait == null || wait.done)
            return;
        wait.done = true;
        write("screen shown " + wait.what + " after " +
                (SystemClock.elapsedRealtime() - wait.start) + " ms, " + result);
    }

    // The screen was left before its data came
    static void abandon(@Nullable Wait wait) {
        if (wait == null || wait.done)
            return;
        wait.done = true;
        write("screen left " + wait.what + " after " +
                (SystemClock.elapsedRealtime() - wait.start) + " ms, nothing shown");
    }

    private static void look(Wait wait) {
        if (wait.done)
            return;
        try {
            StringBuilder sb = new StringBuilder();
            sb.append("screen waiting ").append(wait.what).append(" for ")
                    .append(SystemClock.elapsedRealtime() - wait.start).append(" ms, ")
                    .append(network());
            threads(sb);
            write(sb.toString());
        } catch (Throwable ex) {
            write("screen waiting " + wait.what + ": " + ex);
        }
    }

    // What every thread that is not idle is doing
    private static void threads(StringBuilder sb) {
        Map<Thread, StackTraceElement[]> all = Thread.getAllStackTraces();
        for (Map.Entry<Thread, StackTraceElement[]> entry : all.entrySet()) {
            Thread thread = entry.getKey();
            StackTraceElement[] stack = entry.getValue();
            if (stack == null || stack.length == 0)
                continue;
            String name = thread.getName();
            boolean main = (thread == Looper.getMainLooper().getThread());
            if (!main && !name.startsWith("FairEmail") && !name.startsWith("arch_disk_io") &&
                    !name.startsWith("pool-") && !name.startsWith("AsyncTask") &&
                    !name.startsWith("sync.") && !name.startsWith("WM."))
                continue;
            if (idle(stack, main))
                continue;
            sb.append("\n    ").append(name).append(' ').append(thread.getState());
            for (int i = 0; i < stack.length && i < FRAMES; i++)
                sb.append("\n        ").append(stack[i]);
        }
    }

    // Parked in its queue with nothing to do
    private static boolean idle(StackTraceElement[] stack, boolean main) {
        for (int i = 0; i < stack.length && i < 8; i++) {
            String cls = stack[i].getClassName();
            String method = stack[i].getMethodName();
            if (main && "android.os.MessageQueue".equals(cls) && "nativePollOnce".equals(method))
                return true;
            if ("getTask".equals(method) && cls.endsWith("ThreadPoolExecutor"))
                return true;
            if (cls.endsWith("HandlerThread") && "run".equals(method) && i <= 4 && !main) {
                for (int j = 0; j < i; j++)
                    if ("nativePollOnce".equals(stack[j].getMethodName()))
                        return true;
            }
        }
        return false;
    }

    private static String network() {
        try {
            Context c = app;
            if (c == null)
                return "network ?";
            ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
            Network active = (cm == null ? null : cm.getActiveNetwork());
            NetworkCapabilities caps = (active == null ? null : cm.getNetworkCapabilities(active));
            if (caps == null)
                return "network none";
            StringBuilder sb = new StringBuilder("network");
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
                sb.append(" wifi");
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR))
                sb.append(" cellular");
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN))
                sb.append(" vpn");
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
                sb.append(" not-validated");
            sb.append(" down=").append(caps.getLinkDownstreamBandwidthKbps()).append("kbps");
            return sb.toString();
        } catch (Throwable ex) {
            return "network ?";
        }
    }

    // --- DB: transactions that wait long or hold long ---

    private static final ThreadLocal<long[]> transaction = new ThreadLocal<>();

    // Called by RoomDatabase before it asks for the write connection
    public static long dbBefore() {
        return (dbOn ? SystemClock.elapsedRealtime() : 0);
    }

    // Called by RoomDatabase when it has the write connection
    public static void dbBegun(long before) {
        if (before == 0)
            return;
        try {
            long now = SystemClock.elapsedRealtime();
            long[] state = transaction.get();
            if (state == null) {
                state = new long[2]; // depth, start of the outermost
                transaction.set(state);
            }
            if (state[0]++ == 0)
                state[1] = now;
            if (now - before >= DB_WAIT_MS)
                write("db waited " + (now - before) + " ms for the write connection, " + here());
        } catch (Throwable ignored) {
        }
    }

    // Called by RoomDatabase when a transaction has ended
    public static void dbEnded() {
        long[] state = transaction.get();
        if (state == null || state[0] <= 0)
            return;
        try {
            if (--state[0] == 0) {
                long held = SystemClock.elapsedRealtime() - state[1];
                if (dbOn && held >= DB_HELD_MS)
                    write("db held the write connection for " + held + " ms, " + here());
            }
        } catch (Throwable ignored) {
        }
    }

    // The thread, and the first frames of the app below the database classes
    private static String here() {
        Thread thread = Thread.currentThread();
        StringBuilder sb = new StringBuilder(thread.getName());
        StackTraceElement[] stack = thread.getStackTrace();
        int shown = 0;
        for (StackTraceElement frame : stack) {
            String cls = frame.getClassName();
            if (cls.startsWith("dalvik.") || cls.startsWith("java.lang.Thread") ||
                    cls.equals(SkDiag.class.getName()) || cls.startsWith("androidx.room."))
                continue;
            sb.append("\n        ").append(frame);
            if (++shown >= 10)
                break;
        }
        return sb.toString();
    }

    // --- what is stored ---

    @NonNull
    static List<File> files(@NonNull Context c) {
        File d = dir(c);
        File[] all = (d == null ? null : d.listFiles());
        List<File> list = new ArrayList<>();
        if (all != null)
            for (File f : all)
                if (f.isFile())
                    list.add(f);
        File[] sorted = list.toArray(new File[0]);
        Arrays.sort(sorted);
        return new ArrayList<>(Arrays.asList(sorted));
    }

    static final class Summary {
        int files;
        long bytes;
        // Day -> {first, last} on that day
        final TreeMap<String, long[]> days = new TreeMap<>();
    }

    @NonNull
    static Summary summarize(@NonNull Context c) {
        Summary s = new Summary();
        for (File f : files(c)) {
            long end = f.lastModified();
            long start = firstTime(f);
            if (start <= 0 || start > end)
                start = end;
            s.files++;
            s.bytes += f.length();
            String day = dayOf(f.getName());
            if (day != null) {
                long[] span = s.days.get(day);
                if (span == null)
                    s.days.put(day, new long[]{start, end});
                else {
                    span[0] = Math.min(span[0], start);
                    span[1] = Math.max(span[1], end);
                }
            }
        }
        return s;
    }

    @Nullable
    private static String dayOf(@NonNull String name) {
        int us = name.indexOf('_');
        return (us >= 0 && name.length() >= us + 11 ? name.substring(us + 1, us + 11) : null);
    }

    // The time of the first line: the day from the name, the clock from the line
    private static long firstTime(@NonNull File f) {
        String day = dayOf(f.getName());
        if (day == null)
            return 0;
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
            String line = r.readLine();
            if (line == null || line.length() < 8)
                return 0;
            Date d = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                    .parse(day + " " + line.substring(0, 8));
            return (d == null ? 0 : d.getTime());
        } catch (Throwable ex) {
            return 0;
        }
    }

    // --- keeping, purging ---

    // Days of data kept; 0 keeps everything (the default)
    static int getKeepDays(@NonNull Context c) {
        return prefs(c).getInt(KEY_KEEP_DAYS, 0);
    }

    static void setKeepDays(@NonNull Context c, int days) {
        prefs(c).edit().putInt(KEY_KEEP_DAYS, Math.max(0, days)).apply();
    }

    // Deletes the files of days older than the kept ones
    static int cleanup(@NonNull Context c) {
        int keep = getKeepDays(c);
        if (keep <= 0)
            return 0;
        Calendar cal = Calendar.getInstance();
        cal.add(Calendar.DAY_OF_MONTH, -(keep - 1));
        String oldestKept = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.getTime());
        int n = 0;
        for (File f : files(c)) {
            String day = dayOf(f.getName());
            if (day != null && day.compareTo(oldestKept) < 0 && f.delete())
                n++;
        }
        if (n > 0)
            generation++;
        return n;
    }

    static int purge(@NonNull Context c) {
        int n = 0;
        for (File f : files(c))
            if (f.delete())
                n++;
        generation++;
        return n;
    }

    // --- export, share ---

    // Copies every file into a new dated subdirectory of the chosen directory
    @NonNull
    static String export(@NonNull Context c, @NonNull Uri tree) throws Exception {
        DocumentFile root = DocumentFile.fromTreeUri(c, tree);
        if (root == null || !root.canWrite())
            throw new IllegalStateException(c.getString(R.string.sk_diag_export_not_writable));
        String name = new SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(new Date()) +
                "_fairemail-diag";
        DocumentFile sub = root.createDirectory(name);
        if (sub == null)
            throw new IllegalStateException(c.getString(R.string.sk_diag_export_not_writable));
        for (File f : files(c)) {
            DocumentFile target = sub.createFile("text/plain", f.getName());
            if (target == null)
                throw new IllegalStateException(f.getName());
            try (OutputStream os = c.getContentResolver().openOutputStream(target.getUri());
                 InputStream in = new FileInputStream(f)) {
                if (os == null)
                    throw new IllegalStateException(f.getName());
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0)
                    os.write(buf, 0, n);
            }
        }
        return name;
    }

    @Nullable
    static Intent shareIntent(@NonNull Context c) {
        ArrayList<Uri> uris = new ArrayList<>();
        for (File f : files(c))
            uris.add(FileProviderEx.getUri(c, BuildConfig.APPLICATION_ID, f));
        if (uris.isEmpty())
            return null;
        Intent send = new Intent(Intent.ACTION_SEND_MULTIPLE)
                .setType("text/plain")
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                .putExtra(Intent.EXTRA_SUBJECT, c.getString(R.string.sk_diag_share_subject))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        return Intent.createChooser(send, null);
    }

    // --- marking, the recording notification ---

    // A numbered line: "something happened here". 0 when nothing records
    static int mark(@NonNull String from) {
        if (!anyOn)
            return 0;
        int n;
        synchronized (SkDiag.class) {
            n = ++marks;
        }
        write("mark #" + n + " from " + from + ", " + network());
        return n;
    }

    static void updateNotification(@NonNull Context context) {
        Context c = context.getApplicationContext();
        try {
            NotificationManagerCompat nm = NotificationManagerCompat.from(c);
            if (!anyOn) {
                nm.cancel(NOTIFICATION_ID);
                return;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                nm.createNotificationChannel(new NotificationChannel(CHANNEL,
                        c.getString(R.string.sk_diag_channel), NotificationManager.IMPORTANCE_LOW));
            StringBuilder which = new StringBuilder();
            for (Group g : Group.values())
                if (on[g.ordinal()])
                    which.append(which.length() > 0 ? ", " : "").append(c.getString(g.titleRes));
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
            Intent open = c.getPackageManager().getLaunchIntentForPackage(c.getPackageName());
            NotificationCompat.Builder b = new NotificationCompat.Builder(c, CHANNEL)
                    .setSmallIcon(R.drawable.twotone_bug_report_24)
                    .setContentTitle(c.getString(R.string.sk_diag_recording))
                    .setContentText(which)
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(which))
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setPriority(NotificationCompat.PRIORITY_LOW)
                    .addAction(0, c.getString(R.string.sk_diag_mark), PendingIntent.getBroadcast(c, 1,
                            new Intent(ACTION_MARK).setClass(c, Receiver.class), flags))
                    .addAction(0, c.getString(R.string.sk_diag_all_off), PendingIntent.getBroadcast(c, 2,
                            new Intent(ACTION_ALL_OFF).setClass(c, Receiver.class), flags));
            if (open != null)
                b.setContentIntent(PendingIntent.getActivity(c, 3, open, flags));
            nm.notify(NOTIFICATION_ID, b.build());
        } catch (Throwable ignored) {
            // No permission to notify: the recording goes on regardless
        }
    }

    public static class Receiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            try {
                String action = (intent == null ? null : intent.getAction());
                if (ACTION_MARK.equals(action)) {
                    int n = mark("the notification");
                    if (n > 0)
                        Toast.makeText(context, context.getString(R.string.sk_diag_marked, n),
                                Toast.LENGTH_SHORT).show();
                } else if (ACTION_ALL_OFF.equals(action))
                    allOff(context);
            } catch (Throwable ex) {
                Log.e(ex);
            }
        }
    }
}
