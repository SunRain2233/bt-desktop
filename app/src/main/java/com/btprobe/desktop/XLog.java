package com.btprobe.desktop;

import android.util.Log;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * 统一日志出口。
 *
 * <p>三路输出:
 * <ol>
 *   <li>logcat(方便 adb 看)</li>
 *   <li>内存环形缓冲(给界面/悬浮窗显示, 上限 {@link #MEMORY_LIMIT} 条)</li>
 *   <li>文件(实时落盘, 车机断电不丢)</li>
 * </ol>
 *
 * <p>为什么单独写一个: 这次排查的关键就是"每个 SDK 调用的原始返回值",
 * 必须能一条不落地看到, 所以日志是本工程的一等公民, 而不是附属品。
 */
public final class XLog {

    public static final int V = 2;
    public static final int I = 3;
    public static final int W = 4;
    public static final int E = 5;

    private static final String TAG = Config.TAG;
    private static final int MEMORY_LIMIT = 4000;
    private static final int QUEUE_MAX = 4000;

    private static final SimpleDateFormat TIME = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
    private static final SimpleDateFormat STAMP = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US);

    /**
     * 格式化当前时间。
     *
     * <p>SimpleDateFormat 不是线程安全的: 日志从多个线程写入, 而 STAMP 同时被
     * {@link #logName(int)}(写盘线程) 和启动横幅(主线程) 使用, 并发时会输出
     * "2026001112_171234" 这种交错的坏数据。统一在这两处加锁。
     */
    private static String timeNow() {
        synchronized (TIME) {
            return TIME.format(new Date());
        }
    }

    private static String stampNow() {
        synchronized (STAMP) {
            return STAMP.format(new Date());
        }
    }

    private static final List<String> MEMORY = new ArrayList<String>();
    private static final LinkedBlockingQueue<String> QUEUE = new LinkedBlockingQueue<String>(QUEUE_MAX);
    private static final List<Listener> LISTENERS = new ArrayList<Listener>();

    private static volatile boolean started;
    private static volatile File logFile;
    private static volatile String logPath;
    private static File fallbackFile;
    private static long dropped;

    /** 会话自增号: 存在应用私有目录, 车机每次开机时钟归零也照样递增 */
    private static final String SEQ_FILE = "log_seq";
    private static final int KEEP_LOGS = 12;
    /** 单个日志文件上限(字符数, 中文约 3 字节, 留足余量) */
    private static final int MAX_FILE_CHARS = 300000;
    /** 日志目录总上限 */
    private static final long MAX_TOTAL_BYTES = 4L * 1024 * 1024;
    private static int sessionSeq;

    public interface Listener {
        /** 有新日志行(任意线程调用, 实现方自己切主线程) */
        void onLog(String line);
    }

    private XLog() {
    }

    // ------------------------------------------------------------------
    //  启动 / 文件
    // ------------------------------------------------------------------

    public static synchronized void start() {
        if (started) {
            return;
        }
        started = true;
        sessionSeq = nextSessionSeq();
        try {
            File dir = App.ctx().getFilesDir();
            fallbackFile = new File(dir, logName(sessionSeq));
        } catch (Throwable ignored) {
        }

        // 启动时清理旧日志: 只保留最近 KEEP_LOGS 个文件, 防止无限堆积
        pruneOldLogs();

        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                loop();
            }
        }, "btprobe-log");
        t.setDaemon(true);
        t.start();

        raw("================ bt-hsae-probe 启动 ================");
        raw("会话 #" + sessionSeq + "   墙钟 " + stampNow()
                + "   开机 " + (android.os.SystemClock.elapsedRealtime() / 60000L) + " 分钟");
        raw("设备信息: " + Config.deviceInfo());
        raw("目标服务: " + Config.ACTION_BT_MUSIC_SERVICE + "  (实现类 " + Config.CLS_BT_MUSIC_SERVICE + ")");
        raw("目标接口: " + Config.CLS_BT_MUSIC_MANAGER);
        raw("===================================================");
    }

    /**
     * 清理旧日志。
     *
     * <p>排序看的是文件名里的会话号, 不看修改时间 —— 车机时钟会跳到 2016 年,
     * 用 lastModified 排序会把新文件当成旧的删掉。老格式(没有序号)的文件
     * 排到最后, 随后被裁掉。
     *
     * <p>两个上限同时生效: 文件个数 {@link #KEEP_LOGS} 与总大小
     * {@link #MAX_TOTAL_BYTES}, 避免单机长期运行把存储吃满。
     */
    private static void pruneOldLogs() {
        try {
            File dir = externalDir();
            if (dir == null || !dir.isDirectory()) {
                return;
            }
            File[] files = dir.listFiles();
            if (files == null || files.length == 0) {
                return;
            }
            final java.util.List<File> logs = new java.util.ArrayList<File>();
            for (int i = 0; i < files.length; i++) {
                if (files[i].isFile() && files[i].getName().endsWith(".log")) {
                    logs.add(files[i]);
                }
            }
            java.util.Collections.sort(logs, new java.util.Comparator<File>() {
                @Override
                public int compare(File a, File b) {
                    int sa = seqOf(a.getName());
                    int sb = seqOf(b.getName());
                    if (sa != sb) {
                        return sb - sa;                 // 会话号大的在前
                    }
                    long ta = a.lastModified();
                    long tb = b.lastModified();
                    return ta < tb ? 1 : (ta > tb ? -1 : 0);
                }
            });
            long total = 0;
            int kept = 0;
            for (int i = 0; i < logs.size(); i++) {
                File f = logs.get(i);
                total += f.length();
                kept++;
                if (kept > KEEP_LOGS || total > MAX_TOTAL_BYTES) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                    total -= f.length();
                }
            }
        } catch (Throwable ignored) {
        }
    }

    public static String logPath() {
        return logPath;
    }

    private static void loop() {
        BufferedWriter w = null;
        int written = 0;
        while (true) {
            try {
                String line = QUEUE.take();
                if (w == null) {
                    w = open();
                    written = 0;
                    if (w == null) {
                        Thread.sleep(2000);
                        continue;
                    }
                }
                w.write(line);
                w.write("\r\n");
                if (Config.FLUSH_EVERY_LINE) {
                    w.flush();
                }
                // 写满就换文件: 否则一次长时间运行能攒出几 MB 的单个日志
                written += line.length() + 2;
                if (written > MAX_FILE_CHARS) {
                    closeQuietly(w);
                    w = null;                       // 下一行会自动开新文件(新序号)
                }
            } catch (InterruptedException ie) {
                return;
            } catch (Throwable t) {
                Log.w(TAG, "写日志失败: " + t);
                closeQuietly(w);
                w = null;
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }
    }

    private static BufferedWriter open() {
        File f = externalFile();
        if (f == null) {
            f = fallbackFile;
        }
        if (f == null) {
            return null;
        }
        try {
            File parent = f.getParentFile();
            if (parent != null && !parent.exists()) {
                //noinspection ResultOfMethodCallIgnored
                parent.mkdirs();
            }
            logFile = f;
            BufferedWriter w = new BufferedWriter(
                    new OutputStreamWriter(new FileOutputStream(f, true), "UTF-8"), 2048);
            logPath = f.getAbsolutePath();
            w.write("# 日志文件: " + logPath + "\r\n");
            w.flush();
            return w;
        } catch (Throwable t) {
            Log.w(TAG, "打开日志失败 " + f + " : " + t);
            if (fallbackFile != null && !f.equals(fallbackFile)) {
                try {
                    logFile = fallbackFile;
                    BufferedWriter w = new BufferedWriter(
                            new OutputStreamWriter(new FileOutputStream(fallbackFile, true), "UTF-8"), 2048);
                    logPath = fallbackFile.getAbsolutePath();
                    return w;
                } catch (Throwable t2) {
                    Log.w(TAG, "内部日志也打不开: " + t2);
                }
            }
            return null;
        }
    }

    /** btprobe_0007_20160101_080017.log */
    private static String logName(int seq) {
        return String.format(Locale.US, "btprobe_%04d_%s.log", seq % 10000,
                stampNow());
    }

    /** 从文件名里取出会话号, 取不到返回 -1 */
    private static int seqOf(String name) {
        if (name == null || !name.startsWith("btprobe_")) {
            return -1;
        }
        int start = "btprobe_".length();
        int end = name.indexOf('_', start);
        if (end <= start) {
            return -1;
        }
        String seg = name.substring(start, end);
        // 新格式固定 4 位(0001..9999)。旧格式 btprobe_20160101_xxxxxx.log
        // 那段是 8 位日期, 必须判为"无序号", 否则会被当成最新文件保下来。
        if (seg.length() != 4) {
            return -1;
        }
        try {
            return Integer.parseInt(seg);
        } catch (Throwable t) {
            return -1;
        }
    }

    /** 读上次的会话号并 +1, 失败则退回 1 */
    private static int nextSessionSeq() {
        int last = 0;
        try {
            File f = new File(App.ctx().getFilesDir(), SEQ_FILE);
            if (f.exists()) {
                java.io.FileInputStream in = new java.io.FileInputStream(f);
                byte[] buf = new byte[32];
                int n = in.read(buf);
                in.close();
                if (n > 0) {
                    last = Integer.parseInt(new String(buf, 0, n, "UTF-8").trim());
                }
            }
        } catch (Throwable ignored) {
        }
        int next = (last <= 0 || last >= 9999) ? 1 : last + 1;
        try {
            File f = new File(App.ctx().getFilesDir(), SEQ_FILE);
            java.io.FileOutputStream out = new java.io.FileOutputStream(f);
            out.write(String.valueOf(next).getBytes("UTF-8"));
            out.close();
        } catch (Throwable ignored) {
        }
        return next;
    }

    /** 日志所在目录(getExternalFilesDir/btprobe), 不存在则创建 */
    private static File externalDir() {
        try {
            File dir = App.ctx().getExternalFilesDir(null);
            if (dir == null) {
                return null;
            }
            File sub = new File(dir, "btprobe");
            if (!sub.exists() && !sub.mkdirs()) {
                return null;
            }
            return sub;
        } catch (Throwable t) {
            return null;
        }
    }

    private static File externalFile() {
        try {
            File dir = App.ctx().getExternalFilesDir(null);
            if (dir == null) {
                return null;
            }
            File sub = new File(dir, "btprobe");
            if (!sub.exists() && !sub.mkdirs()) {
                return null;
            }
            int seq = sessionSeq > 0 ? sessionSeq : 1;
            File f = new File(sub, logName(seq));
            int guard = 0;
            // 同一秒内重复启动(或时钟倒退)时避免覆盖: 退到下一个序号
            while (f.exists() && guard++ < 50) {
                f = new File(sub, logName(++seq));
            }
            return f;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void closeQuietly(BufferedWriter w) {
        if (w != null) {
            try {
                w.flush();
                w.close();
            } catch (Throwable ignored) {
            }
        }
    }

    // ------------------------------------------------------------------
    //  写日志
    // ------------------------------------------------------------------

    public static void v(String tag, String msg) {
        out(V, tag, msg, null);
    }

    public static void i(String tag, String msg) {
        out(I, tag, msg, null);
    }

    public static void w(String tag, String msg) {
        out(W, tag, msg, null);
    }

    public static void e(String tag, String msg) {
        out(E, tag, msg, null);
    }

    public static void e(String tag, String msg, Throwable t) {
        out(E, tag, msg, t);
    }

    /** 只写文件/内存, 不写 logcat(启动横幅这类) */
    public static void raw(String msg) {
        String line = timeNow() + "  " + msg;
    }

    private static void out(int level, String tag, String msg, Throwable t) {
        String head;
        switch (level) {
            case V: head = "V"; break;
            case W: head = "W"; break;
            case E: head = "E"; break;
            default: head = "I"; break;
        }
        String line = timeNow() + " [" + head + "] " + tag + ": " + msg;
        if (t != null) {
            line = line + "  <<" + t.getClass().getSimpleName() + ": " + t.getMessage() + ">>";
        }
        try {
            if (level >= E) {
                Log.e(TAG, tag + ": " + msg, t);
            } else if (level == W) {
                Log.w(TAG, tag + ": " + msg);
            } else {
                Log.i(TAG, tag + ": " + msg);
            }
        } catch (Throwable ignored) {
        }
        // 只把"高频回调"的 V 日志挡在文件外; 匹配/歌词相关的 V 日志仍然落盘,
        // 否则出问题时看不到"预告命中/词库里没找到"这些关键线索。
        boolean quietTag = "VendorCallback".equals(tag) || "BtMusicCallback".equals(tag);
        if (level == V && !fileVerbose && quietTag) {
            // 详细行只进 logcat, 不落盘: 歌词回调每几秒一条, 没必要都写文件
            return;
        }
        push(line);
    }

    /** 详细日志是否落盘: 默认关闭, 减少高频回调的字符串格式化与磁盘写入 */
    private static volatile boolean fileVerbose;

    private static void push(String line) {
        if (!started) {
            start();
        }
        synchronized (MEMORY) {
            MEMORY.add(line);
            while (MEMORY.size() > MEMORY_LIMIT) {
                MEMORY.remove(0);
            }
        }
        if (!QUEUE.offer(line)) {
            dropped++;
        }
        List<Listener> copy;
        synchronized (LISTENERS) {
            copy = new ArrayList<Listener>(LISTENERS);
        }
        for (int i = 0; i < copy.size(); i++) {
            try {
                copy.get(i).onLog(line);
            } catch (Throwable ignored) {
            }
        }
    }

    // ------------------------------------------------------------------
    //  读取
    // ------------------------------------------------------------------

    public static List<String> snapshot() {
        synchronized (MEMORY) {
            return new ArrayList<String>(MEMORY);
        }
    }

    /** 取最近 n 行 */
    public static List<String> tail(int n) {
        synchronized (MEMORY) {
            int from = Math.max(0, MEMORY.size() - n);
            return new ArrayList<String>(MEMORY.subList(from, MEMORY.size()));
        }
    }

    /** 只取包含关键词的行(悬浮窗专用, 免得被无关日志淹没) */
    public static List<String> grep(int max, String... keywords) {
        List<String> out = new ArrayList<String>();
        synchronized (MEMORY) {
            for (int i = MEMORY.size() - 1; i >= 0 && out.size() < max; i--) {
                String s = MEMORY.get(i);
                for (int k = 0; k < keywords.length; k++) {
                    if (s.contains(keywords[k])) {
                        out.add(0, s);
                        break;
                    }
                }
            }
        }
        return out;
    }

    public static void addListener(Listener l) {
        if (l == null) {
            return;
        }
        synchronized (LISTENERS) {
            if (!LISTENERS.contains(l)) {
                LISTENERS.add(l);
            }
        }
    }

    public static void removeListener(Listener l) {
        synchronized (LISTENERS) {
            LISTENERS.remove(l);
        }
    }

    public static long droppedCount() {
        return dropped;
    }

    public static void flush() {
        push("<<<FLUSH>>>");
    }
}
