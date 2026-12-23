package com.btprobe.desktop;

import android.app.Application;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

/**
 * 极简 Application: 全局 Context + 主线程 Handler。
 * 不引任何第三方 SDK —— 老车机上东西越少越稳。
 */
public class App extends Application {

    private static Context sAppContext;
    private static Handler sMain;

    @Override
    public void onCreate() {
        super.onCreate();
        sAppContext = this;
        sMain = new Handler(Looper.getMainLooper());
        // 尽早把日志系统拉起来, 后续所有调用都能落到文件
        XLog.start();
    }

    public static Context ctx() {
        return sAppContext;
    }

    public static Handler main() {
        if (sMain == null) {
            sMain = new Handler(Looper.getMainLooper());
        }
        return sMain;
    }

    public static void toast(final String msg) {
        main().post(new Runnable() {
            @Override
            public void run() {
                try {
                    Toast.makeText(sAppContext, msg, Toast.LENGTH_SHORT).show();
                } catch (Throwable ignored) {
                }
            }
        });
    }
}
