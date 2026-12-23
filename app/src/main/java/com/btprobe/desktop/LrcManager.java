package com.btprobe.desktop;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/**
 * 在线完整歌词（LRC）管理 —— 车机版。
 *
 * <h3>做什么</h3>
 * 手机蓝牙只推"当前这一句"，所以我们不知道下一句。这里根据歌名/歌手去网上
 * 抓完整 LRC，再用"蓝牙推送的当前句"做锚点定位行号，从而一次性拿到
 * 前两句、当前句、后两句。
 *
 * <h3>三级获取</h3>
 * <ol>
 *   <li>内存缓存（同一首歌切回来立刻命中）</li>
 *   <li>本地文件缓存（{@code files/lrc_cache/MD5(artist_title).lrc}）</li>
 *   <li>在线：酷狗 → 网易云 双源</li>
 * </ol>
 *
 * <h3>Android 4.4 的两个坑</h3>
 * <ul>
 *   <li>默认不会跟随 http→https 的跨协议跳转 —— 这里手动处理 30x</li>
 *   <li>TLS 1.2 在部分 4.4 机器上未默认启用 —— https 时显式建 TLSv1.2 上下文</li>
 * </ul>
 */
public final class LrcManager {

    private static final String TAG = "LrcManager";
    private static final int TIMEOUT_MS = 3500;
    /** 少于这么多行基本是试听版/残缺词库 */
    private static final int MIN_LINES = 12;
    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/120.0 Safari/537.36";
    private static final int MAX_CACHE_FILES = 300;
    private static final long RETRY_GAP_MS = 6000L;

    /** 元信息行，解析时丢掉 */
    private static final String[] META_KEYS = {
            "作词", "作曲", "编曲", "制作人", "制作", "混音", "母带", "录音", "和声",
            "吉他", "贝斯", "鼓", "键盘", "监制", "出品", "发行", "统筹", "企划",
            "op", "sp", "词：", "曲：", "原唱", "演唱", "配唱", "弦乐", "合声",
    };

    private static final Pattern TIME_TAG =
            Pattern.compile("^\\s*\\[\\d{1,3}:\\d{1,2}(?:[.:]\\d{1,3})?\\]");

    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService pool = Executors.newSingleThreadExecutor();
    private final Map<String, List<String>> memCache = new HashMap<String, List<String>>();

    private volatile String currentKey = "";

    // 命中率过低时换候选重试用: 记录上次用的 hash / songId, 重试时跳过
    private String lastKugouHash = "";
    private long lastNeteaseId;
    private boolean skipLast;
    private volatile List<String> currentLines;
    /** 与 currentLines 一一对应的时间戳(毫秒), 缺失为 -1 */
    private volatile List<Long> currentTimes;
    private int lastMatched;
    /** 是否已经有可靠的匹配位置(单字歌词只允许"确认"位置, 不允许"建立"位置) */
    private boolean positionKnown;
    private long lastFailAt;

    public interface Callback {
        /** 歌词加载完成（在主线程回调）；失败时 lines 为 null */
        void onLoaded(String key, List<String> lines, boolean fromCache);
    }

    /** 一次匹配的结果 */
    public static final class Match {
        public String prev2 = "";
        public String prev1 = "";
        public String curr = "";
        public String next1 = "";
        public String next2 = "";
        public boolean matched;
    }

    public LrcManager(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    // ==================================================================
    //  对外：切歌时请求完整歌词
    // ==================================================================

    /**
     * 切歌时调用。会依次尝试内存 / 文件缓存 / 在线。
     *
     * @param artist   歌手（可为空）
     * @param title    歌名（必填，否则直接返回）
     * @param durSec   时长秒（酷狗用来挑更准的版本，可传 0）
     * @param cb       结果回调（主线程）
     */
    public void request(final String artist, final String title, final int durSec,
                        final Callback cb) {
        request(artist, title, null, durSec, cb);
    }

    /**
     * @param album 专辑名(可为空)。用来给候选歌曲加权, 减少选到 Remix/翻唱的概率。
     */
    public void request(final String artist, final String title, final String album,
                        final int durSec, final Callback cb) {
        final String key = songKey(artist, title);
        if (!key.equals(currentKey)) {
            skipLast = false;      // 换歌: 重试状态清零
        }
        currentKey = key;
        lastMatched = 0;
        positionKnown = false;
        lastFailAt = 0;
        // ★ 换歌先把上一首的词库清掉: 否则在新请求返回前 hasLyrics() 仍为 true,
        //   匹配会用上一首的歌词, 可能把"下一句"算错一行。
        currentLines = null;

        if (key.length() == 0) {
            currentLines = null;
            if (cb != null) {
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        cb.onLoaded(key, null, false);
                    }
                });
            }
            return;
        }

        // 1) 内存
        List<String> hit = memCache.get(key);
        if (hit != null && !hit.isEmpty()) {
            currentLines = hit;
            currentTimes = null;          // 内存命中没有时间轴, 由文件缓存补
            XLog.i(TAG, "歌词命中内存: " + key + " (" + hit.size() + " 行)");
            if (cb != null) {
                final List<String> f = hit;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        cb.onLoaded(key, f, true);
                    }
                });
            }
            return;
        }

        pool.execute(new Runnable() {
            @Override
            public void run() {
                // 2) 文件缓存
                Parsed cached = loadParsedFromCache(key);
                List<String> lines = cached == null ? null : cached.lines;
                Parsed fParsed = cached;
                boolean fromCache = true;
                if (lines == null) {
                    fromCache = false;
                    // 3) 在线
                    String raw = null;
                    try {
                        raw = fetchKugou(artist, title, album, durSec);
                    } catch (Throwable t) {
                        XLog.w(TAG, "酷狗抓取异常: " + t);
                    }
                    if (raw == null || raw.length() < 10) {
                        try {
                            raw = fetchNetease(title, artist, album, durSec);
                        } catch (Throwable t) {
                            XLog.w(TAG, "网易云抓取异常: " + t);
                        }
                    }
                    if (raw != null && raw.length() > 10) {
                        fParsed = parseFull(raw);
                        lines = fParsed.lines;
                        if (lines.isEmpty()) {
                            lines = null;
                        } else if (lines.size() < MIN_LINES) {
                            // 8~11 行多半是试听版: 存下来只会让预告一直对不上
                            XLog.w(TAG, "词库只有 " + lines.size() + " 行, 视为残缺");
                            lines = null;
                        } else {
                            saveToCache(key, raw);
                        }
                    }
                }

                if (lines != null && lines.size() > 0) {
                    memCache.put(key, lines);
                    if (key.equals(currentKey)) {
                        currentLines = lines;
                        if (fParsed != null) {
                            currentTimes = fParsed.times;
                        }
                    }
                    XLog.i(TAG, "歌词就绪(" + (fromCache ? "缓存" : "在线") + "): "
                            + key + "  " + lines.size() + " 行");
                } else {
                    lastFailAt = SystemClock.elapsedRealtime();
                    XLog.i(TAG, "歌词抓取失败: " + key);
                }

                final List<String> fLines = lines;
                final boolean fCache = fromCache;
                if (cb != null) {
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            cb.onLoaded(key, fLines, fCache);
                        }
                    });
                }
            }
        });
    }

    /**
     * 命中率过低时换一个候选重试：作废这首歌的缓存，并让下次搜索跳过上次选中的版本。
     */
    public void requestRetry(final String artist, final String title, final int durSec,
                             final Callback cb) {
        requestRetry(artist, title, null, durSec, cb);
    }

    public void requestRetry(final String artist, final String title, final String album,
                             final int durSec, final Callback cb) {
        String key = songKey(artist, title);
        memCache.remove(key);
        deleteCacheFile(key);
        skipLast = true;
        XLog.i(TAG, "作废当前词库, 换下一个候选重试");
        request(artist, title, album, durSec, cb);
    }

    /** 释放网络线程池(Service 销毁时调用) */
    public void close() {
        try {
            if (pool != null) {
                pool.shutdownNow();
            }
        } catch (Throwable ignored) {
        }
    }

    /** 上一次抓取失败后, 是否该重试（供"又来了一句新歌词"时调用） */
    public boolean shouldRetry() {
        return currentLines == null && lastFailAt > 0
                && SystemClock.elapsedRealtime() - lastFailAt > RETRY_GAP_MS;
    }

    /** 第 i 行的时间戳(毫秒); -1 表示没有 */
    private long timeAt(int i) {
        List<Long> t = currentTimes;
        if (t == null || i < 0 || i >= t.size()) {
            return -1L;
        }
        Long v = t.get(i);
        return v == null ? -1L : v.longValue();
    }

    /** 当前命中行在 LRC 里的时间戳(毫秒); <0 表示没有时间轴 */
    public long matchedTimeMs() {
        List<Long> t = currentTimes;
        int i = lastMatched;
        if (t == null || i < 0 || i >= t.size()) {
            return -1L;
        }
        Long v = t.get(i);
        return v == null ? -1L : v.longValue();
    }

    /** 最后一句歌词的时间戳 —— 用来兜底"这首歌到底多长" */
    public long lastLineTimeMs() {
        List<Long> t = currentTimes;
        if (t == null || t.isEmpty()) {
            return -1L;
        }
        for (int i = t.size() - 1; i >= 0; i--) {
            Long v = t.get(i);
            if (v != null && v.longValue() >= 0) {
                return v.longValue();
            }
        }
        return -1L;
    }

    /** 是否带时间轴(没有就只能退回行号估算) */
    public boolean hasTimeline() {
        return lastLineTimeMs() > 0L;
    }

    /**
     * 粗略进度(0~1): 已匹配行号 / 总行数。
     *
     * <p>拿不到车机真实播放时间时的兜底 —— 歌词行和进度是同步推进的,
     * 用它画进度光条比空着强, 但不要拿它当精确时间用。
     *
     * @return -1 表示还没有词库
     */
    public float progressRatio() {
        List<String> lines = currentLines;
        if (lines == null || lines.isEmpty()) {
            return -1f;
        }
        int i = lastMatched;
        if (i < 0) {
            i = 0;
        }
        float r = (i + 1) / (float) lines.size();
        return r < 0f ? 0f : (r > 1f ? 1f : r);
    }

    /** 取词库开头 n 行(用于"还没开唱时"占位显示) */
    public java.util.List<String> headLines(int n) {
        java.util.List<String> out = new java.util.ArrayList<String>();
        List<String> lines = currentLines;
        if (lines == null) {
            return out;
        }
        for (int i = 0; i < lines.size() && out.size() < n; i++) {
            String s = lines.get(i);
            if (s != null && s.length() > 0) {
                out.add(s);
            }
        }
        return out;
    }

    /** 当前词库归属的 key(歌手|歌名 的 md5), 用于判断"是不是这首歌的词库" */
    public String currentKey() {
        return currentKey;
    }

    public boolean hasLyrics() {
        return currentLines != null && currentLines.size() > 0;
    }

    // ==================================================================
    //  匹配：用蓝牙推来的当前句定位行号
    // ==================================================================

    /**
     * 用蓝牙当前句在 LRC 里定位。
     *
     * <p><b>优先向后小窗口搜索</b>：副歌会重复出现同一句，若全局搜索很容易
     * 跳到后面那段，导致"下一句"预告穿越。所以先看当前位置往后 3 行，
     * 再扩到 8 行，最后才全文搜。
     */
    public Match match(String btLine) {
        return match(btLine, -1L);
    }

    /**
     * @param posMs 当前估算播放位置(毫秒); <=0 表示未知, 退回纯文本匹配。
     *              同一句在前半首(合并行)和后半首(拆分行)各出现一次时,
     *              位置能把远处的"精确匹配"排除掉。
     */
    public Match match(String btLine, long posMs) {
        Match m = new Match();
        List<String> lines = currentLines;
        if (lines == null || lines.isEmpty() || btLine == null) {
            return m;
        }
        String target = normalize(btLine);
        if (target.length() == 0) {
            return m;
        }
        // 版权提示/制作信息不参与匹配(即使词库里也有一模一样的一行)
        if (isNonLyric(btLine)) {
            XLog.v(TAG, "拒绝匹配非歌词行: " + btLine);
            return m;
        }

        // 单字歌词("啊""嘿"): 只允许用来确认一个已经建立的位置,
        // 不允许拿它在整首词库里找位置 —— 那必然乱跳。
        if (target.length() == 1) {
            if (!positionKnown) {
                return m;
            }
            int hit = -1;
            for (int i = Math.max(0, lastMatched); i <= Math.min(lines.size() - 1, lastMatched + 1); i++) {
                if (normalize(lines.get(i)).equals(target)) {
                    hit = i;
                    break;
                }
            }
            if (hit < 0) {
                return m;
            }
            lastMatched = hit;
            m.matched = true;
            m.curr = lines.get(hit);
            m.prev1 = hit >= 1 ? lines.get(hit - 1) : "";
            m.prev2 = hit >= 2 ? lines.get(hit - 2) : "";
            m.next1 = hit + 1 < lines.size() ? lines.get(hit + 1) : "";
            m.next2 = hit + 2 < lines.size() ? lines.get(hit + 2) : "";
            return m;
        }

        int size = lines.size();
        // 允许回退一行: 同一句可能被手机重复推一次
        int from = Math.max(0, lastMatched - 1);
        int found = -1;

        // 0) 有真实进度: 按"文本分 - 时间偏差"给整首词打分
        if (posMs > 0L && hasTimeline()) {
            found = findByPosition(lines, target, posMs);
        }

        // 1) 近窗口精确命中(最常见, 也最可靠)
        if (found < 0) {
            found = findExact(lines, target, from, Math.min(size - 1, lastMatched + 4));
        }
        // 2) 稍远一点精确命中
        if (found < 0) {
            found = findExact(lines, target, from, Math.min(size - 1, lastMatched + 12));
        }
        // 3) 全文精确命中(副歌回跳之类)
        if (found < 0) {
            found = findExact(lines, target, 0, size - 1);
        }
        // 3.5) 短句前缀命中: 手机在"逐字揭示"歌词时会把同一句截短再推一次
        //      (日志里 "悟道修炼不问一生缘劫" 之后紧跟一句 "悟道修炼"),
        //      词库里是整句, 只靠包含关系匹配不上, 于是预告被误清。
        if (found < 0 && target.length() >= 3 && target.length() <= 10) {
            found = findPrefix(lines, target, from, Math.min(size - 1, lastMatched + 3));
        }
        // 4) 近窗口模糊命中(有长度约束, 不会把"呀"这种单字行认成整句)
        if (found < 0) {
            found = findFuzzy(lines, target, from, Math.min(size - 1, lastMatched + 6));
        }
        // 5) 近似命中: 容忍 1~2 个字差异(的/得、他/她、标点等)
        if (found < 0) {
            found = findSimilar(lines, target, from, Math.min(size - 1, lastMatched + 8));
        }
        if (found < 0) {
            found = findSimilar(lines, target, 0, size - 1);
        }
        if (found < 0) {
            return m;
        }

        lastMatched = found;
        positionKnown = true;
        m.matched = true;
        m.curr = lines.get(found);
        m.prev1 = found >= 1 ? lines.get(found - 1) : "";
        m.prev2 = found >= 2 ? lines.get(found - 2) : "";

        // 预告跳过与当前句相同的行: 词库尾部常有重复行, 否则会出现
        // "当前句: 也不悔做你的信徒 / 预告: 也不悔做你的信徒" 这种自我预告
        String curNorm = normalize(m.curr);
        int n1 = found + 1;
        while (n1 < size && (normalize(lines.get(n1)).equals(curNorm)
                || normalize(lines.get(n1)).equals(target))) {
            n1++;
        }
        int n2 = n1 + 1;
        while (n2 < size && (normalize(lines.get(n2)).equals(curNorm)
                || normalize(lines.get(n2)).equals(target))) {
            n2++;
        }
        // 合并行拆半推: "有些情入苦难回绵" 命中 "有些情入苦难回绵 窗间月夕夕成玦"
        // -> 下一句是同行后半段, 不是下一行
        String remainder = mergedRemainder(m.curr, target);
        if (remainder.length() > 0) {
            m.next1 = remainder;
            m.next2 = n1 < size ? lines.get(n1) : "";
        } else {
            m.next1 = n1 < size ? lines.get(n1) : "";
            m.next2 = n2 < size ? lines.get(n2) : "";
        }
        return m;
    }

    /**
     * 按当前进度给整首歌词打分, 选出最合理的行。
     *
     * <p>分数 = 文本分 + 时间惩罚。时间偏差超过 18 秒开始重罚(每秒 300 分),
     * 所以"离当前位置 60 秒的一模一样"会输给"就在当前位置的包含/前缀命中"。
     */
    private int findByPosition(List<String> lines, String target, long posMs) {
        int best = -1;
        double bestScore = Double.MAX_VALUE;
        int size = lines.size();
        for (int i = 0; i < size; i++) {
            double text = textScore(lines.get(i), target);
            if (text < 0) {
                continue;
            }
            double score = text;
            long t = timeAt(i);
            if (t >= 0) {
                long diff = Math.abs(t - posMs);
                if (diff <= 18000L) {
                    score += diff / 1000.0 * 5;          // 窗口内: 轻微偏好更近的
                } else {
                    score += 90 + (diff - 18000L) / 1000.0 * 300;   // 窗口外: 重罚
                }
            }
            if (i >= lastMatched) {
                score -= 10;        // 同分时优先不往回跳
            }
            if (score < bestScore) {
                bestScore = score;
                best = i;
            }
        }
        return best;
    }

    /** 文本相似度分: 完全相同 0, 包含/前缀 250~300, 编辑距离 600+; 不沾边返回 -1 */
    private double textScore(String line, String target) {
        String s = normalize(line);
        if (s.length() == 0 || target.length() == 0) {
            return -1;
        }
        if (s.equals(target)) {
            return 0;
        }
        int shorter = Math.min(s.length(), target.length());
        int longer = Math.max(s.length(), target.length());
        if (shorter >= 3 && longer <= shorter * 3
                && (s.contains(target) || target.contains(s))) {
            return 250;
        }
        if (target.length() >= 3 && s.length() > target.length()
                && (s.startsWith(target) || s.endsWith(target))) {
            return 300;
        }
        if (s.length() >= 3 && target.length() > s.length()
                && target.startsWith(s)) {
            return 300;
        }
        int d = editDistance(s, target, 2);
        if (d >= 0 && d * 5 <= longer) {
            return 600 + d * 100;
        }
        return -1;
    }

    /** 这一行的剩余部分(合并行被拆开推时, 后半段就是下一句预告) */
    private String mergedRemainder(String line, String target) {
        if (line == null || target == null) {
            return "";
        }
        String[] parts = line.trim().split("\\s+");
        if (parts.length < 2) {
            return "";
        }
        StringBuilder norm = new StringBuilder();
        for (int i = 0; i < parts.length - 1; i++) {
            norm.append(normalize(parts[i]));
            if (norm.toString().equals(target)) {
                StringBuilder rest = new StringBuilder();
                for (int k = i + 1; k < parts.length; k++) {
                    if (rest.length() > 0) {
                        rest.append(' ');
                    }
                    rest.append(parts[k]);
                }
                return rest.toString();
            }
        }
        return "";
    }

    /**
     * 前缀命中: 词库整句以目标开头。
     *
     * <p>只用于 3~10 字的短片段, 且限制在游标附近, 避免把"我""啊"这种
     * 极短词匹配到随便一行上。
     */
    private int findPrefix(List<String> lines, String target, int from, int to) {
        for (int i = Math.max(0, from); i <= to && i < lines.size(); i++) {
            String s = normalize(lines.get(i));
            if (s.length() > target.length()
                    && (s.startsWith(target) || s.endsWith(target))) {
                return i;                    // 前半句 / 后半句都能吸附到整句
            }
        }
        return -1;
    }

    /** 精确命中: 归一化后完全相等 */
    private int findExact(List<String> lines, String target, int from, int to) {
        for (int i = Math.max(0, from); i <= to && i < lines.size(); i++) {
            if (normalize(lines.get(i)).equals(target)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 模糊命中: 允许包含关系, 但必须满足长度约束。
     *
     * <p>原来的实现只看 {@code contains}, 词库里一行"呀"会被任意含"呀"的句子命中,
     * 把 lastMatched 一路推到末尾再也回不来 —— 表现为"预告一直是老句子"或干脆没有。
     */
    private int findFuzzy(List<String> lines, String target, int from, int to) {
        for (int i = Math.max(0, from); i <= to && i < lines.size(); i++) {
            String s = normalize(lines.get(i));
            if (s.length() == 0) {
                continue;
            }
            int shorter = Math.min(s.length(), target.length());
            int longer = Math.max(s.length(), target.length());
            // 邻域窗口内(前后几行)放宽到 3 个字: 日志里 "头也不抬" vs "那头也不抬"
            // 就是差一个字的短句, 用 6 字门槛永远匹配不上。全局搜索仍要求 6 字,
            // 否则短句会把游标带到别处。
            boolean near = (to - from) <= 4;
            if (shorter < (near ? 3 : 6)) {
                continue;
            }
            if (longer > shorter * 2) {
                continue;                 // 长度差一倍以上, 基本不是同一句
            }
            if (s.contains(target) || target.contains(s)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 近似命中: 允许 1~2 个字的差异。
     *
     * <p>实测同一句在不同来源里常有一字之差(词库"过得好吗" vs 手机"过的好吗")，
     * 只靠包含关系匹配不上。这里用编辑距离，并要求差异比例不超过 20%。
     */
    private int findSimilar(List<String> lines, String target, int from, int to) {
        for (int i = Math.max(0, from); i <= to && i < lines.size(); i++) {
            String s = normalize(lines.get(i));
            if (s.length() == 0) {
                continue;
            }
            int maxLen = Math.max(s.length(), target.length());
            int minLen = Math.min(s.length(), target.length());
            if (minLen < 6 || maxLen > minLen * 2) {
                continue;
            }
            int d = editDistance(s, target, 2);
            if (d <= 2 && d * 5 <= maxLen) {
                return i;
            }
        }
        return -1;
    }

    /** 粗判歌手是否对得上(允许包含关系, 去掉空格/&/等噪音) */
    private static boolean artistMatch(String want, String got) {
        String a = normalizeArtist(want);
        String b = normalizeArtist(got);
        if (a.length() == 0 || b.length() == 0) {
            return false;
        }
        return a.contains(b) || b.contains(a);
    }

    private static String normalizeArtist(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                sb.append(Character.toLowerCase(c));
            }
        }
        return sb.toString();
    }

    /** 带上限的编辑距离: 超过 limit 就提前返回 limit+1, 避免无意义计算 */
    private static int editDistance(String a, String b, int limit) {
        if (a.equals(b)) {
            return 0;
        }
        int n = a.length();
        int m = b.length();
        if (Math.abs(n - m) > limit) {
            return limit + 1;
        }
        int[] prev = new int[m + 1];
        int[] cur = new int[m + 1];
        for (int j = 0; j <= m; j++) {
            prev[j] = j;
        }
        for (int i = 1; i <= n; i++) {
            cur[0] = i;
            int rowMin = cur[0];
            for (int j = 1; j <= m; j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                int v = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
                cur[j] = v;
                if (v < rowMin) {
                    rowMin = v;
                }
            }
            if (rowMin > limit) {
                return limit + 1;
            }
            int[] tmp = prev;
            prev = cur;
            cur = tmp;
        }
        return prev[m];
    }

    /** 去掉标点/空格/括号内容并转小写 */
    private static String normalize(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                sb.append(Character.toLowerCase(c));
            }
        }
        return sb.toString();
    }

    // ==================================================================
    //  LRC 解析
    // ==================================================================

    /** 去掉时间轴与元信息行，得到纯净歌词数组 */
    /** 解析结果: 歌词行 + 每行的时间戳(毫秒, -1 表示没有时间轴) */
    public static final class Parsed {
        public final List<String> lines = new ArrayList<String>();
        public final List<Long> times = new ArrayList<Long>();

        public long timeAt(int i) {
            if (i < 0 || i >= times.size()) {
                return -1L;
            }
            Long v = times.get(i);
            return v == null ? -1L : v.longValue();
        }
    }

    public static List<String> parse(String raw) {
        return parseFull(raw).lines;
    }

    /**
     * 完整解析: 同时保留每行的 [mm:ss.xx] 时间戳。
     *
     * <p>以前这里把时间轴直接丢掉了, 于是"这首歌现在唱到第几秒"完全无从得知,
     * 进度条只能用"第几行/总行数"去估 —— 估出来的值既会倒退, 也会在歌没唱完时
     * 就走满。时间戳一直就在下载到的 LRC 里, 留着不用才是浪费。
     */
    public static Parsed parseFull(String raw) {
        Parsed out = new Parsed();
        if (raw == null) {
            return out;
        }
        if (raw.length() > 0 && raw.charAt(0) == '\uFEFF') {
            raw = raw.substring(1);
        }
        String[] rows = raw.split("\\r?\\n");
        for (int i = 0; i < rows.length; i++) {
            String line = rows[i].replace("\uFEFF", "");
            String text = line.trim();
            long time = -1L;
            // 行首的方括号: [mm:ss.xx] 是时间轴, [ar:] [ti:] 等是文件头
            while (text.startsWith("[")) {
                int close = text.indexOf(']');
                if (close <= 0 || close > 40) {
                    break;
                }
                String tag = text.substring(1, close);
                long t = parseTimeTag(tag);
                if (t >= 0 && time < 0) {
                    time = t;          // 多重时间标签只取第一个
                }
                text = text.substring(close + 1).trim();
            }
            if (text.length() == 0) {
                continue;
            }
            if (isMeta(text) || isNonLyric(text)) {
                continue;
            }
            out.lines.add(text);
            out.times.add(Long.valueOf(time));
        }
        return out;
    }

    /** "[01:23.45]" / "01:23.456" / "83" -> 毫秒; 不是时间标签返回 -1 */
    private static long parseTimeTag(String tag) {
        if (tag == null || tag.length() < 2) {
            return -1L;
        }
        // 只接受 "mm:ss" 或 "mm:ss.xx" / "mm:ss:xx" 形态, 其余(ar:/ti:/hash:)一律丢弃
        int colon = tag.indexOf(':');
        if (colon <= 0) {
            return -1L;
        }
        try {
            int min = Integer.parseInt(tag.substring(0, colon).trim());
            String rest = tag.substring(colon + 1).trim();
            int sep = rest.indexOf(':');
            if (sep < 0) {
                sep = rest.indexOf('.');
            }
            String secPart = sep < 0 ? rest : rest.substring(0, sep);
            String fracPart = sep < 0 ? "" : rest.substring(sep + 1);
            int sec = Integer.parseInt(secPart.trim());
            long ms = min * 60000L + sec * 1000L;
            if (fracPart.length() > 0) {
                while (fracPart.length() < 3) {
                    fracPart = fracPart + "0";
                }
                ms += Long.parseLong(fracPart.substring(0, 3));
            }
            return ms < 0 ? -1L : ms;
        } catch (Throwable t) {
            return -1L;
        }
    }

    /**
     * 判断一行是不是"非歌词"(制作人员名单、版权信息等)。
     *
     * <p>手机通过蓝牙会把 {@code 作词：xxx / 编曲：xxx / 鸣谢：xxx} 这类行
     * 也当歌词推过来。它们既不该拿去匹配，也不该算进命中率统计 ——
     * 之前正是这些行把命中率拉到 25%，触发了"本曲停用预告"。
     */
    private static boolean isAscii(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c > 0x7F) {
                return false;
            }
        }
        return s.length() > 0;
    }

    /** 纯英文前缀里的制作信息关键词 */
    private static boolean isEnglishCredit(String low) {
        String[] words = {"lyric", "compos", "arrang", "produc", "vocal", "guitar",
                "bass", "drum", "string", "mix", "master", "record", "studio",
                "engineer", "publish", "backing", "harmon", "op", "sp", "by"};
        for (int i = 0; i < words.length; i++) {
            if (low.contains(words[i])) {
                return true;
            }
        }
        return false;
    }

    /** 冒号前的文字是不是制作信息字段名(词/曲/编曲/出品...) */
    public static boolean isCreditWord(String prefix) {
        if (prefix == null) {
            return false;
        }
        String p = prefix.trim().toLowerCase(Locale.US);
        if (p.length() == 0) {
            return false;
        }
        if ("\u8bcd".equals(p) || "\u66f2".equals(p)) {     // "词" / "曲"
            return true;
        }
        for (int i = 0; i < CREDIT_WORDS.length; i++) {
            if (p.contains(CREDIT_WORDS[i])) {
                return true;
            }
        }
        return false;
    }

    /** 制作信息里常见的字段名(冒号前的部分) */
    private static final String[] CREDIT_WORDS = {
            "作词", "作曲", "编曲", "制作", "混音", "母带", "吉他", "吉它", "贝斯",
            "鼓手", "键盘", "监制", "出品", "发行", "统筹", "企划", "视觉", "鸣谢",
            "版权", "和声", "合声", "原唱", "演唱", "配唱", "弦乐", "录音", "后期",
            "戏腔", "念白", "旁白", "贴混", "母带", "统筹", "发行", "op", "sp",
            // 日志里实际漏网的那批职位/乐器
            "主唱", "鼓", "经纪", "厂牌", "封面", "设计", "总监", "风笛", "技师",
            "调音", "童声", "宣传", "提琴", "钢琴", "萨克斯", "笛子", "二胡",
            "古筝", "唢呐", "口琴", "手风琴", "编配", "改编", "填词", "谱曲",
            "录音室", "录音棚", "混音室", "制作人", "出品人", "词曲",
            "编混", "策划", "推广", "企划", "统筹",
            "京胡", "和音", "音频编辑", "人声编辑", "制作公司", "商务统筹",
            "戏曲", "intro", "弦乐编写", "配器", "总监制", "出品方",
    };

    /**
     * 判断一行是不是"非歌词"(制作人员名单、版权信息等)。
     *
     * <p>手机通过蓝牙会把 {@code 作词：xxx / 编曲：xxx / 鸣谢：xxx} 这类行
     * 也当歌词推过来。它们既不该拿去匹配，也不该算进命中率统计 ——
     * 之前正是这些行把命中率拉到 25%，触发了"本曲停用预告"。
     *
     * <p>判定方式是看冒号前的字段名，而不是"有没有冒号"：
     * 歌词里偶尔也会有"我说：…"，不能一刀切。
     */
    public static boolean isNonLyric(String s) {
        if (s == null) {
            return true;
        }
        String t = s.trim();
        if (t.length() == 0) {
            return true;
        }
        int colon = -1;
        for (int i = 0; i < t.length() && i <= 8; i++) {
            char c = t.charAt(i);
            if (c == '\uFF1A' || c == ':') {        // 全角/半角冒号
                colon = i;
                break;
            }
        }
        if (colon > 0) {
            String prefix = t.substring(0, colon).trim();
            if (isCreditWord(prefix)) {
                return true;
            }
            // 纯英文前缀("Lyrics by"/"Produced by"/"Recording Studio")中文关键字拦不到
            if (isAscii(prefix) && prefix.length() <= 40
                    && isEnglishCredit(prefix.toLowerCase(Locale.US))) {
                return true;
            }
            // 通用结构: "XXX：YYY@工作室" —— 冒号后面带 @ 的基本都是署名行
            String tail = t.substring(colon + 1);
            if (tail.indexOf('@') >= 0 || tail.indexOf('＠') >= 0) {
                return true;
            }
        }
        // 不带冒号的版权/授权提示: 「版权所有未经许可请勿使用」这类。
        // 只在句子较短时判定, 正常歌词里偶尔出现这些词也不会误伤。
        if (t.length() <= 40) {
            for (int i = 0; i < NON_LYRIC_PHRASES.length; i++) {
                if (t.contains(NON_LYRIC_PHRASES[i])) {
                    return true;
                }
            }
        }
        for (int i = 0; i < META_KEYS.length; i++) {
            if (t.startsWith(META_KEYS[i])) {
                return true;
            }
        }
        return false;
    }

    /** 版权/授权类提示(不需要冒号也能判定) */
    private static final String[] NON_LYRIC_PHRASES = {
            "版权所有", "未经许可", "请勿使用", "著作权", "翻唱翻录", "授权本", "侵权",
    };

    private static boolean isMeta(String s) {
        String low = s.toLowerCase(Locale.US);
        for (int i = 0; i < META_KEYS.length; i++) {
            if (low.startsWith(META_KEYS[i])) {
                return true;
            }
        }
        // "词：xxx" / "曲：xxx" 之类
        if ((s.startsWith("词") || s.startsWith("曲")) && s.contains("：")) {
            return true;
        }
        return false;
    }

    // ==================================================================
    //  在线抓取
    // ==================================================================

    /** 酷狗：搜索 -> 下载（返回 base64 的 lrc） */
    /**
     * 酷狗：优先走「曲库搜索 → hash → 歌词候选」三步流程。
     *
     * <p>为什么要换：原来直接请求 {@code lyrics.kugou.com/search?keyword=}，
     * 那是关键词直查的旧入口，对翻唱/冷门歌基本返回空。实测
     * "半吨兄弟 - 大雨还在下" 旧入口 0 个候选，而曲库搜索能拿到 hash
     * （29996cdc...），再用 hash 查歌词能返回 8 个候选（含官方推荐词）。
     *
     * <p>旧入口保留作兜底：有些冷门歌在曲库里搜不到、但关键词直查反而有。
     */
    private String fetchKugou(String artist, String title, String album, int durSec)
            throws Exception {
        try {
            String hash = kugouFindHash(artist, title, album, durSec);
            if (hash != null) {
                String lrc = kugouLyricByHash(hash, artist, title, durSec);
                if (lrc != null) {
                    return lrc;
                }
                XLog.w(TAG, "酷狗 hash 流程没拿到歌词, 回退关键词直查");
            } else {
                XLog.i(TAG, "酷狗曲库没搜到, 回退关键词直查");
            }
        } catch (Throwable t) {
            XLog.w(TAG, "酷狗 hash 流程异常: " + t);
        }
        return kugouByKeyword(artist, title, durSec);
    }

    /** 第一步：曲库搜索，挑一首最像的，返回它的 hash */
    private String kugouFindHash(String artist, String title, String album, int durSec)
            throws Exception {
        String kw = (artist == null || artist.length() == 0) ? title : (artist + " " + title);
        String url = "http://mobilecdn.kugou.com/api/v3/search/song?format=json&page=1&pagesize=8&keyword="
                + URLEncoder.encode(kw, "UTF-8");
        String body = httpGet(url, null);
        if (body == null) {
            return null;
        }
        JSONObject data = new JSONObject(body).optJSONObject("data");
        if (data == null) {
            return null;
        }
        JSONArray info = data.optJSONArray("info");
        if (info == null || info.length() == 0) {
            return null;
        }

        long wantMs = durSec > 0 ? durSec * 1000L : 0L;
        String bestHash = null;
        String bestDesc = "";
        long bestScore = Long.MAX_VALUE;
        for (int i = 0; i < info.length(); i++) {
            JSONObject it = info.optJSONObject(i);
            if (it == null) {
                continue;
            }
            String hash = it.optString("hash");
            if (hash.length() == 0) {
                continue;
            }
            // ★ 重试时不要跳过上次的曲库结果。日志里《沧海一声笑》重试后换成了
            //   "粤语合唱版(139s)" —— 那是另一首录音, 歌词自然全对不上。
            //   重试只该换词库版本, 不该换歌。
            String singer = it.optString("singername");
            String songName = it.optString("songname");
            long d = it.optLong("duration", 0L) * 1000L;      // 曲库返回的是秒
            if (d > 0 && d < 60000L) {
                continue;                                      // 片段/试听
            }
            // ★ 打分: 标题完全一致 >> 标题是变体(DJ/Remix/律动版) >> 对不上
            //   时长只做微调且封顶 —— 之前是直接累加时长差, 曲库里原版那条
            //   一旦没有 duration 就会被罚 60000, 反而输给 217s 的 Remix 版。
            long score = 0L;
            if (!artistMatch(artist, singer)) {
                score += 1000000000L;
            }
            String wantTitle = normalizeArtist(title);
            String gotTitle = normalizeArtist(songName);
            boolean exactTitle = wantTitle.length() > 0 && wantTitle.equals(gotTitle);
            if (exactTitle) {
                // 最好的情况, 不加分
            } else if (wantTitle.length() > 0 && gotTitle.contains(wantTitle)) {
                score += 200000000L;                           // 变体
            } else {
                score += 800000000L;                           // 无关
            }
            // 用户要找的是原版, 却给回 Remix/DJ/翻唱 —— 重罚
            if (!hasVariantWord(title) && hasVariantWord(songName)) {
                score += 300000000L;
            }
            // ★ 专辑名对得上就加分: 车机推送的专辑是最可靠的"同一张碟"信号,
            //   能有效压过那些歌名一样但来自不同合辑/翻唱集的候选。
            if (albumMatches(album, it.optString("album_name"))) {
                score -= 150000000L;
                if (score < 0L) {
                    score = 0L;
                }
            }
            if (wantMs > 0 && d > 0) {
                score += Math.min(Math.abs(d - wantMs), 120000L);
            } else {
                score += 120000L;                              // 缺时长: 与"差 2 分钟"等价
            }
            if (score < bestScore) {
                bestScore = score;
                bestHash = hash;
                bestDesc = singer + " - " + songName + " (" + (d / 1000) + "s)"
                        + (exactTitle ? " [标题一致]" : "");
            }
        }
        if (bestHash != null) {
            lastKugouHash = bestHash;
            XLog.i(TAG, "酷狗曲库命中: " + bestDesc);
        }
        return bestHash;
    }

    /** 第二步 + 第三步：用 hash 查歌词候选，再下载 */
    /** 上一次用过的歌词候选 id: 重试时换一个词库版本, 而不是换一首歌 */
    private String lastLyricId = "";

    private String kugouLyricByHash(String hash, String artist, String title, int durSec)
            throws Exception {
        String url = "http://krcs.kugou.com/search?ver=1&man=yes&client=mobi&hash="
                + URLEncoder.encode(hash, "UTF-8");
        String body = httpGet(url, null);
        if (body == null) {
            return null;
        }
        JSONArray cands = new JSONObject(body).optJSONArray("candidates");
        if (cands == null || cands.length() == 0) {
            return null;
        }

        long wantMs = durSec > 0 ? durSec * 1000L : 0L;
        JSONObject best = null;
        String bestDesc = "";
        long bestScore = Long.MAX_VALUE;
        for (int i = 0; i < cands.length(); i++) {
            JSONObject c = cands.optJSONObject(i);
            if (c == null) {
                continue;
            }
            long d = c.optLong("duration", 0L);            // 歌词候选是毫秒
            if (d > 0 && d < 60000L) {
                continue;
            }
            String cid = c.optString("id");
            String csinger = c.optString("singer");
            String csong = c.optString("song");
            // ★ 歌手必须对上。《红昭愿》曲库命中是对的(音阙诗听), 但歌词候选里有
            //   20 份同名翻唱, 只按时长挑就选中了"小雪妖"那一版, 整首词全对不上。
            long score = Math.min(wantMs > 0 && d > 0 ? Math.abs(d - wantMs) : 120000L,
                    120000L);
            if (!artistMatch(artist, csinger)) {
                score += 300000L;                    // 相当于差 5 分钟, 必然排后面
            }
            if (title != null && title.length() > 0
                    && !normalizeArtist(csong).contains(normalizeArtist(title))) {
                score += 100000L;
            }
            if (skipLast && cid.equals(lastLyricId)) {
                score += 50000L;                     // 重试换版本, 仍是同一首歌
            }
            if (score < bestScore) {
                bestScore = score;
                best = c;
                bestDesc = csinger + " - " + csong + " " + d + "ms";
            }
        }
        if (best == null) {
            return null;
        }
        lastLyricId = best.optString("id");
        XLog.i(TAG, "酷狗歌词候选: " + cands.length() + " 个, 选用 " + bestDesc);

        return kugouDownload(best.optString("id"), best.optString("accesskey"));
    }

    /** 旧入口兜底：关键词直查 */
    private String kugouByKeyword(String artist, String title, int durSec) {
        try {
            String kw = (artist == null || artist.length() == 0) ? title : (artist + " - " + title);
            StringBuilder url = new StringBuilder(
                    "http://lyrics.kugou.com/search?ver=1&man=yes&client=pc");
            url.append("&keyword=").append(URLEncoder.encode(kw, "UTF-8"));
            if (durSec > 0) {
                url.append("&duration=").append(durSec * 1000);
            }
            String body = httpGet(url.toString(), null);
            if (body == null) {
                return null;
            }
            JSONArray cands = new JSONObject(body).optJSONArray("candidates");
            if (cands == null || cands.length() == 0) {
                return null;
            }
            JSONObject first = cands.getJSONObject(0);
            XLog.i(TAG, "酷狗关键词直查命中: " + cands.length() + " 个候选");
            return kugouDownload(first.optString("id"), first.optString("accesskey"));
        } catch (Throwable t) {
            XLog.w(TAG, "酷狗关键词直查异常: " + t);
            return null;
        }
    }

    /** 下载歌词正文(base64) */
    private String kugouDownload(String id, String accesskey) {
        if (id == null || id.length() == 0 || accesskey == null || accesskey.length() == 0) {
            return null;
        }
        try {
            String dl = "http://lyrics.kugou.com/download?ver=1&client=pc&fmt=lrc&charset=utf8"
                    + "&id=" + URLEncoder.encode(id, "UTF-8")
                    + "&accesskey=" + URLEncoder.encode(accesskey, "UTF-8");
            String dlBody = httpGet(dl, null);
            if (dlBody == null) {
                return null;
            }
            String content = new JSONObject(dlBody).optString("content");
            if (content.length() == 0) {
                return null;
            }
            return new String(Base64.decode(content, Base64.DEFAULT), "UTF-8");
        } catch (Throwable t) {
            XLog.w(TAG, "歌词下载异常: " + t);
            return null;
        }
    }

    /**
     * 专辑名是否对得上。
     *
     * <p>只做"包含"判断而不是相等: 车机常把平台后缀一起推过来
     * (例如 "去有风的地方 电视剧影视原声带"), 而曲库只存 "去有风的地方"。
     * 要求至少 2 个字符, 避免空专辑或单字撞上任何候选。
     */
    private static boolean albumMatches(String want, String got) {
        if (want == null || got == null) {
            return false;
        }
        String w = normalizeArtist(want);
        String g = normalizeArtist(got);
        if (w.length() < 2 || g.length() < 2) {
            return false;
        }
        return w.equals(g) || w.contains(g) || g.contains(w);
    }

    /** 歌名里带这些字样说明是变体版本 */
    private static boolean hasVariantWord(String name) {
        if (name == null) {
            return false;
        }
        String s = name.toLowerCase(Locale.US);
        String[] words = {"remix", "dj", "live", "伴奏", "翻唱", "cover", "纯音乐",
                "instrumental", "karaoke", "单曲循环", "加速", "慢速"};
        for (int i = 0; i < words.length; i++) {
            if (s.contains(words[i])) {
                return true;
            }
        }
        return false;
    }

    /** 歌名比对: 允许"大雨还在下" vs "大雨还在下 (烟嗓版)"这种包含关系 */
    private static boolean titleMatch(String want, String got) {
        String a = normalizeArtist(want);
        String b = normalizeArtist(got);
        if (a.length() == 0 || b.length() == 0) {
            return false;
        }
        return a.equals(b) || a.contains(b) || b.contains(a);
    }

    /** 网易云：搜索 -> 歌词 */
    private String fetchNetease(String title, String artist, String album, int durSec)
            throws Exception {
        String kw = title + " " + (artist == null ? "" : artist);
        String search = "http://music.163.com/api/search/get?s="
                + URLEncoder.encode(kw.trim(), "UTF-8") + "&type=1&offset=0&limit=10";
        Map<String, String> h = new HashMap<String, String>();
        h.put("Referer", "http://music.163.com");
        String body = httpGet(search, h);
        if (body == null) {
            return null;
        }
        JSONObject json = new JSONObject(body);
        JSONObject result = json.optJSONObject("result");
        if (result == null) {
            return null;
        }
        JSONArray songs = result.optJSONArray("songs");
        if (songs == null || songs.length() == 0) {
            return null;
        }
        // 同样不能盲取 [0]: 同一首歌名下有大量翻唱版本, 歌词文本各不相同。
        // 优先"歌手名能对上", 其次"时长最接近"。
        long wantMs = durSec > 0 ? durSec * 1000L : 0L;
        long songId = 0;
        String chosen = "";
        long bestScore = Long.MAX_VALUE;
        for (int i = 0; i < songs.length(); i++) {
            JSONObject sg = songs.optJSONObject(i);
            if (sg == null) {
                continue;
            }
            long id = sg.optLong("id", 0);
            if (id == 0) {
                continue;
            }
            if (skipLast && id == lastNeteaseId) {
                continue;                                      // 上次用的就是这个
            }
            String name = sg.optString("name");
            String singer = "";
            JSONArray arts = sg.optJSONArray("artists");
            if (arts != null && arts.length() > 0) {
                JSONObject a0 = arts.optJSONObject(0);
                if (a0 != null) {
                    singer = a0.optString("name");
                }
            }
            long d = sg.optLong("duration", 0L);
            if (d > 0 && d < 60000L) {
                continue;                           // 片段/试听, 歌词往往只有副歌
            }

            // 歌手对不上就加很大的惩罚, 让它排到后面
            long score = artistMatch(artist, singer) ? 0L : 1000000000L;
            if (!hasVariantWord(title) && hasVariantWord(name)) {
                score += 300000000L;
            }
            JSONObject alObj = sg.optJSONObject("album");
            if (albumMatches(album, alObj == null ? null : alObj.optString("name"))) {
                score -= 150000000L;
                if (score < 0L) {
                    score = 0L;
                }
            }
            if (wantMs > 0 && d > 0) {
                score += Math.abs(d - wantMs);
            } else {
                score += 60000L;
            }
            if (score < bestScore) {
                bestScore = score;
                songId = id;
                chosen = singer + " - " + name;
            }
        }
        if (songId == 0) {
            return null;
        }
        lastNeteaseId = songId;
        XLog.i(TAG, "网易云候选: " + songs.length() + " 个, 选用 " + chosen);

        String lyricUrl = "http://music.163.com/api/song/lyric?os=pc&id=" + songId + "&lv=-1";
        String lb = httpGet(lyricUrl, h);
        if (lb == null) {
            return null;
        }
        JSONObject lj = new JSONObject(lb);
        JSONObject lrc = lj.optJSONObject("lrc");
        if (lrc == null) {
            return null;
        }
        return lrc.optString("lyric");
    }

    // ==================================================================
    //  HTTP（手动跟随跳转 + TLS1.2 兜底）
    // ==================================================================

    private String httpGet(String url, Map<String, String> headers) {
        String cur = url;
        try {
            for (int hop = 0; hop < 5; hop++) {
                HttpURLConnection conn = open(cur, headers);
                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    conn.disconnect();
                    if (loc == null || loc.length() == 0) {
                        return null;
                    }
                    cur = resolve(cur, loc);
                    continue;
                }
                if (code != 200) {
                    XLog.w(TAG, "HTTP " + code + "  " + cur);
                    conn.disconnect();
                    return null;
                }
                String text = readAll(conn.getInputStream());
                conn.disconnect();
                return text;
            }
        } catch (Throwable t) {
            XLog.w(TAG, "请求失败 " + cur + " : " + t.getClass().getSimpleName());
        }
        return null;
    }

    private HttpURLConnection open(String url, Map<String, String> headers) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(TIMEOUT_MS);
        conn.setReadTimeout(TIMEOUT_MS);
        conn.setInstanceFollowRedirects(false);
        conn.setRequestProperty("User-Agent", UA);
        conn.setRequestProperty("Accept", "*/*");
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                conn.setRequestProperty(e.getKey(), e.getValue());
            }
        }
        // Android 4.4 部分机型默认不启用 TLS1.2, https 时显式指定
        if (conn instanceof javax.net.ssl.HttpsURLConnection) {
            try {
                javax.net.ssl.SSLContext sc =
                        javax.net.ssl.SSLContext.getInstance("TLSv1.2");
                sc.init(null, null, null);
                ((javax.net.ssl.HttpsURLConnection) conn)
                        .setSSLSocketFactory(sc.getSocketFactory());
            } catch (Throwable ignored) {
            }
        }
        return conn;
    }

    private static String resolve(String base, String loc) throws Exception {
        if (loc.startsWith("http://") || loc.startsWith("https://")) {
            return loc;
        }
        URL b = new URL(base);
        if (loc.startsWith("/")) {
            return b.getProtocol() + "://" + b.getHost()
                    + (b.getPort() > 0 ? (":" + b.getPort()) : "") + loc;
        }
        String path = b.getPath();
        int slash = path.lastIndexOf('/');
        return b.getProtocol() + "://" + b.getHost()
                + (b.getPort() > 0 ? (":" + b.getPort()) : "")
                + path.substring(0, slash + 1) + loc;
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) {
            bos.write(buf, 0, n);
        }
        in.close();
        return new String(bos.toByteArray(), "UTF-8");
    }

    // ==================================================================
    //  本地缓存
    // ==================================================================

    /** 缓存格式版本: 候选选择逻辑变了, 旧缓存的词库可能是错的, 换目录直接作废 */
    private static final String CACHE_DIR = "lrc_cache4";
    private static boolean legacyCacheCleared;

    /** 一次性清掉旧版本缓存(v1 的目录名是 lrc_cache) */
    private void clearLegacyCacheOnce() {
        if (legacyCacheCleared) {
            return;
        }
        legacyCacheCleared = true;
        String[] legacy = {"lrc_cache", "lrc_cache2", "lrc_cache3"};
        for (int k = 0; k < legacy.length; k++) {
            try {
                File old = new File(ctx.getFilesDir(), legacy[k]);
                if (old.isDirectory()) {
                    File[] fs = old.listFiles();
                    if (fs != null) {
                        for (int i = 0; i < fs.length; i++) {
                            //noinspection ResultOfMethodCallIgnored
                            fs[i].delete();
                        }
                    }
                    //noinspection ResultOfMethodCallIgnored
                    old.delete();
                    XLog.i(TAG, "已清理旧版歌词缓存: " + legacy[k]);
                }
            } catch (Throwable t) {
                XLog.w(TAG, "清理旧缓存失败: " + legacy[k] + " " + t);
            }
        }
    }

    private File cacheDir() {
        clearLegacyCacheOnce();
        File dir = new File(ctx.getFilesDir(), CACHE_DIR);
        if (!dir.exists() && !dir.mkdirs()) {
            return null;
        }
        return dir;
    }

    /**
     * 统一的歌曲标识: md5(artist + "_" + title)。
     *
     * <p>必须是 public static —— 之前 ProbeService 自己拼 "artist|title" 去和
     * currentKey() 比较，一边是明文一边是 MD5，永远不相等，导致匹配分支一次都进不去。
     */
    public static String songKey(String artist, String title) {
        String t = title == null ? "" : title.trim();
        if (t.length() == 0) {
            return "";
        }
        String a = artist == null ? "" : artist.trim();
        return md5(a + "_" + t);
    }

    private Parsed loadParsedFromCache(String key) {
        try {
            File dir = cacheDir();
            if (dir == null) {
                return null;
            }
            File f = new File(dir, key + ".lrc");
            if (!f.exists()) {
                return null;
            }
            String raw = readAll(new java.io.FileInputStream(f));
            Parsed p = parseFull(raw);
            return p.lines.isEmpty() ? null : p;
        } catch (Throwable t) {
            return null;
        }
    }

    private List<String> loadFromCache(String key) {
        try {
            File dir = cacheDir();
            if (dir == null) {
                return null;
            }
            File f = new File(dir, key + ".lrc");
            if (!f.exists()) {
                return null;
            }
            String raw = readAll(new java.io.FileInputStream(f));
            List<String> lines = parse(raw);
            return lines.isEmpty() ? null : lines;
        } catch (Throwable t) {
            return null;
        }
    }

    private void deleteCacheFile(String key) {
        try {
            File dir = cacheDir();
            if (dir == null) {
                return;
            }
            File f = new File(dir, key + ".lrc");
            if (f.exists()) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        } catch (Throwable ignored) {
        }
    }

    private void saveToCache(String key, String raw) {
        try {
            File dir = cacheDir();
            if (dir == null) {
                return;
            }
            File f = new File(dir, key + ".lrc");
            FileOutputStream fos = new FileOutputStream(f);
            fos.write(raw.getBytes("UTF-8"));
            fos.close();
            pruneCache(dir);
        } catch (Throwable ignored) {
        }
    }

    /** 超过 300 首就删最旧的 */
    private void pruneCache(File dir) {
        try {
            File[] files = dir.listFiles();
            if (files == null || files.length <= MAX_CACHE_FILES) {
                return;
            }
            Arrays.sort(files, new Comparator<File>() {
                @Override
                public int compare(File a, File b) {
                    long ta = a.lastModified();
                    long tb = b.lastModified();
                    return ta < tb ? -1 : (ta > tb ? 1 : 0);   // 旧的在前
                }
            });
            int remove = files.length - MAX_CACHE_FILES;
            for (int i = 0; i < remove; i++) {
                //noinspection ResultOfMethodCallIgnored
                files[i].delete();
            }
        } catch (Throwable ignored) {
        }
    }

    /** 清空本地歌词缓存 */
    public void clearCache() {
        try {
            memCache.clear();
            currentLines = null;
            File dir = cacheDir();
            if (dir == null) {
                return;
            }
            File[] files = dir.listFiles();
            if (files != null) {
                for (int i = 0; i < files.length; i++) {
                    //noinspection ResultOfMethodCallIgnored
                    files[i].delete();
                }
            }
            XLog.i(TAG, "本地歌词缓存已清空");
        } catch (Throwable ignored) {
        }
    }

    public int cacheCount() {
        try {
            File dir = cacheDir();
            if (dir == null) {
                return 0;
            }
            File[] files = dir.listFiles();
            return files == null ? 0 : files.length;
        } catch (Throwable t) {
            return 0;
        }
    }

    private static String md5(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (int i = 0; i < d.length; i++) {
                int v = d[i] & 0xFF;
                if (v < 16) {
                    sb.append('0');
                }
                sb.append(Integer.toHexString(v));
            }
            return sb.toString();
        } catch (Throwable t) {
            return Integer.toHexString(s.hashCode());
        }
    }
}
