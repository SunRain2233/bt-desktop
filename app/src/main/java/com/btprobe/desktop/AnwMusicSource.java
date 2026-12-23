package com.btprobe.desktop;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.IBinder;
import android.os.SystemClock;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;

import java.util.ArrayList;
import java.util.List;

/**
 * AnwSDK 音乐数据源 —— v4 的核心。
 *
 * <h3>重大发现(实测日志验证)</h3>
 * 车机自带的「蓝牙音乐」App 根本不解析歌词, 它只是把 AVRCP 的 Title 字段显示出来。
 * 真正在推歌词的是<b>手机上的音乐 App</b>: 它开启「车载歌词」后, 会把
 * <b>当前歌词行</b>塞进 AVRCP 的 Title 元素属性里。
 *
 * <p>我们直连 AnwSDK 后, 用 {@code ANWBT_A2DPGetCurrentAttributes(int)} 取到的
 * 每个参数就是一路 AVRCP 元素属性。实测(两首歌交叉验证)得到映射:
 * <pre>
 *   attr(1) = 当前歌词行(手机 App 推的)     例: "我们的爱 过了就不再回来"
 *   attr(2) = "歌手-歌名"                    例: "F.I.R.飞儿乐团-我们的爱"
 *   attr(3) = 专辑                           例: "每一刻都是崭新的"
 *   attr(4) = 音轨号                         例: "1"
 *   attr(5) = 总音轨数                       例: "1"
 *   attr(6) = 流派                           例: "Unavailable"
 *   attr(7) = 时长(毫秒)                     例: "287026"
 * </pre>
 *
 * <h3>实现要点</h3>
 * <ul>
 *   <li>用原始 {@code IBinder.transact(53, ...)} 调用, 不需要 AnwSDK 的 jar/Stub 类;</li>
 *   <li>本类只做<b>读取</b>, 不调用任何控制方法(播放/暂停/切歌);</li>
 *   <li>歌词行每 500ms 轮询一次, 变化时回调 —— 手机端已经做好了时间轴同步, 我们不需要 LRC。</li>
 * </ul>
 */
public final class AnwMusicSource {

    private static final String TAG = "AnwMusic";

    private static final String ACTION = "com.anwsdk.service.AnwPhoneLink";
    private static final String DESCRIPTOR = "com.anwsdk.service.IAnwPhoneLink";

    /** ANWBT_A2DPGetCurrentAttributes 的事务码(从固件 DEX 读出) */
    private static final int TX_A2DP_GET_CURRENT_ATTRIBUTES = 53;
    /** ANWBT_AudioGetPlayStatus */
    private static final int TX_AUDIO_GET_PLAY_STATUS = 54;
    /**
     * ANWBT_AVRCPSetPositionChangedInterval(int) -> int
     *
     * <p>事务号 148, 从 ROM 里的 AnwSdkService.apk 反编译得到(Proxy 里 const 148)。
     * 原厂蓝牙音乐启动时就会调它, 让蓝牙栈按间隔上报播放位置;
     * 我们一直没调, 所以 IBTMusicListener.onTrackProgress 从来没触发过。
     */
    private static final int TX_AVRCP_SET_POSITION_INTERVAL = 148;

    // ---- AVRCP 元素属性索引 ----
    public static final int ATTR_TITLE = 1;
    public static final int ATTR_ARTIST_TITLE = 2;
    public static final int ATTR_ALBUM = 3;
    public static final int ATTR_TRACK_NO = 4;
    public static final int ATTR_TRACK_TOTAL = 5;
    public static final int ATTR_GENRE = 6;
    public static final int ATTR_DURATION = 7;

    /** 歌词行轮询间隔: 500ms, 跟得上一般歌曲的换行速度 */
    private static final long LINE_INTERVAL_MS = 120L;
    /** 车机推送(拿到时间)之后这段时间内不再做周期读取 */
    private static final long PUSH_QUIET_MS = 3000L;
    private static volatile long sLastPushAt;
    /** 曲目信息轮询间隔: 3s, 这些字段变化慢 */
    private static final long META_INTERVAL_MS = 3000L;

    // ==================================================================
    //  数据快照
    // ==================================================================

    public static final class Song {
        /** 当前歌词行(手机推的 AVRCP Title) */
        public String line = "";
        /** 歌手(从 attr2 拆出来) */
        public String artist = "";
        /** 歌名(从 attr2 拆出来) */
        public String title = "";
        /** 专辑 */
        public String album = "";
        /** 时长(毫秒), -1 表示未知 */
        public long durationMs = -1L;
        /** 播放状态: 1=播放中 2=暂停 ... 取自 AudioGetPlayStatus */
        public int playStatus = -1;
        public long updatedAt;

        /** 是否已经拿到过任何有效内容 */
        public boolean hasData() {
            return line.length() > 0 || title.length() > 0 || artist.length() > 0;
        }

        /** 一行摘要 */
        public String summary() {
            StringBuilder sb = new StringBuilder();
            if (artist.length() > 0) {
                sb.append(artist);
            }
            if (title.length() > 0) {
                if (sb.length() > 0) {
                    sb.append(" - ");
                }
                sb.append(title);
            }
            return sb.toString();
        }

        public String durationText() {
            if (durationMs <= 0) {
                return "--:--";
            }
            long s = durationMs / 1000;
            return String.format("%d:%02d", s / 60, s % 60);
        }

        /**
         * 给监听器用的不可变快照。
         *
         * <p>原来直接把成员变量 {@code song} 的引用传给上层，上层可能稍后才读，
         * 此时字段已被下一轮轮询改写 —— “事件时刻的状态”和“读到的状态”不一致。
         */
        public Song copy() {
            Song s = new Song();
            s.line = line;
            s.artist = artist;
            s.title = title;
            s.album = album;
            s.durationMs = durationMs;
            s.playStatus = playStatus;
            s.updatedAt = updatedAt;
            return s;
        }

        public String playStatusText() {
            switch (playStatus) {
                case 1: return "播放中";
                case 2: return "暂停";
                case 3: return "停止";
                case -1: return "未知";
                default: return "状态" + playStatus;
            }
        }
    }

    public interface Listener {
        /** 数据有更新(主线程) */
        void onSong(Song song);

        /** 歌词行发生了变化(主线程) —— 用于滚动显示 */
        void onLineChanged(String newLine, Song song);

        /** 换歌了(歌手/歌名变化) —— 上层应清空歌词历史(主线程) */
        void onSongChanged(Song song);

        /** 蓝牙断开 / 停止播放 —— 上层应清空歌词并显示"未连接"(主线程) */
        void onIdle(String reason);

        /** 连接状态变化(主线程) */
        void onStatus(String status);
    }

    // ==================================================================

    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Song song = new Song();
    private final List<String> history = new ArrayList<String>();
    private Listener listener;

    /**
     * 保护歌词状态机。
     *
     * <p>{@code readLineOnce()} 有两个入口：主线程的 {@code pollLine}（120ms）
     * 与 Binder 线程的 {@code pollNow()}（收到 syncBtMusicInfo 时）。两者都会改写
     * {@code lastLine / emptySince / idle / song} 与 {@code lastAttrs}；
     * {@code readMeta()} 也会写 {@code song}。全部收进这一把锁，避免部分更新。
     */
    private final Object lineLock = new Object();

    private volatile IBinder binder;
    private volatile boolean connecting;
    private volatile boolean bound;
    private volatile boolean running;
    private String lastLine = "";
    /** 最近一次更新歌词行的时间(毫秒), 用于换歌时判断"这句是不是刚到的新歌歌词" */
    private long lastLineAt;
    private long lastSongChangeAt;
    /**
     * 空歌词的起始时刻(0 表示当前不是空状态)。
     *
     * <p>原来是"连续空读次数 × 名义间隔"，但轮询间隔 120ms、且 {@link #pollNow()}
     * 还会额外触发读取，导致注释里写的 45 秒实际只有 20~27 秒。改成墙钟时间后
     * 与轮询频率、推送次数彻底解耦。
     */
    private long emptySince;

    /** 空歌词持续多久判定为"长时间无内容"(兜底, 毫秒) */
    private static final long EMPTY_RESET_MS = 45000L;

    /**
     * 连接超时：超过这个时间还停在 connecting，就认为这次 bind 没成功，允许重试。
     * 实测 bindService → onServiceConnected 约 0.8 秒，这里留了约 10 倍余量。
     */
    private static final long CONNECT_TIMEOUT_MS = 8000L;

    /** 本轮 connecting 的起始时刻 */
    private long connectStartedAt;

    /** 当前是否处于空闲(已断开)状态, 避免重复清理 */
    private boolean idle;

    // 最近一次成功读到的各属性(用于诊断)
    private final String[] lastAttrs = new String[9];

    public AnwMusicSource(Context ctx) {
        this.ctx = ctx;
    }

    public void setListener(Listener l) {
        this.listener = l;
    }

    public Song song() {
        return song;
    }

    public List<String> history() {
        synchronized (history) {
            return new ArrayList<String>(history);
        }
    }

    public boolean isConnected() {
        return bound && binder != null && binder.isBinderAlive();
    }

    public String attr(int i) {
        return (i >= 0 && i < lastAttrs.length) ? lastAttrs[i] : null;
    }

    // ==================================================================
    //  连接
    // ==================================================================

    public void start() {
        running = true;
        main.post(new Runnable() {
            @Override
            public void run() {
                // ★ 必须用单调时钟: 车机系统时间会被重置/校准(实测跳到 2016 年),
                //   墙钟做差会变成负数, 所有超时判断都会失效。
                long now = SystemClock.elapsedRealtime();
                // 上次 bind 卡在 connecting 太久了 -> 判定失败, 允许重新绑定
                if (connecting && now - connectStartedAt > CONNECT_TIMEOUT_MS) {
                    XLog.w(TAG, "上次连接停在 connecting 超过 "
                            + (CONNECT_TIMEOUT_MS / 1000) + "s, 判定失败并重试");
                    connecting = false;
                }
                // ★ 状态判断放到主线程: stop() 的 unbind 也 post 到同一个 Handler,
                //   两个 Runnable 串行执行, 不会出现 "start 看到旧连接、紧接着被 stop 解绑"
                if (connecting || isConnected()) {
                    return;
                }
                connecting = true;
                connectStartedAt = now;
                try {
                    boolean ok = ctx.bindService(new Intent(ACTION), conn, Context.BIND_AUTO_CREATE);
                    XLog.i(TAG, "bindService(" + ACTION + ") = " + ok);
                    status(ok ? "正在连接 AnwSDK…" : "AnwSDK 绑定失败");
                    if (!ok) {
                        connecting = false;
                    }
                } catch (Throwable t) {
                    connecting = false;
                    XLog.e(TAG, "bindService 异常", t);
                    status("AnwSDK 绑定异常: " + t.getClass().getSimpleName());
                }
            }
        });
    }

    public void stop() {
        running = false;
        main.post(new Runnable() {
            @Override
            public void run() {
                main.removeCallbacks(pollLine);
                main.removeCallbacks(pollMeta);
                main.removeCallbacks(pollPlayStatus);
                try {
                    ctx.unbindService(conn);
                } catch (Throwable ignored) {
                }
                binder = null;
                bound = false;
                connecting = false;
                connectStartedAt = 0L;
                status("已断开");
            }
        });
    }

    private final ServiceConnection conn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            connecting = false;
            connectStartedAt = 0L;
            bound = true;
            binder = service;
            XLog.i(TAG, "★ AnwSDK 已连接: " + (name == null ? "?" : name.flattenToShortString()));
            try {
                XLog.i(TAG, "   descriptor = " + (service == null ? "null" : service.getInterfaceDescriptor()));
            } catch (Throwable ignored) {
            }
            status("已连接, 正在读取音乐信息");
            // ★ 打开位置上报: 原厂蓝牙音乐就是这么干的, 不开的话
            //   onTrackProgress 永远不来, 进度条只能靠本地计时猜。
            main.postDelayed(new Runnable() {
                @Override
                public void run() {
                    enablePositionReporting(1);
                }
            }, 800L);
            // 立刻读一次, 然后进入周期轮询
            main.post(pollLine);
            main.postDelayed(pollPlayStatus, 1000L);
            main.postDelayed(pollMeta, 300L);
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            bound = false;
            connecting = false;
            binder = null;
            XLog.w(TAG, "AnwSDK 断开");
            status("AnwSDK 断开");
            // 立即清空歌词并通知上层, 不再等 45 秒兜底
            performIdle("AnwSDK 连接断开");
        }
    };

    // ==================================================================
    //  轮询
    // ==================================================================

    private final Runnable pollLine = new Runnable() {
        @Override
        public void run() {
            if (!running) {
                return;
            }
            // 车机推送正常时, 换词已经由推送即时触发, 周期轮询纯属重复读
            if (SystemClock.elapsedRealtime() - sLastPushAt < PUSH_QUIET_MS) {
                main.postDelayed(this, LINE_INTERVAL_MS);
                return;
            }
            synchronized (lineLock) {
                try {
                    readLineOnce();
                } catch (Throwable t) {
                    XLog.w(TAG, "读歌词行异常: " + t);
                }
            }
            main.postDelayed(this, LINE_INTERVAL_MS);
        }
    };

    /**
     * 立刻读一次歌词行(不等轮询周期)。
     *
     * <p>v8 起本方法<b>同步执行</b>, 且可能运行在 Binder 回调线程上 ——
     * 收到 {@code syncBtMusicInfo} 时立刻把这行读回来, 只把"更新界面"留给主线程,
     * 省掉一次主线程排队(几十毫秒)。
     */
    /**
     * 标记"刚收到车机推送"。
     *
     * <p>车机每次换词都会主动推送(syncBtMusicInfo), 而推送会立刻触发一次
     * {@link #pollNow()}; 那么 120ms 的周期轮询在推送正常时就纯属重复劳动。
     * 记录推送时刻后, 轮询在 {@link #PUSH_QUIET_MS} 内直接跳过, 推送停了三秒
     * 以上再自动恢复, 不需要额外的开关。
     */
    public static void notePush() {
        sLastPushAt = SystemClock.elapsedRealtime();
    }

    /**
     * 请求车机按 intervalSec 秒上报播放位置。
     *
     * @return 车机返回的状态码; -1 表示调用失败
     */
    public int enablePositionReporting(int intervalSec) {
        IBinder b = binder;
        if (b == null) {
            XLog.w(TAG, "AVRCP 位置上报: binder 为空");
            return -1;
        }
        XLog.i(TAG, "AVRCP 位置上报: binder 存活=" + b.isBinderAlive());
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeInt(intervalSec);
            if (!b.transact(TX_AVRCP_SET_POSITION_INTERVAL, data, reply, 0)) {
                XLog.w(TAG, "AVRCP 位置上报: transact 返回 false");
                return -1;
            }
            reply.readException();
            int ret = reply.readInt();
            XLog.i(TAG, "AVRCP 位置上报间隔 " + intervalSec + "s -> 事务成功, 返回 " + ret
                    + " (返回 0 才算生效; 非 0 只是调用到达, 不代表回调会来)");
            return ret;
        } catch (Throwable t) {
            XLog.w(TAG, "AVRCP 位置上报调用失败: " + t);
            return -1;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    public void pollNow() {
        if (!running || binder == null) {
            return;
        }
        synchronized (lineLock) {
            try {
                readLineOnce();
            } catch (Throwable t) {
                XLog.w(TAG, "pollNow 异常: " + t);
            }
        }
    }

    /** 读一次当前歌词行, 并处理"空 -> 断开"的状态 */
    private void readLineOnce() {
        String line = readAttr(ATTR_TITLE);
        if (line != null) {
            line = line.trim();
        }
        final boolean empty = (line == null || line.length() == 0
                || "Unavailable".equalsIgnoreCase(line));

        if (empty) {
            // 不能用"没歌词"快速判定断开: 前奏/间奏可能十几秒没有新词(此时手机
            // 保持上一句, 不会变空), 暂停时个别手机也会清空 Title。
            // 真正的断开由 ProbeService 每秒查询 isConnected() 判断;
            // 这里只保留一个很长的兜底(45 秒), 以防连接状态查询也失灵。
            long now = SystemClock.elapsedRealtime();
            if (emptySince == 0L) {
                emptySince = now;
            }
            if (!idle && now - emptySince >= EMPTY_RESET_MS) {
                performIdle("长时间无播放内容");
            }
            return;
        }

        // 有内容: 恢复正常
        applyLine(line);
    }

    /**
     * 把一行有效歌词送进状态机(调用方需持有 lineLock)。
     *
     * <p>从 {@link #readLineOnce()} 里抽出来, 让"轮询读到的"和"车机推送来的"
     * 走完全相同的代码路径 —— 历史、去重、快照、回调一个都不少。
     */
    private void applyLine(String line) {
        if (line == null) {
            return;
        }
        line = line.trim();
        if (line.length() == 0) {
            return;
        }

        emptySince = 0L;
        if (idle) {
            idle = false;
            XLog.i(TAG, "★ 恢复播放");
        }

        if (!line.equals(lastLine)) {
            lastLine = line;
            lastLineAt = SystemClock.elapsedRealtime();
            song.line = line;
            song.updatedAt = System.currentTimeMillis();
            pushHistory(line);
            final String fLine = line;
            final Song snap = song.copy();       // 快照: 接收方读到的是这一刻的状态
            main.post(new Runnable() {
                @Override
                public void run() {
                    Listener l = listener;
                    if (l != null) {
                        l.onLineChanged(fLine, snap);
                        l.onSong(snap);
                    }
                }
            });
        }
    }

    /**
     * 车机推送的歌词直接上屏, 省掉一次 Binder 读取。
     *
     * @return true 表示这行文本被采纳(或与当前句相同); false 表示内容不可用,
     *         调用方应退回 {@link #pollNow()} 读取
     */
    public boolean acceptPushLine(String line) {
        if (line == null) {
            return false;
        }
        String t = line.trim();
        if (t.length() == 0 || "Unavailable".equalsIgnoreCase(t)
                || "Not Provided".equalsIgnoreCase(t)) {
            return false;
        }
        synchronized (lineLock) {
            applyLine(t);
        }
        return true;
    }

    /**
     * 用车机推送的元数据判定换歌, 不必等 3 秒一次的 pollMeta。
     *
     * @param artistTitle 车机推送的 artist 字段, 实测是 "歌手-歌名" 合并串
     * @param album       车机推送的专辑名, 可能为空
     */
    public void acceptPushMeta(String artistTitle, String album) {
        synchronized (lineLock) {
            if (album != null) {
                String al = album.trim();
                if (al.length() > 0 && !al.equalsIgnoreCase("Unavailable")
                        && !al.equalsIgnoreCase("Not Provided")
                        && !al.equals(song.album)) {
                    song.album = al;
                }
            }
            if (artistTitle != null && artistTitle.trim().length() > 0) {
                applyArtistTitle(artistTitle.trim());
            }
        }
    }

    /**
     * 播放中每秒调一次 AudioGetPlayStatus。
     *
     * <p>原厂 BluetoothMusic 的做法: 每 1000ms 调一次
     * ANWBT_AudioGetPlayStatus(), 底层才会发 A2DP_PLAYBACKPOS 广播;
     * 不调的话位置大约 5 秒才来一次。暂停时停掉。
     */
    private final Runnable pollPlayStatus = new Runnable() {
        @Override
        public void run() {
            if (!running) {
                return;
            }
            try {
                if (ProbeService.isPlaying()) {
                    readPlayStatus();
                }
            } catch (Throwable t) {
                XLog.v(TAG, "1s 播放状态轮询异常: " + t);
            }
            main.postDelayed(this, 1000L);
        }
    };

    private final Runnable pollMeta = new Runnable() {
        @Override
        public void run() {
            if (!running) {
                return;
            }
            synchronized (lineLock) {
                try {
                    readMeta();
                } catch (Throwable t) {
                    XLog.w(TAG, "读曲目信息异常: " + t);
                }
                final Song snap = song.copy();
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        Listener l = listener;
                        if (l != null) {
                            l.onSong(snap);
                        }
                    }
                });
            }
            main.postDelayed(this, META_INTERVAL_MS);
        }
    };

    /** 读 2/3/7 + 播放状态 */
    /**
     * 解析 "歌手-歌名" 并做换歌判定。轮询和车机推送共用这一段,
     * 保证两条数据源的判定规则完全一致。
     */
    private void applyArtistTitle(String at) {
        String oldTitle = song.title;
        String oldArtist = song.artist;
        if (at != null && at.length() > 0) {
            at = at.trim();
            // ★ 用最后一个 " - " 切分, 而不是第一个 '-'。
            //   歌手名里本身可能带连字符("HOYO-MiX - 歌名"), 按第一个切会把
            //   歌手截成 "HOYO"、歌名变成 "MiX - 歌名", 词库自然搜不到。
            int dash = at.lastIndexOf(" - ");
            if (dash <= 0) {
                dash = at.indexOf('-');
            }
            if (dash > 0 && dash < at.length() - 1) {
                // 完整格式 "歌手 - 歌名"
                song.artist = at.substring(0, dash).trim();
                song.title = at.substring(dash + 1).trim();
            } else {
                // ★ v6 修复: 手机切歌瞬间会先推半截元数据(只有歌手, 没有 " - "),
                //   实测 "何玉" -> "何玉 - 大东北我的家乡" 会让 v5 误判两次换歌,
                //   把刚推来的歌词连清两次(界面一闪一闪)。
                //   这里对不完整的数据**不改 title**, 仅在本机还没标题时兜底。
                if (song.title.length() == 0) {
                    song.title = at;
                }
            }
        }

        // 换歌检测。
        //
        // v6 修复了两类误判:
        //   1) 手机先推半截元数据(只有歌手) —— 已在上面挡住, 不改 title;
        //   2) 同一首歌在 3~6 秒内被连推两次完整信息 —— 用 3 秒防抖挡住。
        // 真正的换歌间隔远大于 3 秒, 所以防抖不会漏掉正常切歌。
        // v10: 启动时第一次拿到元数据(oldTitle 为空)不算换歌 ——
        // 否则刚显示的歌词会被清掉再重画一次, 界面上闪一下。
        final boolean hadTitle = oldTitle.length() > 0;
        final boolean candidate = hadTitle
                && (!oldTitle.equals(song.title) || !oldArtist.equals(song.artist))
                && song.title.length() > 0;
        final long now = SystemClock.elapsedRealtime();
        final boolean songChanged = candidate && (now - lastSongChangeAt > 3000L);
        if (!songChanged) {
            return;
        }
        lastSongChangeAt = now;
        // v11: 新歌的歌词经常比元数据早到半秒左右。若直接清空,
        //      刚显示的那句会被清掉再重画(日志里同句出现两次)。
        //      这里保留 2 秒内到达的那一句, 其余照常清掉。
        final boolean keepRecent = lastLine.length() > 0
                && (now - lastLineAt) <= 2000L;
        synchronized (history) {
            history.clear();
            if (keepRecent) {
                history.add(lastLine);
                song.line = lastLine;
                XLog.v(TAG, "换歌: 保留刚到达的歌词 -> " + lastLine);
            } else {
                lastLine = "";
                song.line = "";
            }
        }
        XLog.i(TAG, "★ 换歌: " + song.summary());
        final Song snap = song.copy();
        main.post(new Runnable() {
            @Override
            public void run() {
                Listener l = listener;
                if (l != null) {
                    l.onSongChanged(snap);
                }
            }
        });
    }

    private void readMeta() {
        applyArtistTitle(readAttr(ATTR_ARTIST_TITLE));
        String album = readAttr(ATTR_ALBUM);
        if (album != null && !"Unavailable".equalsIgnoreCase(album)) {
            song.album = album.trim();
        }
        String dur = readAttr(ATTR_DURATION);
        if (dur != null) {
            try {
                long v = Long.parseLong(dur.trim());
                if (v > 0) {
                    song.durationMs = v;
                }
            } catch (Throwable ignored) {
            }
        }
        int ps = readPlayStatus();
        if (ps > 0) {
            song.playStatus = ps;
        }
        song.updatedAt = System.currentTimeMillis();

    }

    /**
     * 统一的"无内容 / 连接断开"清理，幂等。
     *
     * <p>两个入口：45 秒兜底（{@link #readLineOnce()}）与 AnwSDK 断连回调。
     * {@code idle} 既是状态也是幂等闸门，断连与兜底不会重复通知上层。
     */
    private void performIdle(String reason) {
        synchronized (lineLock) {
            if (idle) {
                return;
            }
            idle = true;
            lastLine = "";
            emptySince = 0L;
            song.line = "";
            synchronized (history) {
                history.clear();
            }
        }
        XLog.i(TAG, "★ 进入空闲: " + reason);
        final String fReason = reason;
        main.post(new Runnable() {
            @Override
            public void run() {
                Listener l = listener;
                if (l != null) {
                    l.onIdle(fReason);
                }
            }
        });
    }

    private void pushHistory(String line) {
        synchronized (history) {
            if (!history.isEmpty() && history.get(history.size() - 1).equals(line)) {
                return;
            }
            history.add(line);
            while (history.size() > 30) {
                history.remove(0);
            }
        }
    }

    // ==================================================================
    //  原始 Binder 事务
    // ==================================================================

    /** 读一路 AVRCP 元素属性(attr 索引 1~7) */
    private String readAttr(int index) {
        IBinder b = binder;
        if (b == null) {
            return null;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeInt(index);
            if (!b.transact(TX_A2DP_GET_CURRENT_ATTRIBUTES, data, reply, 0)) {
                return null;
            }
            reply.readException();
            String v = reply.readString();
            if (index >= 0 && index < lastAttrs.length) {
                lastAttrs[index] = v;
            }
            return v;
        } catch (SecurityException se) {
            XLog.w(TAG, "attr(" + index + ") 权限被拒");
            return null;
        } catch (RemoteException re) {
            XLog.w(TAG, "attr(" + index + ") RemoteException: " + re.getMessage());
            return null;
        } catch (Throwable t) {
            XLog.w(TAG, "attr(" + index + ") 异常: " + t.getClass().getSimpleName() + ": " + t.getMessage());
            return null;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    /** 播放状态: 1=播放 2=暂停 3=停止(实测 1 对应播放中) */
    private int readPlayStatus() {
        IBinder b = binder;
        if (b == null) {
            return -1;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            if (!b.transact(TX_AUDIO_GET_PLAY_STATUS, data, reply, 0)) {
                return -1;
            }
            reply.readException();
            return reply.readInt();
        } catch (Throwable t) {
            return -1;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    // ==================================================================

    private void status(final String s) {
        XLog.i(TAG, "[status] " + s);
        main.post(new Runnable() {
            @Override
            public void run() {
                Listener l = listener;
                if (l != null) {
                    l.onStatus(s);
                }
            }
        });
    }
}
