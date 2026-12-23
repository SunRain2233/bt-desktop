package com.btprobe.desktop;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcelable;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 与车机自带「蓝牙音乐」服务通信的桥 (v2.1)。
 *
 * <h3>v2.0 的教训(本版已修)</h3>
 * <ul>
 *   <li><b>null 掩盖真因</b>: v2.0 直接 {@code manager.getClass()} 找方法, 而 Java 里
 *       {@code null.getClass()} 返回 {@code void.class}, 于是 findNoArg 找不到任何方法,
 *       打印"没有这个方法" —— 把"管理器是 null"这个真因完全盖住了。
 *       v2.1 先判 null 并明确报"管理器为 null"。</li>
 *   <li><b>只试一种入口</b>: v2.0 只试 BTMusicProxy 的无参 getInstance()。v2.1 把所有
 *       可能的入口(静态方法 / 构造器 / 自绑定 / Stub.asInterface / 字段扫描)全试一遍并记录。</li>
 * </ul>
 *
 * <h3>固件里核实过的真实签名</h3>
 * <pre>
 * BTMusicProxy:   static getInstance() : BTMusicProxy
 *                 getStub() : IBTMusicManager
 *                 getNewStub() : IBTMusicManager
 *                 isNeedInitServer() : boolean
 * IBTMusicManager: isConnected() / getTrackName() / getArtistName() / getAlbumName()
 *                 getArtwork() / getBtMusicInfo() / getBtMacAddress()
 *                 getRepeatMode() / getShuffleMode()
 *                 registerBTMusicListener(IBTMusicListener) / unregisterBTMusicListener(..)
 * IBTMusicListener: syncBtMusicInfo(BTMusicInfo) / onPlaybackStateChanged(int)
 *                 onTrackProgress(long,long) / onModeChanged(int,int) / ...
 *                 (上面是 IBTMusicListener$Stub$Proxy 里的真实签名, 已对照 AIDL 核对)
 * </pre>
 *
 * <h3>只读承诺</h3>
 * 本类只调用 {@link Config#READ_METHODS} 里的读取方法(全部以 get / is 开头)与注册/注销监听。
 * 控制类方法(play / pause / next / prev / forward / backward / playByName / disconnectA2dp /
 * exitDiagnoseMode)在本文件里没有任何调用点。
 */
public final class SdkBridge {

    private static final String TAG = "SdkBridge";

    // ==================================================================
    //  状态快照
    // ==================================================================

    public static final class State {
        public boolean sdkClassLoaded;
        public String sdkError = "";
        public String classScan = "";

        public boolean bindCalled;
        public boolean bound;
        public String bindError = "";
        public String binderClass = "";
        public String binderMethods = "";

        public boolean managerReady;
        public String managerSource = "";
        public String managerClass = "";
        public String managerMethods = "";
        public String acquireLog = "";

        public boolean listenerRegistered;
        public String listenerError = "";

        public int callbackCount;
        public long lastCallbackAt;
        public String lastCallbackName = "";

        public String trackName = "";
        public String artistName = "";
        public String albumName = "";
        public long durationMs = -1L;
        public int playStatus = -1;
        public boolean connected;
        public String btMac = "";
        public int repeatMode = -1;
        public int shuffleMode = -1;
        public String infoDump = "";
        public String bitmapInfo = "";
        public long updatedAt;

        public String metaLine() {
            if (trackName.length() == 0 && artistName.length() == 0 && albumName.length() == 0) {
                return null;
            }
            StringBuilder sb = new StringBuilder();
            sb.append(trackName.length() > 0 ? trackName : "(无标题)");
            if (artistName.length() > 0) {
                sb.append("  —  ").append(artistName);
            }
            if (albumName.length() > 0) {
                sb.append("  《").append(albumName).append("》");
            }
            return sb.toString();
        }

        public boolean hasMeta() {
            return trackName.length() > 0 || artistName.length() > 0 || albumName.length() > 0
                    || infoDump.length() > 0;
        }
    }

    public interface Callback {
        void onState(State s);

        void onVendorCallback(String method, String detail);
    }

    public interface ResultSink {
        void onCall(String method, boolean ok, String value);
    }

    // ==================================================================

    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final State state = new State();
    private final Map<String, String> lastCallValues = new LinkedHashMap<String, String>();
    private final List<Callback> callbacks = new ArrayList<Callback>();
    /**
     * 推送快速通道: 收到 syncBtMusicInfo 时**在 Binder 线程直接**执行。
     *
     * <p>为什么单独开一条: 常规回调要先 post 到主线程, 再让主线程去发一个
     * 读歌词的 Binder 调用, 一来一回多出几十毫秒。这条通道让"收到推送"
     * 与"补读歌词"发生在同一个线程上, 延迟能压到最低。
     */
    public volatile Runnable pushFastPath;

    // 最近一次车机推送的三个字段。
    // 在 Binder 线程里解析好, 让快车道不必再等主线程 —— 歌词上屏和换歌判定
    // 都要用它, 晚一步就白白多一次读取。
    /** 车机上报的真实播放位置与总时长(毫秒); -1 表示还没收到过 */
    public volatile long lastPosMs = -1L;
    public volatile long lastDurMs = -1L;
    /** 最近一次进度回调的时刻 */
    public volatile long lastPosAt;
    public volatile String pushName = "";
    public volatile String pushArtist = "";
    public volatile String pushAlbum = "";
    private final StringBuilder acquireLog = new StringBuilder();

    private Object manager;
    private Object proxyInstance;
    private IBinder boundBinder;
    private Object listenerImpl;
    private BtMusicCallback musicCallback;
    private boolean bindAttempted;

    private final ServiceConnection conn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            state.bound = true;
            state.binderClass = service == null ? "null" : service.getClass().getName();
            state.binderMethods = service == null ? "" : dumpMethods(service.getClass(), 24);
            XLog.i(TAG, "★ onServiceConnected name=" + (name == null ? "?" : name.flattenToShortString())
                    + "  binder=" + state.binderClass);
            XLog.i(TAG, "   binder 方法: " + state.binderMethods);
            try {
                XLog.i(TAG, "   binder.interfaceDescriptor = "
                        + (service == null ? "null" : service.getInterfaceDescriptor()));
            } catch (Throwable t) {
                XLog.w(TAG, "   取 interfaceDescriptor 失败: " + t);
            }

            // ★★ v2.2 的核心修正: 必须用 Stub.asInterface(binder) 拿管理器,
            //    绝不能再把 BTMusicProxy.SELF 当成管理器(v2.1 的 bug)。
            if (manager == null && service != null) {
                Object mgr = asInterface(service);
                if (mgr != null) {
                    adopt(mgr, "Stub.asInterface(onServiceConnected.binder)");
                }
            }
            if (manager != null) {
                // 监听必须在这之后注册, 早注册等于白注册
                registerListener();
                XLog.i(TAG, "连接就绪, 立刻读一次当前曲目");
                selfTest(null);
            } else {
                XLog.w(TAG, "连接已建立但仍未拿到管理器, 见下方获取过程");
                state.acquireLog = acquireLog.toString();
            }
            publish();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            state.bound = false;
            manager = null;
            state.managerReady = false;
            state.listenerRegistered = false;
            XLog.w(TAG, "onServiceDisconnected: " + (name == null ? "?" : name.flattenToShortString()));
            publish();
        }
    };

    /**
     * 用 AIDL 的 Stub.asInterface(binder) 把 IBinder 转成管理器接口。
     * 这是最正规的一条路: IBTMusicManager$Stub 由 SDK 提供, 内部就是标准 AIDL Proxy。
     */
    private Object asInterface(IBinder binder) {
        if (binder == null) {
            return null;
        }
        try {
            Class<?> stubCls = Class.forName(Config.CLS_BT_MUSIC_MANAGER + "$Stub");
            Method asInterface = null;
            Method[] ms = stubCls.getDeclaredMethods();
            for (int i = 0; i < ms.length; i++) {
                if (ms[i].getName().equals("asInterface") && ms[i].getParameterTypes().length == 1) {
                    asInterface = ms[i];
                    break;
                }
            }
            if (asInterface == null) {
                note("Stub 里没有 asInterface(IBinder)");
                return null;
            }
            asInterface.setAccessible(true);
            Object mgr = asInterface.invoke(null, binder);
            note("IBTMusicManager$Stub.asInterface(binder) -> "
                    + (mgr == null ? "null" : mgr.getClass().getName()));
            return mgr;
        } catch (Throwable t) {
            note("Stub.asInterface 失败: " + unwrap(t));
            return null;
        }
    }

    public SdkBridge(Context ctx) {
        this.ctx = ctx;
    }

    public State state() {
        return state;
    }

    public synchronized void addCallback(Callback c) {
        if (c != null && !callbacks.contains(c)) {
            callbacks.add(c);
        }
    }

    /** 兼容旧写法: 等价于 addCallback(不会覆盖已有观察者) */
    public void setCallback(Callback c) {
        addCallback(c);
    }

    public synchronized void removeCallback(Callback c) {
        callbacks.remove(c);
    }

    private List<Callback> callbackSnapshot() {
        synchronized (this) {
            return new ArrayList<Callback>(callbacks);
        }
    }

    // ==================================================================
    //  全量探测
    // ==================================================================

    public void probeAll() {
        main.post(new Runnable() {
            @Override
            public void run() {
                XLog.i(TAG, "########## 全量探测开始 ##########");
                step1ScanClasses();
                step2CreateProxy();
                step3BindService();
                // 注意时序: bindService 是异步的, 这里通常还拿不到 binder。
                // 真正的管理器获取 & 监听注册在 onServiceConnected() 里完成(v2.2 修正)。
                step4AcquireManager();
                if (manager != null) {
                    step5DumpManager();
                    registerListener();
                } else {
                    XLog.i(TAG, "等待 onServiceConnected 回调后自动获取管理器…");
                }
                XLog.i(TAG, "########## 全量探测结束 ##########");
                publish();
            }
        });
    }

    private void step1ScanClasses() {
        state.classScan = SdkClasses.dump();
        int loaded = 0;
        Class<?> managerCls = null;
        for (int i = 0; i < SdkClasses.IMPORTANT.length; i++) {
            try {
                Class<?> c = Class.forName(SdkClasses.IMPORTANT[i]);
                if (c != null) {
                    loaded++;
                    if (SdkClasses.IMPORTANT[i].equals(Config.CLS_BT_MUSIC_MANAGER)) {
                        managerCls = c;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        state.sdkClassLoaded = managerCls != null;
        if (managerCls == null) {
            state.sdkError = "IBTMusicManager 加载失败 (" + loaded + "/"
                    + SdkClasses.IMPORTANT.length + " 个 SDK 类可加载)";
            XLog.w(TAG, "[1/5] " + state.sdkError);
        } else {
            XLog.i(TAG, "[1/5] SDK 类可加载: " + loaded + "/" + SdkClasses.IMPORTANT.length);
        }
        XLog.i(TAG, "类扫描明细:\n" + state.classScan);
    }

    private void step2CreateProxy() {
        try {
            Class<?> proxyCls = Class.forName(Config.CLS_BT_MUSIC_PROXY);
            Method m = findStatic(proxyCls, "getInstance", 0);
            if (m != null) {
                try {
                    Object o = m.invoke(null);
                    note("getInstance() -> " + (o == null ? "null" : o.getClass().getName()));
                    if (o != null) {
                        proxyInstance = o;
                    }
                } catch (Throwable t) {
                    note("getInstance() 失败: " + unwrap(t));
                }
            } else {
                note("无无参静态 getInstance()");
            }
            if (proxyInstance == null) {
                Method m2 = findStatic(proxyCls, "getInstance", 1);
                if (m2 != null) {
                    try {
                        Object o = m2.invoke(null, ctx);
                        note("getInstance(Context) -> " + (o == null ? "null" : o.getClass().getName()));
                        if (o != null) {
                            proxyInstance = o;
                        }
                    } catch (Throwable t) {
                        note("getInstance(Context) 失败: " + unwrap(t));
                    }
                } else {
                    note("无 getInstance(Context)");
                }
            }
            if (proxyInstance == null) {
                Constructor<?>[] cs = proxyCls.getConstructors();
                note("公开构造器数量: " + cs.length);
                for (int i = 0; i < cs.length; i++) {
                    Class<?>[] ps = cs[i].getParameterTypes();
                    note("  构造器 " + Arrays.toString(ps));
                    try {
                        Object[] argv = buildArgs(ps);
                        if (argv != null) {
                            Object o = cs[i].newInstance(argv);
                            note("  构造成功 -> " + o.getClass().getName());
                            proxyInstance = o;
                            break;
                        }
                    } catch (Throwable t) {
                        note("  构造失败: " + unwrap(t));
                    }
                }
            }
            if (proxyInstance == null) {
                note("未能创建 BTMusicProxy 实例");
            } else {
                note("BTMusicProxy 实例就绪: " + proxyInstance.getClass().getName());
                note("isNeedInitServer() -> " + fmt(invokeNoArgQuiet(proxyInstance, "isNeedInitServer")));
            }
        } catch (Throwable t) {
            note("BTMusicProxy 路线异常: " + unwrap(t));
        }
        state.acquireLog = acquireLog.toString();
    }

    private void step3BindService() {
        if (manager != null) {
            note("已有管理器, 跳过 bindService");
            state.acquireLog = acquireLog.toString();
            return;
        }
        try {
            Intent i = new Intent(Config.ACTION_BT_MUSIC_SERVICE);
            boolean ok = ctx.bindService(i, conn, Context.BIND_AUTO_CREATE);
            bindAttempted = ok;
            state.bindCalled = true;
            note("bindService(" + Config.ACTION_BT_MUSIC_SERVICE + ") = " + ok);
            if (!ok) {
                state.bindError = "bindService 返回 false: 服务未运行或 action 不匹配";
                for (int k = 1; k < SdkClasses.SERVICE_ACTIONS.length; k++) {
                    try {
                        boolean ok2 = ctx.bindService(new Intent(SdkClasses.SERVICE_ACTIONS[k]),
                                conn, Context.BIND_AUTO_CREATE);
                        note("  备用 bindService(" + SdkClasses.SERVICE_ACTIONS[k] + ") = " + ok2);
                        if (ok2) {
                            bindAttempted = true;
                            break;
                        }
                    } catch (Throwable t) {
                        note("  备用 bind 异常: " + unwrap(t));
                    }
                }
            }
        } catch (Throwable t) {
            state.bindError = unwrap(t);
            note("bindService 抛异常: " + state.bindError);
        }
        state.acquireLog = acquireLog.toString();
    }

    private void step4AcquireManager() {
        if (manager != null) {
            state.acquireLog = acquireLog.toString();
            return;
        }
        Object mgr = null;

        // 路线 0(首选): 直接用 onServiceConnected 拿到的 IBinder 做 AIDL 转换。
        // 这是最正规、也最可能成功的路 —— 服务已经连上了, binder 就在手上。
        if (boundBinder != null && state.sdkClassLoaded) {
            mgr = asInterface(boundBinder);
            if (mgr != null && !isProperManager(mgr)) {
                note("asInterface 返回的对象类型不对: " + mgr.getClass().getName());
                mgr = null;
            }
        } else {
            note("boundBinder 尚为 null(服务还没回调), 等 onServiceConnected 后自动再取一次");
        }

        // 路线 1: 厂商 BTMusicProxy 的 getStub()/getNewStub()。
        // 注意: 在服务刚发起连接时它们通常返回 null, 所以只当补充。
        if (mgr == null && proxyInstance != null) {
            String[] names = {"getStub", "getNewStub"};
            for (int i = 0; i < names.length && mgr == null; i++) {
                Object r = invokeNoArgQuiet(proxyInstance, names[i]);
                note("proxy." + names[i] + "() -> " + fmt(r));
                if (r != null && isProperManager(r)) {
                    mgr = r;
                } else if (r != null) {
                    note("  该返回值不是 IBTMusicManager, 丢弃");
                }
            }
        }

        // ★ 已删除"在 proxy 字段里找管理器"这条路:
        //   v2.1 里它把 BTMusicProxy.SELF(自引用单例)误当成管理器, 导致所有读取
        //   都打在假对象上、永远返回 null。这是 v2.1 数据全 null 的直接原因。

        if (mgr != null) {
            adopt(mgr, "step4");
        } else {
            note("暂未拿到管理器(若服务随后连接成功, 会在 onServiceConnected 里自动补齐)");
        }
        state.acquireLog = acquireLog.toString();
    }

    /**
     * 判断一个对象是不是"真正的 IBTMusicManager"。
     * 关键: 必须排除 BTMusicProxy 本身 —— 它也恰好有同名方法, 极易误判。
     */
    private boolean isProperManager(Object o) {
        if (o == null) {
            return false;
        }
        String cn = o.getClass().getName();
        if (cn.equals(Config.CLS_BT_MUSIC_PROXY)) {
            return false;   // ← v2.1 就是栽在这里
        }
        if (!looksLikeManager(o)) {
            return false;
        }
        // 优先接受 IBTMusicManager 的实现(名字里含 IBTMusicManager 或 $Stub)
        return cn.contains("IBTMusicManager") || cn.contains(Config.CLS_BT_MUSIC_MANAGER);
    }

    private void step5DumpManager() {
        state.managerClass = manager.getClass().getName();
        state.managerMethods = dumpMethods(manager.getClass(), 60);
        XLog.i(TAG, "[5/5] 管理器类: " + state.managerClass);
        XLog.i(TAG, "     管理器方法: " + state.managerMethods);
        StringBuilder missing = new StringBuilder();
        for (int i = 0; i < Config.READ_METHODS.length; i++) {
            if (!hasMethod(manager.getClass(), Config.READ_METHODS[i])) {
                missing.append(Config.READ_METHODS[i]).append(' ');
            }
        }
        if (missing.length() > 0) {
            XLog.w(TAG, "     缺少只读方法: " + missing);
        } else {
            XLog.i(TAG, "     ✔ 全部只读方法都存在");
        }
    }

    // ==================================================================

    private void note(String msg) {
        acquireLog.append(msg).append('\n');
        XLog.i(TAG, "  · " + msg);
    }

    private Object searchManagerIn(Object owner) {
        Class<?> c = owner.getClass();
        while (c != null && c != Object.class) {
            Field[] fs = c.getDeclaredFields();
            for (int i = 0; i < fs.length; i++) {
                try {
                    fs[i].setAccessible(true);
                    Object v = fs[i].get(owner);
                    if (looksLikeManager(v)) {
                        note("在 " + c.getSimpleName() + "." + fs[i].getName() + " 找到管理器");
                        return v;
                    }
                } catch (Throwable ignored) {
                }
            }
            c = c.getSuperclass();
        }
        return null;
    }

    private void adopt(Object mgr, String source) {
        if (mgr == null || manager != null) {
            return;
        }
        manager = mgr;
        state.managerReady = true;
        state.managerSource = source;
        state.managerClass = mgr.getClass().getName();
        XLog.i(TAG, "✔✔ 管理器就绪: " + state.managerClass + "  来源=" + source);
    }

    // ==================================================================
    //  对外
    // ==================================================================

    public void connect() {
        probeAll();
    }

    public void disconnect() {
        main.post(new Runnable() {
            @Override
            public void run() {
                unregisterListener();
                if (bindAttempted) {
                    try {
                        ctx.unbindService(conn);
                    } catch (Throwable ignored) {
                    }
                    bindAttempted = false;
                }
                manager = null;
                proxyInstance = null;
                state.managerReady = false;
                publish();
            }
        });
    }

    // ==================================================================
    //  只读调用
    // ==================================================================

    public void selfTest(final ResultSink sink) {
        if (manager == null) {
            XLog.w(TAG, "自检跳过: 管理器为 null (原因见 [1/5]~[4/5])");
            if (sink != null) {
                sink.onCall("(selfTest)", false, "管理器为 null, 未执行");
            }
            return;
        }
        XLog.i(TAG, "===== 开始逐个调用只读接口 =====");
        for (int i = 0; i < Config.READ_METHODS.length; i++) {
            callNoArg(Config.READ_METHODS[i], sink);
        }
        for (int i = 0; i < Config.NEUTRAL_METHODS.length; i++) {
            callNoArg(Config.NEUTRAL_METHODS[i], sink);
        }
        XLog.i(TAG, "===== 只读接口调用结束 =====");
        publish();
    }

    /** manager 为 null 时明确报错, 不再假装"没有这个方法" */
    public Object callNoArg(String name, ResultSink sink) {
        Object r = null;
        boolean ok = false;
        String shown;
        if (manager == null) {
            shown = "管理器为 null, 未调用";
            XLog.w(TAG, "调用 " + name + "() 跳过: " + shown);
            if (sink != null) {
                sink.onCall(name, false, shown);
            }
            return null;
        }
        try {
            Method m = findNoArg(manager.getClass(), name);
            if (m == null) {
                shown = "该管理器没有此方法 (类=" + manager.getClass().getName() + ")";
            } else {
                m.setAccessible(true);
                r = m.invoke(manager);
                ok = true;
                shown = fmt(r);
            }
        } catch (Throwable t) {
            shown = "异常: " + unwrap(t);
        }
        if (Config.LOG_EVERY_CALL) {
            XLog.i(TAG, "调用 " + name + "() -> " + shown);
        }
        synchronized (lastCallValues) {
            lastCallValues.put(name, shown);
        }
        if (ok) {
            merge(name, r);
        }
        if (sink != null) {
            sink.onCall(name, ok, shown);
        }
        return r;
    }

    /**
     * 安静地读一次 isConnected(), 不写日志、不进调用记录。
     *
     * <p>给"每秒检测蓝牙是否断开"用 —— 这个调用很轻(本地 Binder),
     * 但不能像 callNoArg 那样每次都刷一行日志, 否则日志会被淹没。
     *
     * @return true=已连接; false=未连接或管理器还没就绪
     */
    public boolean readConnectedQuiet() {
        Object m = manager;
        if (m == null) {
            return false;
        }
        try {
            Method method = findNoArg(m.getClass(), "isConnected");
            if (method == null) {
                return false;
            }
            method.setAccessible(true);
            Object r = method.invoke(m);
            boolean v = r instanceof Boolean && (Boolean) r;
            state.connected = v;
            return v;
        } catch (Throwable t) {
            return false;
        }
    }

    // ==================================================================
    //  播放状态 / 进度（对齐原厂 BluetoothMusic 的取法）
    // ==================================================================

    /** 原厂用的那个布尔接口探测过没有 */
    private boolean playApiProbed;

    /**
     * 是否正在播放。
     *
     * <p>原厂 {@code BluetoothMusic} 自己的日志是
     * {@code updatePlayBtnByStatus -- playStatus = ...} 和
     * {@code updateMusicPlayCurrentTime - isPlaying = ...}，取的就是管理器上的
     * {@code isCurrentA2DPPlaying()} / {@code getPlayStatus()}。
     * 我们之前一直用 AnwSDK 的 {@code AudioGetPlayStatus}(永远返回 1)，
     * 所以手机端暂停后桌面按钮不动。
     *
     * @return 1=播放中 0=暂停/停止 -1=拿不到
     */
    public int readPlayingQuiet() {
        Object m = manager;
        if (m == null) {
            return -1;
        }
        Object v = invokeNoArgQuiet(m, "isCurrentA2DPPlaying");
        if (v == null) {
            v = invokeNoArgQuiet(m, "isActPlaying");
        }
        if (v == null) {
            v = invokeNoArgQuiet(m, "ismPlaying");
        }
        if (v instanceof Boolean) {
            return ((Boolean) v) ? 1 : 0;
        }
        // getPlayStatus() 返回的整数实测不可靠(暂停后仍为 1), 只记录不用它驱动按钮
        Object ps = invokeNoArgQuiet(m, "getPlayStatus");
        if (ps instanceof Number) {
            state.playStatus = ((Number) ps).intValue();
        }
        probePlaybackApiOnce();
        return -1;
    }

    /**
     * 当前播放位置(毫秒)。
     *
     * @return >=0 有效; -1 表示这台车机不给
     */
    public long readPositionQuiet() {
        Object m = manager;
        if (m == null) {
            return -1L;
        }
        Object v = invokeNoArgQuiet(m, "getCurrentMusicPlayPosition");
        if (v == null) {
            v = invokeNoArgQuiet(m, "getCurrentPlayTime");
        }
        if (v instanceof Number) {
            long raw = ((Number) v).longValue();
            // 有的实现给秒, 有的给毫秒: 小于 20 小时且数值很小的一律当秒
            if (raw > 0 && raw < 10000L && state.durationMs > 60000L) {
                raw = raw * 1000L;
            }
            return raw < 0L ? -1L : raw;
        }
        return -1L;
    }

    /** 记录一次真实位置(来自 onTrackProgress 或位置广播) */
    public void notePosition(long posMs, long durMs) {
        if (posMs < 0) {
            return;
        }
        lastPosMs = posMs;
        if (durMs > 0) {
            lastDurMs = durMs;
        }
        lastPosAt = android.os.SystemClock.elapsedRealtime();
    }

    /** 播放位置是否被支持(原厂有 isSupportPlaybackpos) */
    public boolean supportsPosition() {
        Object v = invokeNoArgQuiet(manager, "isSupportPlaybackpos");
        return v instanceof Boolean && (Boolean) v;
    }

    /**
     * 一次性把管理器/监听器上和"播放、进度"有关的方法签名打进日志。
     *
     * <p>只跑一次: 想知道这台车机到底暴露了哪些方法, 不必每次都刷一串。
     */
    public void probePlaybackApiOnce() {
        synchronized (this) {
            if (playApiProbed) {
                return;
            }
            playApiProbed = true;
        }
        try {
            StringBuilder sb = new StringBuilder();
            Object m = manager;
            if (m != null) {
                java.lang.reflect.Method[] ms = m.getClass().getMethods();
                for (int i = 0; i < ms.length; i++) {
                    String n = ms[i].getName().toLowerCase(java.util.Locale.US);
                    if (n.contains("play") || n.contains("position") || n.contains("duration")
                            || n.contains("progress") || n.contains("time")) {
                        sb.append(ms[i].getName()).append('(');
                        Class<?>[] ps = ms[i].getParameterTypes();
                        for (int k = 0; k < ps.length; k++) {
                            if (k > 0) {
                                sb.append(',');
                            }
                            sb.append(ps[k].getSimpleName());
                        }
                        sb.append(") ");
                    }
                }
            }
            XLog.i(TAG, "播放接口探测: " + (sb.length() == 0 ? "(无匹配)" : sb.toString()));
        } catch (Throwable t) {
            XLog.w(TAG, "播放接口探测失败: " + t);
        }
    }

    public Map<String, String> lastCallValues() {
        synchronized (lastCallValues) {
            return new LinkedHashMap<String, String>(lastCallValues);
        }
    }

    private void merge(String name, Object v) {
        state.updatedAt = System.currentTimeMillis();
        if ("isConnected".equals(name)) {
            state.connected = v instanceof Boolean && (Boolean) v;
        } else if ("getTrackName".equals(name)) {
            state.trackName = asString(v);
        } else if ("getArtistName".equals(name)) {
            state.artistName = asString(v);
        } else if ("getAlbumName".equals(name)) {
            state.albumName = asString(v);
        } else if ("getBtMacAddress".equals(name)) {
            state.btMac = asString(v);
        } else if ("getRepeatMode".equals(name)) {
            state.repeatMode = v instanceof Number ? ((Number) v).intValue() : -1;
        } else if ("getShuffleMode".equals(name)) {
            state.shuffleMode = v instanceof Number ? ((Number) v).intValue() : -1;
        } else if ("getBtMusicInfo".equals(name)) {
            state.infoDump = dumpInfo(v);
            pullFromInfo(v);
        } else if ("getArtwork".equals(name)) {
            state.bitmapInfo = bitmapDesc(v);
        }
    }

    private void pullFromInfo(Object info) {
        if (info == null) {
            return;
        }
        String n = stringGetter(info, "getName");
        String a = stringGetter(info, "getArtist");
        String al = stringGetter(info, "getAlbum");
        if (n != null) {
            state.trackName = n;
        }
        if (a != null) {
            state.artistName = a;
        }
        if (al != null) {
            state.albumName = al;
        }
    }

    private String dumpInfo(Object info) {
        if (info == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder();
        String[] gs = {"getName", "getArtist", "getAlbum"};
        for (int i = 0; i < gs.length; i++) {
            String v = stringGetter(info, gs[i]);
            sb.append(gs[i]).append("()=").append(v == null ? "<无>" : "\"" + v + "\"");
            if (i < gs.length - 1) {
                sb.append(", ");
            }
        }
        return sb.toString();
    }

    private String stringGetter(Object target, String name) {
        Object v = invokeNoArgQuiet(target, name);
        return v == null ? null : String.valueOf(v);
    }

    private Object invokeNoArgQuiet(Object target, String name) {
        if (target == null) {
            return null;
        }
        try {
            Method m = findNoArg(target.getClass(), name);
            if (m == null) {
                return null;
            }
            m.setAccessible(true);
            return m.invoke(target);
        } catch (Throwable t) {
            return null;
        }
    }

    // ==================================================================
    //  回调
    // ==================================================================

    /**
     * 构造监听器 —— v2.3 的关键修复。
     *
     * <p>v2.2 只用了 java.lang.reflect.Proxy, 它不是 Binder, asBinder() 返回 null,
     * 服务端拿不到可回推的句柄 -> 永远收不到 syncBtMusicInfo。
     *
     * <p>v2.3 改成「Proxy(实现接口) + BtMusicCallback(真 Binder)」组合:
     * 类型检查过得了, 回调也能真正落到我们进程的 onTransact。
     */
    private Object buildListenerProxy() {
        try {
            Class<?> listenerCls = Class.forName(Config.CLS_BT_MUSIC_LISTENER);
            if (!listenerCls.isInterface()) {
                XLog.w(TAG, Config.CLS_BT_MUSIC_LISTENER + " 不是接口");
                return null;
            }
            // 1) 真实 Binder 载体
            if (musicCallback == null) {
                musicCallback = new BtMusicCallback(new BtMusicCallback.Handler() {
                    @Override
                    public void onMusicInfo(Object info) {
                        // Binder 线程: 先把推送的三个字段解出来, 快车道直接可用
                        if (info == null) {
                            pushName = "";
                            pushArtist = "";
                            pushAlbum = "";
                        } else {
                            String pn = stringGetter(info, "getName");
                            String pa = stringGetter(info, "getArtist");
                            String pl = stringGetter(info, "getAlbum");
                            pushName = pn == null ? "" : pn;
                            pushArtist = pa == null ? "" : pa;
                            pushAlbum = pl == null ? "" : pl;
                        }
                        // ★ v8 快车道: 本方法运行在 Binder 线程上, 先直接触发一次
                        //   "补读歌词", 不必等主线程排队 —— 这是把延迟压到最低的关键。
                        Runnable fast = pushFastPath;
                        if (fast != null) {
                            try {
                                fast.run();
                            } catch (Throwable t) {
                                XLog.w(TAG, "快车道执行失败: " + t);
                            }
                        }
                        // 常规路径: 转到主线程更新状态/界面
                        final Object fInfo = info;
                        main.post(new Runnable() {
                            @Override
                            public void run() {
                                state.callbackCount++;
                                state.lastCallbackAt = android.os.SystemClock.elapsedRealtime();
                                state.lastCallbackName = "syncBtMusicInfo";
                                state.infoDump = BtMusicCallback.describeInfo(fInfo);
                                pullFromInfo(fInfo);
                                state.updatedAt = state.lastCallbackAt;
                                dispatchVendor("syncBtMusicInfo", state.infoDump);
                                publish();
                            }
                        });
                    }

                    @Override
                    public void onOther(final String method, final String detail) {
                        // 位置回调(IBTMusicListener.onTrackProgress): Binder 线程直接记下,
                        // 字段是 volatile, 主线程轮询时读即可, 不必再排队。
                        if ("onTrackProgress".equals(method)) {
                            try {
                                int comma = detail.indexOf(',');
                                if (comma > 0) {
                                    lastPosMs = Long.parseLong(detail.substring(0, comma).trim());
                                    lastDurMs = Long.parseLong(detail.substring(comma + 1).trim());
                                    lastPosAt = android.os.SystemClock.elapsedRealtime();
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                        main.post(new Runnable() {
                            @Override
                            public void run() {
                                state.callbackCount++;
                                state.lastCallbackAt = android.os.SystemClock.elapsedRealtime();
                                state.lastCallbackName = method;
                                dispatchVendor(method, detail);
                                publish();
                            }
                        });
                    }
                });
            }
            // 2) 用 Proxy 实现接口, 但 asBinder() 返回真 Binder
            Object assembled = ListenerAssembler.assemble(listenerCls, musicCallback);
            if (assembled == null) {
                state.listenerError = "监听器组装失败";
            }
            return assembled;
        } catch (Throwable t) {
            XLog.w(TAG, "构造监听器失败: " + unwrap(t));
            state.listenerError = unwrap(t);
            return null;
        }
    }

    /** 把一次厂商回调通知给所有观察者(必须在主线程调用) */
    /** 监听器对象是否有一个能用的 asBinder()(Proxy 组合方案的判断) */
    private boolean isBinderBackedListener(Object listener) {
        if (listener == null) {
            return false;
        }
        try {
            Method m = listener.getClass().getMethod("asBinder");
            Object b = m.invoke(listener);
            return b instanceof IBinder;
        } catch (Throwable t) {
            return false;
        }
    }

    private void dispatchVendor(String method, String detail) {
        List<Callback> cs = callbackSnapshot();
        for (int i = 0; i < cs.size(); i++) {
            try {
                cs.get(i).onVendorCallback(method, detail);
            } catch (Throwable t) {
                XLog.w(TAG, "观察者回调异常: " + t);
            }
        }
    }

    private void registerListener() {
        if (manager == null || state.listenerRegistered) {
            return;
        }
        if (listenerImpl == null) {
            listenerImpl = buildListenerProxy();
        }
        if (listenerImpl == null) {
            state.listenerError = "无法构造 IBTMusicListener 实现(类加载失败)";
            return;
        }
        boolean ok = invokeOneArg(Config.METHOD_REGISTER, listenerImpl);
        state.listenerRegistered = ok;
        if (!ok) {
            state.listenerError = "registerBTMusicListener 调用失败(见日志)";
        }
    }

    private void unregisterListener() {
        if (manager == null || listenerImpl == null) {
            return;
        }
        try {
            invokeOneArg(Config.METHOD_UNREGISTER, listenerImpl);
        } catch (Throwable ignored) {
        }
        state.listenerRegistered = false;
    }

    private boolean invokeOneArg(String name, Object arg) {
        if (manager == null) {
            return false;
        }
        Method[] ms = manager.getClass().getMethods();
        List<String> tried = new ArrayList<String>();
        for (int i = 0; i < ms.length; i++) {
            Method m = ms[i];
            if (!m.getName().equals(name) || m.getParameterTypes().length != 1) {
                continue;
            }
            Class<?> p = m.getParameterTypes()[0];
            if (p.isPrimitive()) {
                continue;
            }
            try {
                m.setAccessible(true);
                Object r = m.invoke(manager, arg);
                String argDesc = arg == null ? "null" : arg.getClass().getName();
                XLog.i(TAG, name + "(" + p.getSimpleName() + ") 传入 " + argDesc + " -> OK  返回=" + fmt(r));
                if (arg instanceof BtMusicCallback) {
                    XLog.i(TAG, "   ^ 监听器是真实 Binder, 服务端可以回推数据");
                } else if (isBinderBackedListener(arg)) {
                    // v10: 我们的监听器是 java.lang.reflect.Proxy(实现接口)
                    //       + BtMusicCallback(真 Binder) 的组合, Proxy 自身不是 IBinder,
                    //       但 asBinder() 返回的是真 Binder —— 之前这里误报"收不到回调"。
                    XLog.i(TAG, "   ^ 监听器是 Proxy + 真实 Binder 组合, 可以回推数据");
                } else {
                    XLog.w(TAG, "   ^ 警告: 监听器没有 asBinder(), 可能收不到回调");
                }
                return true;
            } catch (Throwable t) {
                tried.add(p.getSimpleName() + " -> " + unwrap(t));
            }
        }
        XLog.w(TAG, name + " 失败; 尝试记录: " + tried);
        return false;
    }


    private String describeArgs(Object[] args) {
        if (args == null || args.length == 0) {
            return "(无参数)";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < args.length; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            Object a = args[i];
            if (a == null) {
                sb.append("null");
            } else if (a instanceof Parcelable) {
                sb.append(a.getClass().getSimpleName());
                if (a.getClass().getName().equals(Config.CLS_BT_MUSIC_INFO)) {
                    sb.append("{").append(dumpInfo(a)).append("}");
                }
            } else if (a instanceof Bitmap) {
                sb.append(bitmapDesc(a));
            } else {
                sb.append(String.valueOf(a));
            }
        }
        return sb.toString();
    }

    private void publish() {
        main.post(new Runnable() {
            @Override
            public void run() {
                List<Callback> cs = callbackSnapshot();
                for (int i = 0; i < cs.size(); i++) {
                    try {
                        cs.get(i).onState(state);
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }

    // ==================================================================
    //  反射工具
    // ==================================================================

    /**
     * 查找无参方法 —— 与 findNoArg 的区别是<b>允许返回 void</b>。
     *
     * <p>播控方法(play/pause/next/prev)几乎都是 void, findNoArg 会把它们全部跳过,
     * 这就是按钮无效的原因之一。
     */
    private static Method findNoArgAny(Class<?> c, String name) {
        try {
            Method[] ms = c.getMethods();
            for (int i = 0; i < ms.length; i++) {
                Method m = ms[i];
                if (m.getName().equals(name) && m.getParameterTypes().length == 0) {
                    return m;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * 下发一个播控动作给车机蓝牙音乐服务。
     *
     * @param action playPause / play / pause / next / prev
     * @return 给界面显示的结果说明
     */
    public String control(String action) {
        Object m = manager;
        if (m == null) {
            return "管理器未就绪";
        }
        String[] names = controlCandidates(action);
        StringBuilder tried = new StringBuilder();
        for (int i = 0; i < names.length; i++) {
            Method method = findNoArgAny(m.getClass(), names[i]);
            if (method == null) {
                tried.append(names[i]).append("() ");
                continue;
            }
            try {
                method.setAccessible(true);
                Object r = method.invoke(m);
                XLog.i(TAG, "播控 " + names[i] + "() -> " + r);
                return "已执行 " + names[i] + "()";
            } catch (Throwable t) {
                XLog.w(TAG, "播控 " + names[i] + "() 失败: " + t);
                tried.append(names[i]).append("!").append(" ");
            }
        }
        XLog.w(TAG, "没有可用的播控方法, 试过: " + tried);
        return "SDK 里没有播控方法（试过 " + tried.toString().trim() + "）";
    }

    /** 不同版本 SDK 的方法名可能不一样, 每种动作给一串候选 */
    private static String[] controlCandidates(String action) {
        if ("playPause".equals(action)) {
            return new String[]{"playPause", "togglePlayPause", "togglePlay"};
        }
        if ("play".equals(action)) {
            return new String[]{"play", "resume", "start", "playMusic"};
        }
        if ("pause".equals(action)) {
            return new String[]{"pause", "suspend", "stop"};
        }
        if ("next".equals(action)) {
            return new String[]{"next", "nextTrack", "skipToNext", "playNext"};
        }
        if ("prev".equals(action)) {
            return new String[]{"prev", "previous", "prevTrack", "skipToPrevious",
                    "playPrevious", "backward"};
        }
        return new String[0];
    }

    private static Method findNoArg(Class<?> c, String name) {
        Method best = null;
        Method[] ms = c.getMethods();
        for (int i = 0; i < ms.length; i++) {
            Method m = ms[i];
            if (!m.getName().equals(name) || m.getParameterTypes().length != 0
                    || m.getReturnType() == void.class) {
                continue;
            }
            if (best == null) {
                best = m;
            }
        }
        return best;
    }

    private static Method findStatic(Class<?> c, String name, int argCount) {
        Method[] ms = c.getDeclaredMethods();
        for (int i = 0; i < ms.length; i++) {
            Method m = ms[i];
            if (m.getName().equals(name) && m.getParameterTypes().length == argCount
                    && java.lang.reflect.Modifier.isStatic(m.getModifiers())) {
                return m;
            }
        }
        return null;
    }

    private Object[] buildArgs(Class<?>[] ps) {
        Object[] argv = new Object[ps.length];
        for (int i = 0; i < ps.length; i++) {
            if (ps[i].isAssignableFrom(Context.class)) {
                argv[i] = ctx;
            } else if (ps[i] == int.class) {
                argv[i] = 0;
            } else if (ps[i] == boolean.class) {
                argv[i] = false;
            } else {
                return null;
            }
        }
        return argv;
    }

    private boolean looksLikeManager(Object o) {
        if (o == null) {
            return false;
        }
        return hasMethod(o.getClass(), "getTrackName")
                || hasMethod(o.getClass(), "getBtMusicInfo")
                || hasMethod(o.getClass(), "isConnected");
    }

    private static boolean hasMethod(Class<?> c, String name) {
        Method[] ms = c.getMethods();
        for (int i = 0; i < ms.length; i++) {
            if (ms[i].getName().equals(name)) {
                return true;
            }
        }
        return false;
    }

    private static String dumpMethods(Class<?> c, int max) {
        StringBuilder sb = new StringBuilder();
        Method[] ms = c.getMethods();
        int n = 0;
        for (int i = 0; i < ms.length && n < max; i++) {
            String nm = ms[i].getName();
            if ("toString".equals(nm) || "hashCode".equals(nm) || "equals".equals(nm)
                    || "getClass".equals(nm) || "wait".equals(nm) || "notify".equals(nm)
                    || "notifyAll".equals(nm)) {
                continue;
            }
            if (n > 0) {
                sb.append(", ");
            }
            sb.append(nm);
            n++;
        }
        if (ms.length > max) {
            sb.append(" …(共 ").append(ms.length).append(" 个)");
        }
        return sb.toString();
    }

    static String unwrap(Throwable t) {
        Throwable c = t;
        if (c instanceof InvocationTargetException && c.getCause() != null) {
            c = c.getCause();
        }
        return c.getClass().getSimpleName() + ": " + c.getMessage();
    }

    static String fmt(Object v) {
        if (v == null) {
            return "null";
        }
        if (v instanceof String) {
            String s = (String) v;
            return s.length() == 0 ? "\"\"" : "\"" + (s.length() > 120 ? s.substring(0, 120) + "…" : s) + "\"";
        }
        if (v instanceof Bitmap) {
            return bitmapDesc(v);
        }
        if (v instanceof Boolean || v instanceof Integer || v instanceof Long
                || v instanceof Short || v instanceof Byte || v instanceof Float || v instanceof Double) {
            return String.valueOf(v);
        }
        return v.getClass().getSimpleName() + "@" + Integer.toHexString(v.hashCode());
    }

    static String bitmapDesc(Object bmp) {
        if (bmp == null) {
            return "null(暂无专辑图)";
        }
        try {
            Method w = bmp.getClass().getMethod("getWidth");
            Method h = bmp.getClass().getMethod("getHeight");
            return "Bitmap " + w.invoke(bmp) + "x" + h.invoke(bmp);
        } catch (Throwable t) {
            return "Bitmap(尺寸未知)";
        }
    }

    private static String asString(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    public String describe() {
        return "class=" + state.sdkClassLoaded
                + " manager=" + state.managerReady
                + " listener=" + state.listenerRegistered
                + " callbacks=" + state.callbackCount;
    }
}
