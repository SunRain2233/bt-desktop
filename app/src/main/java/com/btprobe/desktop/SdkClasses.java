package com.btprobe.desktop;

/**
 * 从车机固件 <code>system/framework/autosdk.jar</code> 的 classes.dex 里提取出来的类清单。
 *
 * <p>用途: 诊断时逐个 {@link Class#forName(String)} 试一遍, 就能明确回答
 * "第三方 App 到底能不能加载 HSAE AutoSDK 的类", 而不是简单一句"加载失败"。
 *
 * <p>清单来源: 对 autosdk.jar 的 classes.dex 做 class_defs 扫描得到的 122 个 Lcom/hsae/...; 描述符,
 * 这里列出与蓝牙音乐链路相关的那些。
 */
final class SdkClasses {

    private SdkClasses() {
    }

    /** 按重要性排序: 前几个是核心链路, 后面是辅助 */
    static final String[] IMPORTANT = {
            "com.hsae.autosdk.bt.music.IBTMusicManager",
            "com.hsae.autosdk.bt.music.IBTMusicListener",
            "com.hsae.autosdk.bt.music.BTMusicInfo",
            "com.hsae.autosdk.bt.music.BTMusicProxy",
            "com.hsae.autosdk.bt.music.IBTMusicManager$Stub",
            "com.hsae.autosdk.bt.music.IBTMusicListener$Stub",
            "com.hsae.autosdk.server.IServer",
            "com.hsae.autosdk.source.ISource",
            "com.hsae.autosdk.os.ISoc",
            "com.hsae.autosdk.hmi.IHmi",
    };

    /** 已知的厂商服务 action(取自各 APK 的 manifest) */
    static final String[] SERVICE_ACTIONS = {
            "com.hsae.auto.BT_MUSIC_SERVICE",
            "com.hsae.auto.BT_SERVICE",
            "com.hsae.auto.AUTO_CORE_SERVICE",
            "com.hsae.auto.SERVER_SERVICE",
    };

    /** 供界面/日志显示 */
    static String dump() {
        StringBuilder sb = new StringBuilder();
        int ok = 0;
        for (int i = 0; i < IMPORTANT.length; i++) {
            boolean loaded;
            String note = "";
            try {
                Class<?> c = Class.forName(IMPORTANT[i]);
                loaded = true;
                note = " " + c.getSimpleName();
            } catch (Throwable t) {
                loaded = false;
                note = " " + t.getClass().getSimpleName();
            }
            if (loaded) {
                ok++;
            }
            sb.append(loaded ? "✔ " : "✘ ").append(IMPORTANT[i]).append(note).append('\n');
        }
        sb.append("合计: ").append(ok).append('/').append(IMPORTANT.length).append(" 个类可加载");
        return sb.toString();
    }
}
