package com.btprobe.desktop;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Parcelable;

/**
 * 真正的 Binder 回调载体 —— 这是 v2.3 的核心修复。
 *
 * <h3>为什么必须这样做</h3>
 * v2.2 用 {@link java.lang.reflect.Proxy} 实现 {@code IBTMusicListener}, 看起来能注册
 * ({@code registerBTMusicListener -> OK}), 但服务端要回推数据时走的是
 * <b>oneway Binder 调用</b>: 它持有的是一个 {@code IBinder}, 通过
 * {@code transact(code, data, ...)} 投递到我们进程的 {@link Binder#onTransact}。
 *
 * <p>而 {@code java.lang.reflect.Proxy} <b>不是 Binder</b>, {@code asBinder()} 返回 null,
 * 等于给服务端递了个"空句柄" —— 数据永远推不过来。这解释了 v2.2 日志里
 * "registerBTMusicListener -> OK 但只有 asBinder 一次回调、syncBtMusicInfo 从不出现"。
 *
 * <h3>事务码(从固件 autosdk.jar 的 classes.dex 精确读出, 不是猜的)</h3>
 * <pre>
 *   TRANSACTION_onModeChanged            = 1   (int, int)
 *   TRANSACTION_onPlaybackStateChanged   = 2   (int)
 *   TRANSACTION_onTrackProgress          = 3   (int, long)   shorty=VJJ
 *   TRANSACTION_syncBtMusicInfo          = 4   (BTMusicInfo)  ← 歌名/歌手/专辑在这里
 *   TRANSACTION_syncAudioWarningInfo     = 5   (int)
 *   TRANSACTION_syncBtMusicProtocolState = 6   (int)
 * </pre>
 *
 * <h3>只读</h3>
 * 本类只接收数据, 不向车机发任何指令。
 */
public class BtMusicCallback extends Binder {

    private static final String TAG = "BtMusicCallback";

    /** 四个基本事务码, 与 SDK 的 IBTMusicListener$Stub 常量一致 */
    static final int TX_MODE_CHANGED = 1;
    static final int TX_PLAYBACK_STATE = 2;
    static final int TX_TRACK_PROGRESS = 3;
    static final int TX_SYNC_INFO = 4;
    static final int TX_AUDIO_WARNING = 5;
    static final int TX_PROTOCOL_STATE = 6;

    public interface Handler {
        /** 收到 syncBtMusicInfo 时回调, info 可能是 null */
        void onMusicInfo(Object info);

        /** 收到其它回调(播放状态/进度/模式) */
        void onOther(String method, String detail);
    }

    private final Handler handler;
    private Parcelable.Creator<?> infoCreator;   // 延迟反射获取 BTMusicInfo.CREATOR
    private final java.util.HashSet<Integer> unknownCodes = new java.util.HashSet<Integer>();
    /** 进度回调日志节流 */
    private long lastProgressLogAt;

    public BtMusicCallback(Handler h) {
        this.handler = h;
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
        try {
            switch (code) {
                case TX_SYNC_INFO: {
                    data.enforceInterface(describe());
                    Object info = readMusicInfo(data);
                    XLog.i(TAG, "★ 收到 syncBtMusicInfo  code=" + code
                            + "  info=" + describeInfo(info));
                    if (handler != null) {
                        handler.onMusicInfo(info);
                    }
                    return true;
                }
                case TX_PLAYBACK_STATE: {
                    data.enforceInterface(describe());
                    int state = data.readInt();
                    XLog.i(TAG, "★ onPlaybackStateChanged  state=" + state);
                    if (handler != null) {
                        handler.onOther("onPlaybackStateChanged", "state=" + state);
                    }
                    return true;
                }
                case TX_TRACK_PROGRESS: {
                    data.enforceInterface(describe());
                    logProgressSignatureOnce();
                    // ★ AIDL 是 onTrackProgress(long, long): 位置与总时长。
                    //   原来读成 int + long, 4 字节错位, 永远拿不到正确值。
                    long pos = data.readLong();
                    long dur = data.readLong();
                    long nowMs = android.os.SystemClock.elapsedRealtime();
                    if (nowMs - lastProgressLogAt > 5000L) {
                        lastProgressLogAt = nowMs;
                        XLog.i(TAG, "onTrackProgress pos=" + pos + "ms  dur=" + dur + "ms");
                    }
                    if (handler != null) {
                        handler.onOther("onTrackProgress", pos + "," + dur);
                    }
                    return true;
                }
                case TX_MODE_CHANGED: {
                    data.enforceInterface(describe());
                    int a = data.readInt();
                    int b = data.readInt();
                    XLog.i(TAG, "onModeChanged  " + a + " / " + b);
                    if (handler != null) {
                        handler.onOther("onModeChanged", "repeat=" + a + " shuffle=" + b);
                    }
                    return true;
                }
                case TX_AUDIO_WARNING: {
                    data.enforceInterface(describe());
                    int v = data.readInt();
                    XLog.i(TAG, "syncAudioWarningInfo  " + v);
                    if (handler != null) {
                        handler.onOther("syncAudioWarningInfo", "v=" + v);
                    }
                    return true;
                }
                case TX_PROTOCOL_STATE: {
                    data.enforceInterface(describe());
                    int v = data.readInt();
                    XLog.i(TAG, "★ syncBtMusicProtocolState  " + v);
                    if (handler != null) {
                        handler.onOther("syncBtMusicProtocolState", "v=" + v);
                    }
                    return true;
                }
                default: {
                    // 未知事务码只记录一次, 方便以后确认是否存在播放进度回调
                    if (!unknownCodes.contains(code)) {
                        unknownCodes.add(code);
                        XLog.i(TAG, "未知回调 code=" + code + "（仅记录一次, 之后静默）");
                    }
                    return super.onTransact(code, data, reply, flags);
                }
            }
        } catch (Throwable t) {
            XLog.e(TAG, "onTransact code=" + code + " 解析失败", t);
            return false;
        }
    }

    /**
     * 从 Parcel 里读 BTMusicInfo。
     *
     * <p><b>关键</b>: AIDL 生成的 Stub 在写 Parcelable 参数时会先写一个 int 表示"是否为空"
     * ({@code data.writeInt(info != null ? 1 : 0)}), 再写对象本体。原来这里直接
     * {@code createFromParcel} 少了这 4 个字节, 之后所有字段整体错位:
     * 字符串长度读到的其实是那个 flag(1), 于是 name 变成 1 个字符,
     * 其码点恰好等于真实歌词的字节长度 —— 日志里 name="\t"(9)、"!"(33)、"+"(43) 就是这么来的。
     *
     * <p>两种布局都试一遍, 取"看起来合理"的那个, 避免车机实现差异导致彻底读不到。
     */
    private Object readMusicInfo(Parcel data) {
        final int start = data.dataPosition();
        // 只剩 4 字节且值为 0: 这是 AIDL 表示"实参为 null"的写法, 不是解析失败
        if (data.dataSize() - start == 4) {
            int present = data.readInt();
            if (present == 0) {
                return null;
            }
            data.setDataPosition(start);
        }
        Object standard = parse(data, true);
        if (looksValid(standard)) {
            return standard;
        }
        data.setDataPosition(start);
        Object legacy = parse(data, false);
        if (looksValid(legacy)) {
            XLog.i(TAG, "BTMusicInfo 走的是无 flag 的旧布局");
            return legacy;
        }
        data.setDataPosition(start);
        dumpParcel(data, start);
        return standard != null ? standard : legacy;
    }

    /** flag=true: 先读 AIDL 的非空标记; false: 兼容不写 flag 的旧布局 */
    private Object parse(Parcel data, boolean flag) {
        try {
            Parcelable.Creator<?> creator = creator();
            if (creator == null) {
                return null;
            }
            if (flag) {
                int present = data.readInt();
                if (present == 0) {
                    return null;
                }
            }
            return creator.createFromParcel(data);
        } catch (Throwable t) {
            XLog.v(TAG, "BTMusicInfo 解析失败(flag=" + flag + "): "
                    + t.getClass().getSimpleName());
            return null;
        }
    }

    /** 解析结果是否可信: name 至少 2 个字符, 或 artist/album 有内容 */
    private static boolean looksValid(Object info) {
        if (info == null) {
            return false;
        }
        Object name = getter0(info, "getName");
        if (name instanceof String && ((String) name).length() >= 2) {
            return true;
        }
        return getter0(info, "getArtist") != null || getter0(info, "getAlbum") != null;
    }

    /** 两种布局都失败时把 Parcel 现场打出来, 便于对照真实结构 */
    private void dumpParcel(Parcel data, int start) {
        try {
            data.setDataPosition(start);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 6 && data.dataPosition() + 4 <= data.dataSize(); i++) {
                sb.append(data.readInt()).append(' ');
            }
            XLog.w(TAG, "BTMusicInfo 两种布局都解析失败, 起始位置=" + start
                    + " 大小=" + data.dataSize() + " 前 6 个 int: " + sb);
        } catch (Throwable t) {
            XLog.w(TAG, "dumpParcel 异常: " + t);
        } finally {
            try {
                data.setDataPosition(start);
            } catch (Throwable ignored) {
            }
        }
    }

    private boolean progressSigLogged;

    /**
     * 一次性打印 IBTMusicListener 进度相关回调的真实参数类型。
     * 注释写着 (int,int) 还是 (long,long) 都不算数, 以运行时反射为准。
     */
    private void logProgressSignatureOnce() {
        if (progressSigLogged) {
            return;
        }
        progressSigLogged = true;
        try {
            Class<?> c = Class.forName(Config.CLS_BT_MUSIC_LISTENER);
            StringBuilder sb = new StringBuilder();
            java.lang.reflect.Method[] ms = c.getMethods();
            for (int i = 0; i < ms.length; i++) {
                String n = ms[i].getName();
                if (!"onTrackProgress".equals(n) && !"onPlaybackStateChanged".equals(n)) {
                    continue;
                }
                sb.append(n).append('(');
                Class<?>[] ps = ms[i].getParameterTypes();
                for (int k = 0; k < ps.length; k++) {
                    if (k > 0) {
                        sb.append(',');
                    }
                    sb.append(ps[k].getSimpleName());
                }
                sb.append(") ");
            }
            XLog.i(TAG, "IBTMusicListener 进度回调真实签名: "
                    + (sb.length() == 0 ? "(未找到)" : sb.toString()));
        } catch (Throwable t) {
            XLog.w(TAG, "进度回调签名探测失败: " + t);
        }
    }

    /** 反射拿 BTMusicInfo.CREATOR (只在首次调用时反射一次) */
    private Parcelable.Creator<?> creator() {
        if (infoCreator != null) {
            return infoCreator;
        }
        try {
            Class<?> c = Class.forName(Config.CLS_BT_MUSIC_INFO);
            Object v = c.getField("CREATOR").get(null);
            if (v instanceof Parcelable.Creator) {
                infoCreator = (Parcelable.Creator<?>) v;
                XLog.i(TAG, "已取得 BTMusicInfo.CREATOR: " + v.getClass().getName());
            }
        } catch (Throwable t) {
            XLog.w(TAG, "反射 BTMusicInfo.CREATOR 失败: " + t);
        }
        return infoCreator;
    }

    /** AIDL 接口描述符 —— 本地 Binder 的标准写法 */
    private String describe() {
        return Config.CLS_BT_MUSIC_LISTENER;
    }

    static String describeInfo(Object info) {
        if (info == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder();
        sb.append(info.getClass().getSimpleName()).append('{');
        sb.append("name=").append(getter(info, "getName"));
        sb.append(", artist=").append(getter(info, "getArtist"));
        sb.append(", album=").append(getter(info, "getAlbum"));
        Object bmp = getter0(info, "getAlbumBitmap");
        sb.append(", artwork=").append(bmp == null ? "null" : bmp.getClass().getSimpleName());
        sb.append('}');
        return sb.toString();
    }

    private static String getter(Object target, String name) {
        Object v = getter0(target, name);
        return v == null ? "null" : "\"" + v + "\"";
    }

    private static Object getter0(Object target, String name) {
        try {
            return target.getClass().getMethod(name).invoke(target);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 供外部判断"这个 Binder 是不是真的能被车机回调" */
    public IBinder asCallbackBinder() {
        return this;
    }
}