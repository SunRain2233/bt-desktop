import com.btprobe.desktop.LrcManager;

import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 匹配引擎回归测试（纯 JVM，不需要车机）。
 *
 * 用 Unsafe 分配 LrcManager 实例，直接调用真实的 match()/isNonLyric()/isCreditWord()，
 * 覆盖日志里出现过的几类真实场景。
 */
public class MatchRegression {

    private static int passed;
    private static int failed;
    private static final StringBuilder LOG = new StringBuilder();

    public static void main(String[] args) throws Exception {
        Class<?> uc = Class.forName("sun.misc.Unsafe");
        Field uf = uc.getDeclaredField("theUnsafe");
        uf.setAccessible(true);
        Object unsafe = uf.get(null);
        Method alloc = uc.getMethod("allocateInstance", Class.class);

        // ---------- 1. 千古: 一半句 + 后半句 ----------
        LrcManager m = newLib(unsafe, alloc, Arrays.asList(
                "夏蝉冬雪 不过轮回一瞥",
                "悟道修炼不问一生缘劫",
                "白纸画卷",
                "寥寥几笔绘江湖深浅",
                "难绘你不染纤尘的容颜",
                "夜不成眠心还为谁萦牵", "灯火竹帘梦里随风摇曳"));
        expect(m, "寥寥几笔绘江湖深浅", "难绘你不染纤尘的容颜", "整句推进");
        expect(m, "难绘你", "夜不成眠心还为谁萦牵", "前半句吸附(不掉位)");
        expect(m, "不染纤尘的容颜", "夜不成眠心还为谁萦牵", "后半句吸附(同位置)");
        expect(m, "夜不成眠", "灯火竹帘梦里随风摇曳", "再次前半句吸附");

        // ---------- 2. 重复尾行不能自我预告 ----------
        LrcManager m2 = newLib(unsafe, alloc, Arrays.asList(
                "若流芳千古", "也不悔做你的信徒", "也不悔做你的信徒"));
        LrcManager.Match r2 = m2.match("也不悔做你的信徒");
        check(r2.matched, "重复尾行: 应命中");
        check(!"也不悔做你的信徒".equals(r2.next1), "重复尾行: next1 不能等于当前句");

        // ---------- 3. 单字/双字歌词 ----------
        LrcManager m3 = newLib(unsafe, alloc, Arrays.asList(
                "第一句歌词内容", "啊", "第三句歌词内容"));
        m3.match("第一句歌词内容");                       // 先建立位置
        LrcManager.Match r3 = m3.match("啊");
        check(r3.matched, "单字歌词: 已建立位置时命中");
        LrcManager m4 = newLib(unsafe, alloc, Arrays.asList("第一句歌词内容", "啊"));
        LrcManager.Match r4 = m4.match("啊");
        check(!r4.matched, "单字歌词: 未建立位置时不乱配");

        // ---------- 4. 非歌词过滤 ----------
        check(LrcManager.isNonLyric("「版权所有未经许可请勿使用」"), "版权提示应过滤");
        check(LrcManager.isNonLyric("作词: 海伦"), "作词应过滤");
        check(LrcManager.isNonLyric("出品: 联合互娱(北京)文化有限公司"), "出品应过滤");
        check(!LrcManager.isNonLyric("我醉提酒游寒山 霜华满天"), "正常歌词不应过滤");
        check(!LrcManager.isNonLyric("我说：走吧"), "带冒号的歌词不应过滤");
        check(LrcManager.isCreditWord("作词") && LrcManager.isCreditWord("词"),
                "isCreditWord: 作词/词");
        check(!LrcManager.isCreditWord("男") && !LrcManager.isCreditWord("合"),
                "isCreditWord: 角色不算制作信息");

        // ---------- 5. 副歌重复不应跳段 ----------
        LrcManager m5 = newLib(unsafe, alloc, Arrays.asList(
                "A段第一句", "副歌第一句", "副歌第二句", "B段第一句", "副歌第一句", "副歌第二句"));
        expect(m5, "副歌第一句", "副歌第二句", "副歌首次");
        expect(m5, "副歌第二句", "B段第一句", "副歌后推进");
        expect(m5, "B段第一句", "副歌第一句", "进入B段");
        expect(m5, "副歌第一句", "副歌第二句", "副歌第二次(不跳段)");

        // ---------- 6. 空格/标点差异 ----------
        LrcManager m6 = newLib(unsafe, alloc, Arrays.asList("我说 走吧", "下一句内容"));
        LrcManager.Match r6 = m6.match("我说：走吧");
        check(r6.matched, "标点空格差异应命中");

        LOG.append("\n通过 ").append(passed).append(" 项, 失败 ").append(failed).append(" 项\n");
        Writer w = new OutputStreamWriter(new FileOutputStream("match_regression.txt"),
                Charset.forName("UTF-8"));
        w.write(LOG.toString());
        w.close();
        if (failed > 0) {
            System.exit(1);
        }
    }

    private static LrcManager newLib(Object unsafe, Method alloc, List<String> lines)
            throws Exception {
        LrcManager m = (LrcManager) alloc.invoke(unsafe, LrcManager.class);
        Field cf = LrcManager.class.getDeclaredField("currentLines");
        cf.setAccessible(true);
        cf.set(m, new ArrayList<String>(lines));
        Field lf = LrcManager.class.getDeclaredField("lastMatched");
        lf.setAccessible(true);
        lf.set(m, 0);
        return m;
    }

    private static void expect(LrcManager m, String pushed, String wantNext, String name) {
        LrcManager.Match r = m.match(pushed);
        if (!r.matched) {
            check(false, name + " (未命中)");
            return;
        }
        check(wantNext.equals(r.next1), name + " (next1=" + r.next1 + ")");
    }

    private static void check(boolean cond, String name) {
        if (cond) {
            passed++;
            LOG.append("[PASS] ").append(name).append("\n");
        } else {
            failed++;
            LOG.append("[FAIL] ").append(name).append("\n");
        }
    }
}
