package com.btprobe.desktop;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

/**
 * 把「接口对象」和「真正的 Binder」组装在一起。
 *
 * <h3>为什么需要这个组装</h3>
 * 车机服务的注册接口签名是 {@code registerBTMusicListener(IBTMusicListener)}:
 * <ul>
 *   <li>参数必须 <b>是 IBTMusicListener 类型</b>, 否则反射调用直接 IllegalArgumentException;</li>
 *   <li>但服务端真正要用来回推数据的, 是这个对象的 {@code asBinder()} 返回的 {@link android.os.IBinder};</li>
 *   <li>而 {@code java.lang.reflect.Proxy} 不是 Binder, {@code asBinder()} 只能返回 null
 *       —— 这就是 v2.2 收不到数据的根本原因。</li>
 * </ul>
 *
 * <p>解法: 用一个 Proxy 实现接口来"骗过"参数类型检查, 但把 {@code asBinder()} 转发给
 * 一个<b>真实的 {@link BtMusicCallback} Binder</b>。服务端注册的是真 Binder, 数据自然能落地。
 *
 * <p>这个组合在 Android 4.4~13 上都成立, 因为 AIDL 回调只依赖
 * {@code IInterface.asBinder()} + {@code IBinder.transact()} 这两个契约。
 */
final class ListenerAssembler {

    private static final String TAG = "ListenerAssembler";

    private ListenerAssembler() {
    }

    /**
     * @param listenerClass 运行时从 autosdk.jar 拿到的 IBTMusicListener 接口
     * @param binder        真正承载回调的 Binder
     * @return 可直接传给 registerBTMusicListener 的对象; 失败返回 null
     */
    static Object assemble(Class<?> listenerClass, final BtMusicCallback binder) {
        if (listenerClass == null || !listenerClass.isInterface() || binder == null) {
            return null;
        }
        final List<String> seen = new ArrayList<String>();
        InvocationHandler h = new InvocationHandler() {
            @Override
            public Object invoke(Object proxy, Method method, Object[] args) {
                String name = method.getName();
                Class<?> rt = method.getReturnType();

                if ("asBinder".equals(name) && args == null || (args != null && args.length == 0)
                        && "asBinder".equals(name)) {
                    XLog.i(TAG, "asBinder() 被调用 -> 返回真实 Binder " + binder.getClass().getName());
                    return binder;
                }
                if ("toString".equals(name)) {
                    return "IBTMusicListener(local binder)";
                }
                if ("hashCode".equals(name)) {
                    return System.identityHashCode(proxy);
                }
                if ("equals".equals(name)) {
                    return proxy == (args != null && args.length > 0 ? args[0] : null);
                }

                // 本地进程内被直接调用的情况(理论上不会发生, 记录一下便于排查)
                if (seen.size() < 50) {
                    seen.add(name);
                    XLog.w(TAG, "接口方法被本地直接调用(预期不该发生): " + name);
                }
                return defaultValue(rt);
            }
        };
        try {
            Object proxy = Proxy.newProxyInstance(
                    listenerClass.getClassLoader(), new Class<?>[]{listenerClass}, h);
            XLog.i(TAG, "监听器组装完成: Proxy(IBTMusicListener) + " + binder.getClass().getSimpleName());
            return proxy;
        } catch (Throwable t) {
            XLog.e(TAG, "组装监听器失败", t);
            return null;
        }
    }

    private static Object defaultValue(Class<?> rt) {
        if (rt == void.class) {
            return null;
        }
        if (rt == boolean.class) {
            return Boolean.FALSE;
        }
        if (rt == int.class) {
            return Integer.valueOf(0);
        }
        if (rt == long.class) {
            return Long.valueOf(0L);
        }
        if (rt == float.class) {
            return Float.valueOf(0f);
        }
        if (rt == double.class) {
            return Double.valueOf(0d);
        }
        if (rt == short.class) {
            return Short.valueOf((short) 0);
        }
        if (rt == byte.class) {
            return Byte.valueOf((byte) 0);
        }
        if (rt == char.class) {
            return Character.valueOf('\0');
        }
        return null;
    }
}
