package com.btprobe.desktop;

import android.os.Build;

/**
 * 全局常量与开关。
 *
 * <p>目标车机: 2019 东风日产轩逸 NTDA3 (NTDA3_BOARD_S02 / NTDA3_P350),
 * Android 4.4.3 (API 19), 厂商 HSAE(华阳)。
 *
 * <p>以下常量<b>全部来自固件实测</b>(从 <code>system/framework/autosdk.jar</code> 的
 * classes.dex 反汇编 + 自带 App 的 AndroidManifest 里读出来的), 不是猜的:
 * <pre>
 *   bind action        : com.hsae.auto.BT_MUSIC_SERVICE
 *   服务实现           : com.hsae.d531mc.bluetooth.music.service.BluetoothMusicServcie
 *   AIDL 接口          : com.hsae.autosdk.bt.music.IBTMusicManager
 *   回调接口           : com.hsae.autosdk.bt.music.IBTMusicListener
 *   数据类             : com.hsae.autosdk.bt.music.BTMusicInfo
 *   便捷入口(非 AIDL)  : com.hsae.autosdk.bt.music.BTMusicProxy
 * </pre>
 */
public final class Config {

    private Config() {
    }

    public static final String TAG = "BtHsaeProbe";

    // ======================================================================
    //  一、厂商私有服务(核心)
    // ======================================================================

    /** 自带「蓝牙音乐」服务对外暴露的 action(取自 BluetoothMusic.apk 的 manifest) */
    public static final String ACTION_BT_MUSIC_SERVICE = "com.hsae.auto.BT_MUSIC_SERVICE";

    /** 自带 App 的服务类全名(仅用于显示, 绑定时用的是 action) */
    public static final String CLS_BT_MUSIC_SERVICE =
            "com.hsae.d531mc.bluetooth.music.service.BluetoothMusicServcie";

    /** AIDL 管理器接口 */
    public static final String CLS_BT_MUSIC_MANAGER = "com.hsae.autosdk.bt.music.IBTMusicManager";

    /** AIDL 回调接口 */
    public static final String CLS_BT_MUSIC_LISTENER = "com.hsae.autosdk.bt.music.IBTMusicListener";

    /** 数据类(含 name / artist / album / albumBitmap) */
    public static final String CLS_BT_MUSIC_INFO = "com.hsae.autosdk.bt.music.BTMusicInfo";

    /** 便捷入口类(内部会自己连服务, 也可作为兜底的绑定方式) */
    public static final String CLS_BT_MUSIC_PROXY = "com.hsae.autosdk.bt.music.BTMusicProxy";

    /** AutoSDK 的共享库名(对应 /system/etc/permissions/autosdk.jar.xml) */
    public static final String LIB_AUTOSDK = "com.hsae.autosdk";

    // ======================================================================
    //  二、只读方法白名单
    //
    //  ★ 这些方法**只有读取语义**, 调用它们不会打断、不会抢占、不会改变车机行为。
    //    控制类方法(play/pause/next/prev/playByName/disconnectA2dp/forward/backward)
    //    在 v2 里【一律不调用】。
    // ======================================================================
    public static final String[] READ_METHODS = {
            "isConnected",
            "getBtMacAddress",
            "getTrackName",
            "getArtistName",
            "getAlbumName",
            "getBtMusicInfo",
            "getRepeatMode",
            "getShuffleMode",
    };

    /** 只唤起数据、不带副作用的"中性"方法(不预置白名单, 仅在需要刷新时逐个试) */
    public static final String[] NEUTRAL_METHODS = {
            "getArtwork",
    };

    /** 回调接口里我们关心的方法名(参数一律按"一个引用类型"处理) */
    public static final String[] LISTENER_METHODS = {
            "syncBtMusicInfo",
            "onPlaybackStateChanged",
            "onTrackProgress",
            "onModeChanged",
            "syncBtMusicProtocolState",
            "syncAudioWarningInfo",
    };

    /** 注册/注销监听的方法名(在管理器接口上调用) */
    public static final String METHOD_REGISTER = "registerBTMusicListener";
    public static final String METHOD_UNREGISTER = "unregisterBTMusicListener";

    // ======================================================================
    //  三、行为开关
    // ======================================================================

    /** 服务启动后自动跑一次"逐个调用 + 记录原始结果", 这是判断链路是否通的主要证据 */
    public static final boolean SELF_TEST_ON_START = true;

    /** 轮询兜底间隔(毫秒)。回调没数据时靠它拿数据; 有回调时降到 3 倍频 */
    public static final long POLL_INTERVAL_MS = 1000L;

    /** 连续多久没收到任何回调, 就认为"回调通道不可用", 回到纯轮询 */
    public static final long CALLBACK_SILENCE_MS = 3000L;

    /** 界面/悬浮窗刷新节流 */
    public static final long UI_THROTTLE_MS = 300L;

    /** 日志文件是否立即 flush(车机可能随时断电) */
    public static final boolean FLUSH_EVERY_LINE = true;

    /** 每次 SDK 调用是否都写一行日志(排查期打开; 正常运行会很啰嗦) */
    public static final boolean LOG_EVERY_CALL = true;

    /** UI 列表保持的条数 */
    public static final int UI_LIST_LIMIT = 300;

    // ======================================================================
    //  四、悬浮窗
    // ======================================================================

    /**
     * 悬浮窗类型。
     * API 19 老车机只能用 TYPE_PHONE(2002); API 26+ 必须换成 2038, 否则被拒。
     */
    public static int overlayType() {
        return android.os.Build.VERSION.SDK_INT >= 26 ? 2038 : 2002;
    }

    public static String overlayTypeName() {
        return overlayType() == 2002 ? "TYPE_PHONE(2002)" : "TYPE_APPLICATION_OVERLAY(2038)";
    }

    public static String deviceInfo() {
        return "Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")"
                + " / 厂商=" + Build.MANUFACTURER
                + " / 型号=" + Build.MODEL
                + " / 设备=" + Build.DEVICE
                + " / 版本号=" + Build.DISPLAY;
    }
}
