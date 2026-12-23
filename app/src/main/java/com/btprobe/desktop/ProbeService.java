package com.btprobe.desktop;

import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.IntentFilter;
import android.content.Context;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.Gravity;

/**
 * 前台常驻 Service。
 *
 * <p>职责:
 * <ol>
 *   <li>前台通知, 防止被车机系统随手杀掉(Android 4.4 上唯一靠谱的保活手段)</li>
 *   <li>持有 {@link SdkBridge}, 绑定自带「蓝牙音乐」服务并接收厂商回调</li>
 *   <li>轮询兜底: 回调通道没数据时, 每秒主动读一次只读接口</li>
 * </ol>
 *
 * <p><b>只读</b>: 本服务不会调用任何控制方法(play/pause/next/prev/…)。
 */
public class ProbeService extends Service {

    private static final String TAG = "ProbeService";

    // ---- 外部控制 ----
    public static final String ACTION_START = "com.btprobe.desktop.action.START";
    public static final String ACTION_STOP = "com.btprobe.desktop.action.STOP";
    public static final String ACTION_SELF_TEST = "com.btprobe.desktop.action.SELF_TEST";
    public static final String ACTION_STATUS = "com.btprobe.desktop.event.STATUS";
    /** 设置界面改了字号/宽度/透明度 -> 让悬浮窗立刻应用 */
    public static final String ACTION_APPLY_DISPLAY = "com.btprobe.desktop.action.APPLY_DISPLAY";
    /** 发往桌面 App 的歌词推送 */
    public static final String ACTION_LYRIC_TO_DESKTOP = "com.btprobe.desktop.event.LYRIC";
    /** 桌面发来的悬浮窗开关指令 */
    /** 桌面 App 的包名 */
    public static final String DESKTOP_PKG = "com.btprobe.desktop";

    private static final int NOTIFY_ID = 0x1972;
    private static final long WAKE_LOCK_TIMEOUT_MS = 60L * 60L * 1000L;

    private static volatile boolean sRunning;
    private static volatile int sPollCount;
    private static volatile long sLastDataAt;

    // ---- 静态快照: 供界面跨组件读取当前歌词 ----
    /** 服务实例(同进程内给桌面直接调用, 用完在 onDestroy 置空) */
    private static volatile ProbeService sInstance;

    /** 最近一次播放状态(1=播放 2=暂停 3=停止) */
    /** 原厂蓝牙音乐自己用的两个广播 */
    private static final String ACTION_A2DP_PLAYSTATUS =
            "android.bluetooth.anw.action.A2DP_PLAYSTATUS";
    private static final String ACTION_A2DP_STREAMSTATUS =
            "android.bluetooth.anw.action.A2DP_STREAMSTATUS";

    private BroadcastReceiver a2dpReceiver;
    private int lastA2dpStreamStatus = -1;
    /** 上一次广播的 extras 快照, 用来去重 */
    private String lastA2dpSig = "";
    /** 上一次记录下来的 PlayStatus / StreamStatus —— 只有数值变了才写日志 */
    private int lastPlayStatusLogged = -1;
    private int lastStreamStatusLogged = -1;
    /** 位置日志节流: 每 30 秒或跳变超过 5 秒时才记一条 */
    private long lastPosLogAt;
    private long lastPosLogged = -1L;
    private long lastPosAnyAt;
    private long lastA2dpLogAt;
    /** 把版本号写进日志 —— 否则光看日志分不清装的是哪一版 */
    private void logVersionOnce() {
        try {
            android.content.pm.PackageInfo pi = getPackageManager()
                    .getPackageInfo(getPackageName(), 0);
            XLog.i(TAG, "版本 " + pi.versionName + " (code " + pi.versionCode + ")");
        } catch (Throwable t) {
            XLog.w(TAG, "读版本号失败: " + t);
        }
    }

    /** 最近一次收到 A2DP 广播的时刻 */
    private volatile long lastA2dpAt;
    /** 是否已经收到过有效的 PlayStatus(收到后 StreamStatus 不再参与判定) */
    private boolean a2dpSawPlayStatus;
    /** 进度锚点: 锚点位置与锚点时刻 */
    private static volatile long sAnchorPosMs = -1L;
    private static volatile long sAnchorAt;
    /** 本曲是否已经用第一句歌词校准过锚点 */
    private static volatile boolean sAnchorCalibrated;

    private static volatile int sPlayStatus = -1;
    /** 车机报告的播放状态: 1=播放 0=暂停 -1=未知(不用它驱动按钮) */
    private static volatile int sCarPlaying = -1;
    /** 车机报告的位置/总时长(毫秒); -1 表示无效 */
    private static volatile long sPositionMs = -1L;
    private static volatile long sDurationMs = -1L;

    /** 在线完整歌词给出的"下一句/下下句"预告 */
    private static volatile String sNext1 = "";
    private static volatile String sNext2 = "";
    /** 是否已经拿到完整词库(界面用来显示"词库已同步") */
    private static volatile boolean sLrcSynced;

    /**
     * 界面认为的播放状态 —— 由我们自己的按钮翻转维护。
     *
     * <p>为什么不直接信 SDK: 实测车机返回的 playStatus 在暂停后**仍然是 1**,
     * 于是"播放/暂停"按钮永远判定为"正在播放", 每次都发 pause()。
     * 现在改成: 按一次翻一次, 只有"确实来了新歌词行"才强制认为在播放。
     */
    private static volatile boolean sUiPlaying;

    private static volatile String sCurrentLine = "";
    private static volatile String sSongInfo = "";
    private static final java.util.List<String> sLineHistory =
            new java.util.ArrayList<String>();
    private static volatile boolean sAnwConnected;

    public static String currentLine() {
        return sCurrentLine;
    }

    public static String songInfo() {
        return sSongInfo;
    }

    public static java.util.List<String> lineHistory() {
        synchronized (sLineHistory) {
            return new java.util.ArrayList<String>(sLineHistory);
        }
    }

    public static boolean isAnwConnected() {
        return sAnwConnected;
    }

    public static boolean isRunning() {
        return sRunning;
    }

    public static int pollCount() {
        return sPollCount;
    }

    public static long lastDataAt() {
        return sLastDataAt;
    }

    private SdkBridge bridge;
    private AnwMusicSource anwMusic;
    private WindowManager wm;
    private OverlayPanel panel;
    private LrcManager lrc;
    /** 上一次抓词库用的 "歌手|歌名" 与尝试次数, 给 ensureLrc 去重/限次用 */
    private String lrcRequestKey = "";
    private int lrcAttempts;
    /** 当前歌曲身份(歌手|歌名), 用于"一换歌就清预告", 不依赖 3 秒防抖 */
    private volatile String currentSongKey = "";
    /** 本曲是否已经有句子匹配成功过(用来判断"还没开唱") */
    private boolean firstMatchDone;

    // 每首歌的匹配质量统计: 命中率太低说明词库和蓝牙歌词不是同一个版本
    private String lrcStatKey = "";
    private int lrcStatLines;
    private int lrcStatHits;
    private int lrcMissStreak;
    private boolean lrcStatOff;
    /** 本曲已经换过几次候选(低命中率重试), 上限 2 */
    private int lrcRetry;
    private boolean panelLocked;
    private PowerManager.WakeLock wakeLock;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean foreground;
    private String lastNotifyText = "";
    /** 上一次检测到的蓝牙连接状态; -1 表示还没检测过 */
    private int lastBtConnected = -1;

    /** 供界面读取歌词数据源 */
    public AnwMusicSource anwMusic() {
        return anwMusic;
    }

    private final Runnable pollTask = new Runnable() {
        @Override
        public void run() {
            if (!sRunning) {
                return;
            }
            try {
                pollOnce();
            } catch (Throwable t) {
                XLog.w(TAG, "轮询异常: " + t);
            }
            long interval = Config.POLL_INTERVAL_MS;
            // 回调通道在正常出货时, 把轮询频率降下来, 少打扰车机
            SdkBridge.State st = bridge == null ? null : bridge.state();
            if (st != null && st.callbackCount > 0
                    && android.os.SystemClock.elapsedRealtime() - st.lastCallbackAt
                < Config.CALLBACK_SILENCE_MS) {
                interval = Config.POLL_INTERVAL_MS * 3;
            }
            handler.postDelayed(this, interval);
        }
    };

    // ------------------------------------------------------------------

    @Override
    public void onCreate() {
        logVersionOnce();
        super.onCreate();
        XLog.i(TAG, "onCreate");
        sInstance = this;
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        lrc = new LrcManager(this);
        registerA2dpReceiver();

        startForegroundCompat();
        acquireWakeLock();

        bridge = new SdkBridge(this);
        bridge.setCallback(new SdkBridge.Callback() {
            @Override
            public void onState(SdkBridge.State s) {
                sLastDataAt = System.currentTimeMillis();
                notifyStatus();
            }

            @Override
            public void onVendorCallback(String method, String detail) {
                sLastDataAt = System.currentTimeMillis();
                XLog.v("VendorCallback", method + "  <<  " + detail);
                // 补读由 pushFastPath(在 Binder 线程)负责, 这里不再重复, 避免一次推送读两遍
                notifyStatus();
            }
        });
        // v8 快车道: 收到 syncBtMusicInfo 就在 Binder 线程立刻补读歌词
        bridge.pushFastPath = new Runnable() {
            // 车机推送到达: 标记一下, 周期轮询会自动让位
            @Override
            public void run() {
                AnwMusicSource.notePush();
                AnwMusicSource src = anwMusic;
                if (src == null) {
                    return;
                }
                SdkBridge b = bridge;
                if (b != null) {
                    // ① 推送的歌手/专辑先判换歌: 不必等 3 秒一次轮询, 词库请求立刻发出
                    src.acceptPushMeta(b.pushArtist, b.pushAlbum);
                    // ② 推送本身就带着这一句, 直接上屏, 省掉一次 Binder 读取
                    if (src.acceptPushLine(b.pushName)) {
                        return;
                    }
                }
                // 推送内容不可用(静音/占位符)时退回读取
                src.pollNow();
            }
        };
        bridge.connect();

        // v3: 同时直连 AnwSDK —— 那才是真正的最底层数据源(自带 App 也走它),
        // 绕过 BTMusicManager 那层缓存, 有可能直接拿到当前曲目属性。
        anwMusic = new AnwMusicSource(this);
        anwMusic.setListener(new AnwMusicSource.Listener() {
            @Override
            public void onSong(AnwMusicSource.Song s) {
                if (s != null && s.durationMs > 0L) {
                    sDurationMs = s.durationMs;     // 进度条只认这个总时长
                }
                sSongInfo = s.summary() + "  " + s.durationText();
                sAnwConnected = true;
                sLastDataAt = System.currentTimeMillis();
                // ★ 播放状态必须在这里更新: 元数据每 3 秒轮询一次都会回调 onSong,
                //   而 onLineChanged 只在"换词"时才触发 —— 暂停后没有新词,
                //   状态就会永远停在"播放中", 播控按钮于是每次都发 pause()。
                if (sPlayStatus != s.playStatus) {
                    XLog.i(TAG, "SDK 播放状态变化: " + sPlayStatus + " -> " + s.playStatus);
                }
                sPlayStatus = s.playStatus;
                // 冷启动(升级/开机/服务重启)时不会收到 onSongChanged, 靠这里把词库补上;
                // 顺带做一次身份判定, 换歌后即使没有新歌词也能清掉旧预告
                sameSong(s);
                ensureLrc(s);
                notifyStatus();
            }

            @Override
            public void onLineChanged(String newLine, AnwMusicSource.Song s) {
                // ★ 入口就把占位符/制作信息挡掉, 不再依赖"词库是否已就绪"。
                //   日志里《桥边姑娘》联网超时那段时间 作词/作曲/编曲 全部漏上屏,
                //   就是因为过滤只写在 updateNextLines 里(那条路径要求词库已加载)。
                String entry = newLine == null ? "" : newLine.trim();
                if (entry.length() == 0 || isPlaceholderTitle(entry)
                        || isWrappedAd(entry)
                        || LrcManager.isNonLyric(entry)) {
                    XLog.v(TAG, "入口过滤: " + newLine);
                    return;
                }
                XLog.i(TAG, "歌词行 -> " + newLine);
                sLastDataAt = System.currentTimeMillis();

                // ★ v1.1 关键修复:
                //   原来这几行状态更新被错误地缩进在 if (panel != null) 里面,
                //   等于"只有悬浮窗存在时才更新 sCurrentLine" ——
                //   于是关掉悬浮窗后桌面左栏就再也不动了(日志里歌词仍在滚)。
                //   状态更新必须无条件执行, 悬浮窗只是其中一个消费者。
                sCurrentLine = newLine;
                sPlayStatus = s.playStatus;
                // 有新歌词滚出来 -> 必然在播放(用于纠正方向盘暂停后的状态)
                sUiPlaying = true;
                sSongInfo = s.summary() + "  " + s.durationText();
                synchronized (sLineHistory) {
                    if (sLineHistory.isEmpty()
                            || !sLineHistory.get(sLineHistory.size() - 1).equals(newLine)) {
                        sLineHistory.add(newLine);
                        while (sLineHistory.size() > 50) {
                            sLineHistory.remove(0);
                        }
                    }
                }
                // ★ v5.1 修复: v3.0 删悬浮窗时把这段投递也删了, 恢复窗口时忘了补回,
                //   结果悬浮窗能显示、能调参数, 就是永远不显示歌词。
                if (panel != null) {
                    panel.onLyricLine(newLine, s);
                }
                // 用蓝牙当前句在完整词库里定位, 取下面的两句做预告
                updateNextLines(newLine, s);
                notifyStatus();
            }

            @Override
            public void onSongChanged(AnwMusicSource.Song s) {
                sSongInfo = s.summary() + "  " + s.durationText();
                // 切歌: 去网上要一份完整歌词(异步, 失败就退回纯蓝牙模式)
                clearNextLines();
                currentSongKey = "";     // 让 updateNextLines 重新识别身份
                lrcRequestKey = "";      // 换歌: 允许对新歌重新抓
                lrcAttempts = 0;
                // 新歌: 归零重新计时。进度只跟时长和开始时刻有关, 与歌词完全解耦
                sAnchorPosMs = 0L;
                sAnchorAt = SystemClock.elapsedRealtime();
                sAnchorCalibrated = true;
                if (s.durationMs > 0L) {
                    sDurationMs = s.durationMs;
                }
                sDurationMs = s.durationMs;
                ensureLrc(s);
                synchronized (sLineHistory) {
                    sLineHistory.clear();
                }
                if (s.line != null && s.line.length() > 0) {
                    // v11.1: 换歌瞬间手机常常"歌词先到、元数据后到", 这一句其实
                    // 属于新歌。v11 在数据层保住了它, 但这里又调 clearLyrics 擦掉了,
                    // 结果反而闪一下空白。现在把它直接喂给面板。
                    sCurrentLine = s.line;
                    sLineHistory.add(s.line);
                    if (panel != null) {
                        panel.onLyricLine(s.line, s);
                    }
                    XLog.i(TAG, "换歌: 保留新歌刚到达的歌词");
                } else {
                    sCurrentLine = "";
                    if (panel != null) {
                        panel.clearLyrics();
                    }
                    XLog.i(TAG, "已清空歌词 (换歌)");
                }
                notifyStatus();
            }

            @Override
            public void onIdle(String reason) {
                // 蓝牙断开 / 停止播放: 清空歌词并标记未连接
                sCurrentLine = "";
                sSongInfo = "";
                sAnwConnected = false;
                synchronized (sLineHistory) {
                    sLineHistory.clear();
                }
                if (panel != null) {
                    panel.setIdle(reason);
                }
                XLog.i(TAG, "空闲: " + reason);
                notifyStatus();
            }

            @Override
            public void onStatus(String status) {
                XLog.i(TAG, "AnwSDK: " + status);
                notifyStatus();
            }
        });
        anwMusic.start();

        sRunning = true;
        handler.postDelayed(pollTask, Config.POLL_INTERVAL_MS);


        if (Config.SELF_TEST_ON_START) {
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    XLog.i(TAG, "启动自检: 逐个调用只读接口");
                    bridge.selfTest(null);
                }
            }, 1500);
        }

        notifyStatus();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        XLog.i(TAG, "onStartCommand action=" + action);

        if (ACTION_STOP.equals(action)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_APPLY_DISPLAY.equals(action)) {
        } else if (ACTION_SELF_TEST.equals(action)) {
            if (bridge != null) {
                bridge.selfTest(null);
            }
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        XLog.i(TAG, "onDestroy");
        sInstance = null;
        try {
            handler.removeCallbacksAndMessages(null);
            if (anwMusic != null) {
                anwMusic.stop();
            }
            if (bridge != null) {
                bridge.disconnect();
            }
            hideOverlay();
            if (foreground) {
                stopForeground(true);
                foreground = false;
            }
            releaseWakeLock();
            unregisterA2dpReceiver();
            // ★ 线程池必须显式关闭: 内联初始化的 ExecutorService 不会随 Service 销毁,
            //   Service 每次重建都会多留一个线程, 长期运行会越积越多。
            if (pollExec != null) {
                pollExec.shutdownNow();
            }
            if (lrc != null) {
                lrc.close();
            }
        } catch (Throwable t) {
            XLog.w(TAG, "onDestroy 异常: " + t);
        }
        sRunning = false;
        notifyStatus();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ------------------------------------------------------------------
    //  轮询兜底
    // ------------------------------------------------------------------

    /** 后台轮询线程: Binder IPC 不能压在主线程上, 否则掉帧甚至 ANR */
    private final java.util.concurrent.ExecutorService pollExec =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    private void pollOnce() {
        sPollCount++;
        if (bridge == null) {
            return;
        }
        SdkBridge.State st = bridge.state();
        if (st == null || !st.managerReady) {
            return;
        }

        final boolean wantInfo = (sPollCount % 30 == 0);
        final SdkBridge b = bridge;

        // ★ 两次同步 Binder 调用(readConnectedQuiet / getBtMusicInfo)全部放到
        //   后台线程执行, 主线程只负责接收结果更新状态。
        try {
            pollExec.execute(new Runnable() {
                @Override
                public void run() {
                    boolean connected = false;
                    int playing = -1;
                    long pos = -1L;
                    try {
                        connected = b.readConnectedQuiet();
                        playing = b.readPlayingQuiet();
                        pos = b.readPositionQuiet();
                        // ★ 停用 30 秒一次的 getBtMusicInfo: 实车日志里每次都是
                        //   "-> null", 纯属无效 IPC, 还会跟动画帧抢主线程。
                        //   连接建立时 SdkBridge 自己已经读过一次。
                    } catch (Throwable t) {
                        XLog.w(TAG, "轮询异常: " + t);
                    }
                    final boolean fc = connected;
                    final int fp = playing;
                    final long fpos = pos;
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            onPollResult(fc, wantInfo, fp, fpos);
                        }
                    });
                }
            });
        } catch (Throwable t) {
            XLog.w(TAG, "轮询调度失败: " + t);
        }
    }

    /**
     * 原厂 A2DP 状态广播。
     *
     * <p>反编译原厂 BluetoothMusic 能看到它的日志:
     * {@code A2DP_PLAYSTATUS -- nPlayStatus = } / {@code A2DP_STREAMSTATUS -- nPlayStatus = }，
     * 也就是它靠这两个广播更新播放按钮。我们一并监听:
     * 广播只用来"立刻知道状态变了", 值本身只做记录 ——
     * 真正可信的判定仍然走管理器上的 isCurrentA2DPPlaying()。
     */
    private void registerA2dpReceiver() {
        if (a2dpReceiver != null) {
            return;
        }
        a2dpReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                try {
                    long now = SystemClock.elapsedRealtime();
                    lastA2dpAt = now;
                    String act = intent.getAction();
                    // 进度广播每秒来好几次(位置一直在变), 不能逐条写日志 ——
                    // 之前 4 分钟就刷出 200 KB, 一趟长途能到几 MB。位置解析留在
                    // applyPositionExtras 里, 日志只在"跳变或每 30 秒"时写一条。
                    if (act != null && act.endsWith("A2DP_PLAYBACKPOS")) {
                        applyPositionExtras(intent);
                        return;
                    }
                    int ps = intent.getIntExtra("PlayStatus", -1);
                    int ss = intent.getIntExtra("StreamStatus", -1);
                    // 状态广播每秒两种交替出现: 只有数值真的变化才写一行
                    if (ps >= 0) {
                        if (ps != lastPlayStatusLogged) {
                            lastPlayStatusLogged = ps;
                            XLog.i(TAG, "A2DP 广播 " + act + " " + dumpExtras(intent));
                        }
                        a2dpSawPlayStatus = true;
                        applyPlaying(ps == 1, "PlayStatus=" + ps);
                    } else if (ss >= 0) {
                        if (ss != lastStreamStatusLogged) {
                            lastStreamStatusLogged = ss;
                            XLog.i(TAG, "A2DP 广播 " + act + " " + dumpExtras(intent));
                        }
                        if (!a2dpSawPlayStatus) {
                            applyPlaying(ss == 1, "StreamStatus=" + ss);
                        }
                    }
                } catch (Throwable t) {
                    XLog.w(TAG, "A2DP 广播处理异常: " + t);
                }
            }
        };
        try {
            IntentFilter f = new IntentFilter();
            f.addAction(ACTION_A2DP_PLAYSTATUS);
            f.addAction(ACTION_A2DP_STREAMSTATUS);
            // ★ 原厂蓝牙音乐监听的进度广播(从 BluetoothMusicServcie$BTBroadcastReceiver
            //   反编译出来的): extra 是 "Position", 类型 String。之前我们监听的
            //   A2DP_CURRENT_MUSIC_POSITION_CHANGE 根本不在系统的广播清单里。
            f.addAction("android.bluetooth.anw.action.A2DP_PLAYBACKPOS");
            registerReceiver(a2dpReceiver, f);
            XLog.i(TAG, "已监听原厂 A2DP 状态广播");
        } catch (Throwable t) {
            XLog.w(TAG, "注册 A2DP 广播失败: " + t);
            a2dpReceiver = null;
        }
    }

    /** 统一应用播放状态: 只在真的变化时打日志/通知 */
    private void applyPlaying(boolean playing, String why) {
        int want = playing ? 1 : 0;
        if (sCarPlaying == want && sUiPlaying == playing) {
            return;
        }
        sCarPlaying = want;
        sUiPlaying = playing;
        XLog.i(TAG, "车机播放状态 -> " + (playing ? "播放中" : "已暂停") + "  (" + why + ")");
        notifyStatus();
        // ★ 播放状态广播说明 A2DP 已经连上。之前是在 binder 连接后 800ms 就调
        //   "开启位置上报", 那时手机可能还没连, 返回 1 也没生效。这里补一次,
        //   并每 15 秒重试(直到 onTrackProgress 真的来了为止)。
        if (playing) {
            enablePositionReportingSoon();
        }
    }

    /** 每隔 15 秒尝试一次, 直到收到真实进度(拿到就不再重试) */
    private void enablePositionReportingSoon() {
        if (bridge != null && bridge.lastPosAt > 0) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (now - lastPositionEnableAt < 15000L) {
            return;
        }
        lastPositionEnableAt = now;
        final AnwMusicSource src = anwMusic;
        if (src == null) {
            return;
        }
        // Binder 调用放到后台线程, 不在主线程上等
        try {
            pollExec.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        int ret = src.enablePositionReporting(1);
                        if (ret != 0) {
                            XLog.i(TAG, "位置上报未生效(返回 " + ret + "), 15 秒后再试");
                        }
                    } catch (Throwable t) {
                        XLog.w(TAG, "位置上报调用异常: " + t);
                    }
                }
            });
        } catch (Throwable t) {
            XLog.w(TAG, "位置上报调度失败: " + t);
        }
    }

    private long lastPositionEnableAt;

    /** 位置广播里的键名未知, 按名字猜: pos/position 是位置, dur/total/len 是时长 */
    private void applyPositionExtras(Intent intent) {
        android.os.Bundle b = intent.getExtras();
        SdkBridge br = bridge;
        if (b == null || br == null) {
            return;
        }
        long pos = -1L;
        long dur = -1L;
        try {
            for (String k : b.keySet()) {
                Object v = b.get(k);
                String lk = k.toLowerCase(java.util.Locale.US);
                // 原厂的 Position 是 String(毫秒), 不是数字
                if (v instanceof String) {
                    String sv = ((String) v).trim();
                    if (sv.length() > 0 && (lk.contains("pos"))) {
                        try {
                            pos = Long.parseLong(sv);
                            continue;
                        } catch (Throwable ignored) {
                        }
                    }
                    continue;
                }
                if (!(v instanceof Number)) {
                    continue;
                }
                long val = ((Number) v).longValue();
                if (lk.contains("pos")) {
                    pos = val;
                } else if (lk.contains("dur") || lk.contains("total") || lk.contains("len")) {
                    dur = val;
                }
            }
        } catch (Throwable t) {
            return;
        }
        if (pos < 0L) {
            return;
        }
        // 车机可能给秒而不是毫秒
        if (pos > 0 && pos < 10000L && dur > 60000L) {
            pos = pos * 1000L;
        }
        if (dur > 0 && dur < 10000L) {
            dur = dur * 1000L;
        }
        br.notePosition(pos, dur);
        long nowLog = SystemClock.elapsedRealtime();
        long delta = pos - lastPosLogged;
        boolean jump = lastPosLogged >= 0 && Math.abs(delta) > 5000L;
        if (lastPosLogged < 0 || jump || nowLog - lastPosLogAt > 30000L) {
            lastPosLogAt = nowLog;
            lastPosLogged = pos;
            XLog.i(TAG, "位置 pos=" + pos + "ms" + (jump ? " (跳变 " + delta + "ms)" : "")
                    + (dur > 0 ? " dur=" + dur : ""));
        }
    }

    /** 把广播 extras 全部拼成 "key=value(类型)" —— 键名未知时唯一的办法 */
    private String dumpExtras(Intent intent) {
        android.os.Bundle b = intent.getExtras();
        if (b == null) {
            return "(无 extras)";
        }
        StringBuilder sb = new StringBuilder();
        try {
            for (String k : b.keySet()) {
                Object v = b.get(k);
                sb.append(k).append('=').append(v)
                        .append('(').append(v == null ? "null" : v.getClass().getSimpleName())
                        .append(") ");
            }
        } catch (Throwable t) {
            sb.append("dump 异常:").append(t);
        }
        return sb.length() == 0 ? "(空)" : sb.toString();
    }

    /** 广播节拍看门狗: 播歌时每秒都有广播, 静默超过 3 秒判定为暂停 */
    private void checkA2dpSilence() {
        long last = lastA2dpAt;
        if (a2dpSawPlayStatus) {
            return;          // 有权威字段就别用节拍猜
        }
        if (last == 0L || !sUiPlaying) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (now - last > 3000L) {
            sUiPlaying = false;
            sCarPlaying = 0;
            XLog.i(TAG, "A2DP 广播静默 " + ((now - last) / 1000) + "s -> 判定为暂停");
            notifyStatus();
        }
    }

    private void unregisterA2dpReceiver() {
        if (a2dpReceiver == null) {
            return;
        }
        try {
            unregisterReceiver(a2dpReceiver);
        } catch (Throwable ignored) {
        }
        a2dpReceiver = null;
    }

    /** 轮询结果回到主线程处理 */
    private void onPollResult(boolean connected, boolean wantInfo,
                              int playing, long positionMs) {
        checkA2dpSilence();
        // 快唱完了还挂着"下一句" —— 那是词库比歌长或者版本不对, 直接收掉
        float endRatio = progressRatio();
        if (endRatio > 0.97f && (sNext1.length() > 0 || sNext2.length() > 0)) {
            clearPreview();
        }
        // 车机上报了真实进度(IBTMusicListener.onTrackProgress): 直接当锚点,
        // 比"歌词行号估算"准得多; 3 秒内的数据才算新鲜。
        if (bridge != null) {
            long pos = bridge.lastPosMs;
            long dur = bridge.lastDurMs;
            long nowPos = SystemClock.elapsedRealtime();
            // ★ A2DP_PLAYBACKPOS 只有 Position, 没有总时长 -> 旧条件 dur>20s 把
            //   522 次真实位置全丢了。有时长就用新时长, 没有就用元数据里已有的。
            if (pos >= 0 && nowPos - bridge.lastPosAt < 3000L) {
                if (dur > 0L) {
                    sDurationMs = dur;
                }
                if (sDurationMs > 20000L) {
                    sAnchorPosMs = pos;
                    sAnchorAt = nowPos;
                    sAnchorCalibrated = true;
                }
            }
        }
        // 播放/暂停: 原厂 BluetoothMusic 用的就是管理器上的 isCurrentA2DPPlaying(),
        // 这才是手机端暂停后桌面按钮能跟着变的关键
        if (playing >= 0) {
            sPositionMs = positionMs;
            if (sCarPlaying != playing) {
                sCarPlaying = playing;
                sUiPlaying = playing == 1;
                XLog.i(TAG, "车机播放状态 = " + (playing == 1 ? "播放中" : "已暂停"));
                notifyStatus();
            }
        } else if (positionMs >= 0) {
            sPositionMs = positionMs;
        }
        if (lastBtConnected == -1) {
            lastBtConnected = connected ? 1 : 0;
        } else {
            int now = connected ? 1 : 0;
            if (now != lastBtConnected) {
                lastBtConnected = now;
                if (!connected) {
                    XLog.i(TAG, "★ 蓝牙已断开 -> 清空歌词");
                    sCurrentLine = "";
                    sSongInfo = "";
                    sAnwConnected = false;
                    synchronized (sLineHistory) {
                        sLineHistory.clear();
                    }
                } else {
                    XLog.i(TAG, "蓝牙已重新连接");
                }
                notifyStatus();
            }
        }
        if (wantInfo) {
            notifyStatus();
        }
    }


    // ------------------------------------------------------------------
    //  悬浮窗
    // ------------------------------------------------------------------

    // ------------------------------------------------------------------
    //  前台通知
    // ------------------------------------------------------------------

    private void startForegroundCompat() {
        try {
            lastNotifyText = notifyText();
            startForeground(NOTIFY_ID, buildNotification(lastNotifyText));
            foreground = true;
        } catch (Throwable t) {
            XLog.w(TAG, "startForeground 失败(继续运行): " + t);
        }
    }

    /** 通知文本(内容不变就不重新贴通知, 避免状态栏反复动画) */
    private String notifyText() {
        SdkBridge.State st = bridge == null ? null : bridge.state();
        if (st == null) {
            return "正在启动…";
        }
        if (st.hasMeta()) {
            return st.metaLine();
        }
        if (!st.managerReady) {
            return st.sdkClassLoaded ? "SDK 已加载, 等待服务连接" : "SDK 类未加载(详见诊断)";
        }
        return "已连接, 等待车机推送 (" + st.callbackCount + " 次回调)";
    }

    private android.app.Notification buildNotification(String text) {

            Intent open = new Intent(this, DesktopActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        android.app.PendingIntent pi = android.app.PendingIntent.getActivity(
                this, 0, open, android.app.PendingIntent.FLAG_UPDATE_CURRENT);

        android.app.Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            android.app.NotificationManager nm =
                    (android.app.NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            android.app.NotificationChannel ch = new android.app.NotificationChannel(
                    "bthsae", "车机音乐探测", android.app.NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
            b = new android.app.Notification.Builder(this, "bthsae");
        } else {
            b = new android.app.Notification.Builder(this);
        }
        b.setContentTitle("蓝牙音乐接口探测")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentIntent(pi)
                .setOngoing(true)
                // ★ 关键: 没有 setOnlyAlertOnce 时, 重复 notify 会让 4.4 的状态栏
                //   每次都响应一遍(setTicker 还会滚字), 表现为"通知栏一直弹"。
                .setOnlyAlertOnce(true);
        return b.getNotification();
    }

    private void refreshNotification() {
        if (!foreground) {
            return;
        }
        try {
            String text = notifyText();
            if (text.equals(lastNotifyText)) {
                return;                       // 文本没变, 不重新贴
            }
            lastNotifyText = text;
            android.app.NotificationManager nm =
                    (android.app.NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.notify(NOTIFY_ID, buildNotification(text));
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------

    private void acquireWakeLock() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "bthsae:probe");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS);
        } catch (Throwable t) {
            XLog.w(TAG, "WakeLock 获取失败: " + t);
        }
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Throwable ignored) {
        }
        wakeLock = null;
    }

    private void notifyStatus() {
        try {
            sendBroadcast(new Intent(ACTION_STATUS).setPackage(getPackageName()));
        } catch (Throwable ignored) {
        }
        // v12.2: 把当前歌词单独发给桌面 App(com.btprobe.desktop)。
        // 桌面没装时 setPackage 的广播不会有任何接收者, 属于无害操作。
        try {
            Intent d = new Intent(ACTION_LYRIC_TO_DESKTOP);
            d.setPackage(DESKTOP_PKG);
            d.putExtra("line", sCurrentLine == null ? "" : sCurrentLine);
            d.putExtra("sub", sSongInfo == null ? "" : sSongInfo);
            d.putExtra("conn", sAnwConnected);
            sendBroadcast(d);
        } catch (Throwable ignored) {
        }
        handler.post(new Runnable() {
            @Override
            public void run() {
                refreshNotification();
            }
        });
    }


    // ------------------------------------------------------------------
    //  播控(桌面按钮直接调用)
    // ------------------------------------------------------------------

    public static ProbeService instance() {
        return sInstance;
    }

    // ------------------------------------------------------------------
    //  悬浮窗
    // ------------------------------------------------------------------

    public boolean isOverlayVisible() {
        return panel != null;
    }

    /** 显示悬浮窗; 若已开且锁定状态变了, 会重建以应用新 flag */
    public void showOverlay() {
        boolean locked = Prefs.overlayLocked();
        if (panel != null) {
            if (panelLocked == locked) {
                return;
            }
            hideOverlay();
        }
        try {
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams();
            lp.type = Config.overlayType();
            lp.format = PixelFormat.TRANSLUCENT;
            // FLAG_NOT_FOCUSABLE  : 不抢焦点, 方向盘按键照常
            // FLAG_NOT_TOUCH_MODAL: 面板外触摸穿透
            // FLAG_NOT_TOUCHABLE  : 锁定时整块穿透, 手指能点到下面的 CarLife
            lp.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                    | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;
            if (locked) {
                lp.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            }
            lp.gravity = Gravity.TOP | Gravity.LEFT;
            lp.width = WindowManager.LayoutParams.WRAP_CONTENT;
            lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
            lp.x = DisplayPrefs.posX(20);
            lp.y = DisplayPrefs.posY(20);

            panel = new OverlayPanel(this, wm, lp, bridge);
            View v = panel.create();
            wm.addView(v, lp);
            panel.bind();
            panelLocked = locked;
            XLog.i(TAG, "悬浮窗已显示 (locked=" + locked + ")");
        } catch (Throwable t) {
            panel = null;
            XLog.w(TAG, "显示悬浮窗失败: " + t);
        }
    }

    public void hideOverlay() {
        if (panel == null) {
            return;
        }
        try {
            panel.unbind();
            wm.removeView(panel.root());
        } catch (Throwable t) {
            XLog.w(TAG, "移除悬浮窗失败: " + t);
        }
        panel = null;
        panelLocked = false;
    }

    /** 锁定状态变化后需要重建窗口才能生效 */
    public void refreshOverlayLock() {
        if (panel != null) {
            hideOverlay();
            showOverlay();
        }
    }

    /** 设置界面改了悬浮窗参数 */
    public void applyOverlayDisplay() {
        if (panel != null) {
            panel.applyDisplayNow();
        }
    }

    /** 重置悬浮窗位置 */
    public void resetOverlayPosition() {
        DisplayPrefs.resetPos();
        if (panel != null) {
            hideOverlay();
            showOverlay();
        }
    }

    /**
     * 保证"当前这首歌"有词库。
     *
     * <p>抓词库原来只挂在 onSongChanged 上，而冷启动（升级、开机、服务重启）时
     * 已经在播放的情况下，AnwMusicSource 首次读到的 oldTitle 是空的，按"防误判换歌"
     * 的逻辑不会发 onSongChanged —— 结果就是启动后一直只有蓝牙歌词，必须切一次歌。
     *
     * <p>按"歌手|歌名"去重，同一首最多试 {@link #LRC_MAX_ATTEMPTS} 次，
     * 失败后仍受 LrcManager 的 6 秒重试间隔约束，不会变成轮询。
     */
    private static final int LRC_MAX_ATTEMPTS = 3;

    private void ensureLrc(AnwMusicSource.Song s) {
        if (lrc == null || !Prefs.lyricOnline()) {
            return;
        }
        if (s == null || s.title == null || s.title.length() == 0) {
            return;
        }
        if (isPlaceholderTitle(s.title)) {
            return;                     // "Unavailable" / "Not Provided" 之类
        }
        String key = LrcManager.songKey(s.artist, s.title);
        // ★ 必须按 key 判断"这首歌有没有词库": hasLyrics() 是全局标志,
        //   之前写成 if (lrc.hasLyrics()) return —— 第一首抓到后, 后面每首歌
        //   都在这里被挡掉, 于是词库永远停在第一首, 预告从此消失。
        if (lrc.hasLyrics() && key.equals(lrc.currentKey())) {
            return;
        }
        if (!key.equals(lrcRequestKey)) {
            lrcRequestKey = key;
            lrcAttempts = 0;
        }
        if (lrcAttempts >= LRC_MAX_ATTEMPTS) {
            return;
        }
        if (lrcAttempts > 0 && !lrc.shouldRetry()) {
            return;
        }
        lrcAttempts++;
        XLog.i(TAG, "抓取完整歌词 (第 " + lrcAttempts + " 次): "
                + s.artist + " - " + s.title);
        requestLrc(s);
    }

    /** 请求完整歌词 */
    private void requestLrc(final AnwMusicSource.Song s) {
        if (lrc == null || !Prefs.lyricOnline()) {
            return;
        }
        if (s == null || s.title == null || s.title.length() == 0) {
            return;
        }
        int dur = (int) (s.durationMs / 1000L);
        lrc.request(s.artist, s.title, s.album, dur, lrcCallback);
    }

    /** 词库加载回调(正常请求与"换候选重试"共用) */
    private final LrcManager.Callback lrcCallback = new LrcManager.Callback() {
        @Override
        public void onLoaded(String key, java.util.List<String> lines, boolean fromCache) {
            // 旧歌的请求可能在新歌之后才返回, 不能让它点亮新歌的"已同步"
            if (lrc == null || !key.equals(lrc.currentKey())) {
                XLog.v(TAG, "忽略过期歌词结果: " + key);
                return;
            }
            sLrcSynced = lines != null && !lines.isEmpty();
            // 词库换了(或是首次就绪): 时间轴跟着换, 重新允许校准
            sAnchorCalibrated = false;
            XLog.i(TAG, "完整歌词 " + (sLrcSynced ? "就绪" : "不可用")
                    + (fromCache ? "(缓存)" : "") + "  " + key);
        }
    };

    /**
     * 判定"还是不是同一首歌", 不是就立刻清预告并补抓词库。
     *
     * <p>由 {@code onSong}(3 秒) 与每句歌词两个入口共同调用：只靠歌词行不够，
     * 换到一首没有歌词推送的歌(纯音乐/歌词暂停)时，那句歌词永远不来，
     * 旧预告就会一直挂着。
     *
     * @return true 表示仍是同一首，调用方可以继续用当前词库做匹配
     */
    private boolean sameSong(AnwMusicSource.Song s) {
        if (s == null || s.title == null || s.title.length() == 0) {
            return false;
        }
        String key = LrcManager.songKey(s.artist, s.title);
        if (key.equals(currentSongKey)) {
            return true;
        }
        currentSongKey = key;
        firstMatchDone = false;
        lrcRetry = 0;
        clearNextLines();
        ensureLrc(s);
        return false;
    }

    /**
     * 剥掉合唱角色前缀: "男：梦中人熟悉的脸孔" -> "梦中人熟悉的脸孔"。
     *
     * <p>只处理 1~2 个字且不是制作信息字段的前缀(男/女/合/刘…),
     * "作词：许嵩" 这种必须原样保留, 交给 {@link LrcManager#isNonLyric} 处理。
     * 冒号后为空时返回空串, 调用方据此忽略整行。
     */
    private static String stripRolePrefix(String line) {
        if (line == null) {
            return "";
        }
        String t = line.trim();
        int colon = -1;
        for (int i = 0; i < t.length() && i <= 3; i++) {
            char c = t.charAt(i);
            if (c == '\uFF1A' || c == ':') {
                colon = i;
                break;
            }
        }
        if (colon <= 0 || colon > 2) {
            return t;
        }
        String prefix = t.substring(0, colon).trim();
        if (prefix.length() == 0 || LrcManager.isCreditWord(prefix)) {
            return t;
        }
        return t.substring(colon + 1).trim();
    }

    /**
     * 是不是"标题行"。
     *
     * <p>必须是整行等于歌名, 或 "歌手 - 歌名" / "歌名 - 歌手" 形态。
     * 绝不能用 contains(歌名) —— 那会把 "永远不分手的恋爱"
     * 这种含歌名的副歌整句吞掉。
     */
    private static boolean isTitleLine(String line, String title, String artist) {
        if (line == null || title == null || title.length() == 0) {
            return false;
        }
        String t = line.trim();
        if (t.equals(title)) {
            return true;
        }
        String a = artist == null ? "" : artist.trim();
        if (a.length() > 0) {
            if (t.equals(a + " - " + title) || t.equals(title + " - " + a)) {
                return true;
            }
            if (t.contains(a) && (t.contains(" - ") || t.contains("/"))) {
                return true;
            }
        }
        return false;
    }

    /** 手机/车机在没元数据时会推这些占位串, 别拿去搜歌词 */
    /** 『听歌就在中国酷狗*星曜计划』这类整行被书名号包起来的平台广告 */
    private static boolean isWrappedAd(String t) {
        if (t.length() < 4) {
            return false;
        }
        char a = t.charAt(0);
        char b = t.charAt(t.length() - 1);
        boolean wrapped = (a == '\u300E' && b == '\u300F')      // 『』
                || (a == '\u3010' && b == '\u3011');            // 【】
        if (!wrapped) {
            return false;
        }
        String inner = t.substring(1, t.length() - 1);
        String[] ads = {"酷狗", "星曜", "QQ音乐", "网易云", "听歌", "首发", "独家",
                "未经", "版权", "下载", "关注", "公众号"};
        for (int i = 0; i < ads.length; i++) {
            if (inner.contains(ads[i])) {
                return true;
            }
        }
        // 包里没有明显平台词: 只有短到不像歌词时才丢
        return inner.length() <= 12;
    }

    private static boolean isPlaceholderTitle(String t) {
        String s = t.trim().toLowerCase(java.util.Locale.US);
        if (s.length() == 0) {
            return true;
        }
        // 去掉分隔符后再判一次: 手机上常见 " - Unavailable" 这种形态
        String compact = s.replace("-", "").replace("/", "").replace(" ", "").trim();
        if (compact.length() == 0) {
            return true;
        }
        String[] bad = {"unavailable", "notprovided", "unknown", "null", "<unknown>",
                "未知", "未提供", "蓝牙音乐", "bluetooth", "无"};
        // 视频/播客类音源没有歌词, 抓了也是白抓(日志里连续抓 3 次)
        String[] video = {"后台听视频", "省流量", "哔哩", "抖音", "快手", "喜马拉雅",
                "小宇宙", "播客", "bilibili", "podcast"};
        for (int i = 0; i < video.length; i++) {
            if (s.contains(video[i])) {
                return true;
            }
        }
        for (int i = 0; i < bad.length; i++) {
            if (s.equals(bad[i]) || compact.equals(bad[i])) {
                return true;
            }
        }
        return false;
    }

    /** 换一个候选重试(作废本曲缓存 + 跳过上次用的版本) */
    private void retryLrc(AnwMusicSource.Song s, String why) {
        XLog.w(TAG, why + ", 换候选重试 " + (lrcRetry + 1));
        lrcRetry++;
        lrcStatLines = 0;
        lrcStatHits = 0;
        lrcMissStreak = 0;
        lrcStatKey = "";
        sLrcSynced = false;
        lrc.requestRetry(s.artist, s.title, (int) (s.durationMs / 1000L), lrcCallback);
    }

    /**
     * 只清预告(桌面 + 悬浮窗)。
     *
     * <p>单句对不上时用这个 —— 不能顺手把"词库已同步"一起清掉：
     * 手机逐字揭示歌词时会夹杂短片段，每句都清一次徽标就会一闪一闪。
     */
    private void clearPreview() {
        sNext1 = "";
        sNext2 = "";
        if (panel != null) {
            panel.setNextLines("", "");
        }
    }

    /** 切歌/换词库: 预告和"已同步"一起清 */
    private void clearNextLines() {
        clearPreview();
        sLrcSynced = false;
    }

    /**
     * 用当前句匹配行号, 更新下两句。
     *
     * <p>快速切歌时 {@code onSongChanged} 会被 3 秒防抖挡掉, 旧预告就会一直留在
     * 屏幕上。这里用"歌手|歌名"做身份判定: 一变就清预告并重新抓词库,
     * 与防抖无关(清预告没有副作用, 不会像清历史那样闪)。
     * 开销只有一次字符串比较, 每句歌词一次。
     */
    private void updateNextLines(String newLine, AnwMusicSource.Song s) {
        if (lrc == null || !Prefs.lyricOnline()) {
            return;
        }
        if (s == null || s.title == null || s.title.length() == 0) {
            return;
        }
        if (!sameSong(s)) {
            return;
        }
        String key = LrcManager.songKey(s.artist, s.title);

        if (!lrc.hasLyrics() || !key.equals(lrc.currentKey())) {
            ensureLrc(s);
            return;
        }

        // 合唱角色前缀("男：""女：""合：")先剥掉再判断, 否则短句更难匹配
        String lineForMatch = stripRolePrefix(newLine);
        if (lineForMatch.length() == 0) {
            XLog.v(TAG, "忽略空角色行: " + newLine);
            return;
        }

        // 手机把制作人员名单/歌名也当歌词推, 这些行既不该匹配也不该计入命中率
        if (LrcManager.isNonLyric(lineForMatch)
                || (!firstMatchDone && isTitleLine(lineForMatch, s.title, s.artist))) {
            XLog.v(TAG, "跳过非歌词行: " + lineForMatch);
            // 还没开唱: 用词库开头两句占位, 别让预告区空着
            if (!firstMatchDone && lrc.hasLyrics() && key.equals(lrc.currentKey())) {
                java.util.List<String> head = lrc.headLines(2);
                if (head.size() > 0) {
                    sNext1 = head.get(0);
                    sNext2 = head.size() > 1 ? head.get(1) : "";
                    if (panel != null) {
                        panel.setNextLines(sNext1, sNext2);
                    }
                }
            }
            return;
        }

        if (!key.equals(lrcStatKey)) {
            lrcStatKey = key;
            lrcStatLines = 0;
            lrcStatHits = 0;
            lrcMissStreak = 0;
            lrcStatOff = false;
        }
        if (lrcStatOff) {
            return;                       // 本曲词库不可信, 不再显示预告
        }

        // 带上当前位置消歧: 同一句在前半首(合并行)和后半首(拆分行)各有一份时,
        // 离当前位置几十秒远的"精确匹配"不能再压过附近的行
        long posForMatch = currentPosMs(SystemClock.elapsedRealtime());
        LrcManager.Match m = lrc.match(lineForMatch, posForMatch);
        lrcStatLines++;
        if (m.matched) {
            lrcStatHits++;
            lrcMissStreak = 0;
            firstMatchDone = true;
            sNext1 = m.next1;
            sNext2 = m.next2;
            sLrcSynced = true;
            // 歌词只用来兜底总时长, 不再驱动进度条。
            // 之前每命中一句就拿它改锚点, 词库版本一错进度就会乱跳。
            if (lrc != null && lrc.hasTimeline() && sDurationMs <= 0L) {
                long lrcEnd = lrc.lastLineTimeMs();
                if (lrcEnd > 0L) {
                    sDurationMs = lrcEnd + 8000L;
                }
            }
            if (panel != null) {
                panel.setNextLines(m.next1, m.next2);
            }
            XLog.v(TAG, "预告命中: " + m.next1);
        } else {
            lrcMissStreak++;
            // ★ 单句对不上就立即隐藏预告: 旧预告属于另一段词, 继续显示就是"抢舞台"。
            //   只清预告, 不动当前句/历史句, 也不删词库缓存。
            boolean hadPreview = sNext1.length() > 0 || sNext2.length() > 0;
            clearPreview();                 // 只隐藏预告, 保留"已同步"状态
            if (hadPreview) {
                XLog.i(TAG, "未匹配, 立即隐藏预告");
            }
            XLog.v(TAG, "词库里没找到这一句: " + lineForMatch);

            // 连续多句都对不上 -> 很可能整份词库是别的版本, 尽快换候选
            if (lrcMissStreak >= 5 && lrcRetry < 2) {
                retryLrc(s, "连续 " + lrcMissStreak + " 句对不上");
                return;
            }
        }

        // 整首命中率过低 -> 这个词库和蓝牙歌词不是同一版本, 本曲停用预告
        if (lrcStatLines >= 20 && lrcStatHits * 5 < lrcStatLines * 2) {
            clearNextLines();
            if (lrcRetry < 2) {
                retryLrc(s, "命中率过低 " + lrcStatHits + "/" + lrcStatLines);
            } else {
                lrcStatOff = true;
                sLrcSynced = false;
                XLog.w(TAG, "已换过 " + lrcRetry + " 次候选仍不匹配, 本曲停用预告");
            }
        }
    }

    /** 供设置页清空缓存 */
    public void clearLrcCache() {
        if (lrc != null) {
            lrc.clearCache();
        }
        sLrcSynced = false;
        sNext1 = "";
        sNext2 = "";
    }

    public int lrcCacheCount() {
        return lrc == null ? 0 : lrc.cacheCount();
    }

    /** 当前是否在播放(以我们自己维护的状态为准) */
    public static boolean isPlaying() {
        return sUiPlaying;
    }

    /**
     * 当前播放进度 0~1。
     *
     * <p>优先用车机给的真实位置/时长; 拿不到时退回"已匹配歌词行/总行数"。
     *
     * @return -1 表示两个来源都没有
     */
    /** 词库是否已经可以当进度基准(有时间轴且和当前曲目一致) */
    private boolean sLrcReadyForAnchor() {
        return lrc != null && lrc.hasLyrics() && lrc.hasTimeline();
    }

    /** 当前位置(毫秒): 暂停时不再累加, 所以条子会停在原地 */
    private static long currentPosMs(long now) {
        if (sAnchorPosMs < 0L) {
            return -1L;
        }
        long elapsed = sUiPlaying ? now - sAnchorAt : 0L;
        return sAnchorPosMs + Math.max(0L, elapsed);
    }

    public static float progressRatio() {
        long dur = sDurationMs;
        if (dur < 20000L) {
            // 没有时长就不画进度 —— 不再拿"歌词行号"凑数,
            // 那会随着歌词乱跳, 而且咪咕这类不推歌名的音源根本没有歌词。
            return -1f;
        }
        long pos = currentPosMs(SystemClock.elapsedRealtime());
        if (pos < 0L) {
            return -1f;
        }
        float ratio = pos / (float) dur;
        return ratio < 0f ? 0f : (ratio > 1f ? 1f : ratio);
    }

    public static String nextLine1() {
        return sNext1;
    }

    public static String nextLine2() {
        return sNext2;
    }

    public static boolean lrcSynced() {
        return sLrcSynced;
    }

    public static int playStatus() {
        return sPlayStatus;
    }

    /**
     * 下发播控动作。
     *
     * <p>按钮无效的根因: 之前用 {@code AudioManager.dispatchMediaKeyEvent},
     * 那只是把媒体键丢给"系统里注册了媒体按钮接收器"的应用 —— 车机上没有,
     * 于是石沉大海。真正控制手机的是车机蓝牙音乐服务自己的
     * {@code play()/pause()/next()/prev()}, 这里直接调它。
     */
    public String sendControl(String action) {
        String act = action == null ? "" : action;
        if ("playPause".equals(act)) {
            // 自己翻转, 不依赖那个永远返回 1 的 playStatus
            sUiPlaying = !sUiPlaying;
            act = sUiPlaying ? "play" : "pause";
        } else if ("play".equals(act)) {
            sUiPlaying = true;
        } else if ("pause".equals(act)) {
            sUiPlaying = false;
        }
        if (bridge == null) {
            return "歌词服务还没连上蓝牙";
        }
        String r = bridge.control(act);
        XLog.i(TAG, "播控 " + act + " -> " + r + "   (界面状态=" + (sUiPlaying ? "播放" : "暂停") + ")");
        return r;
    }


}
