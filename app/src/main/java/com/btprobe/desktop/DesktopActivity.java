package com.btprobe.desktop;

import android.animation.Animator;
import android.os.SystemClock;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.view.animation.DecelerateInterpolator;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 车机桌面 v2.0 —— CarPlay 式空间结构。
 *
 * <pre>
 * ┌────┬──────────────────────────────────────────────────────┐
 * │09:41│ 周传雄、陆虎 · 雪落下的声音            [⚙ 设置]      │
 * │10月 │              明明 话那么寒心          (35% 透明)     │
 * │────│              假装 那只是叮咛          (50%)          │
 * │ ♪  │              泪尽 也不能相信          (70%)          │
 * │    │   我慢慢地听 雪落下的声音   ← 当前句(高亮/加粗)       │
 * │[1] │                                                      │
 * │[2] │           (◀)      (▶)      (▶|)                    │
 * │[3] │                                                      │
 * │ ⋮⋮ │                                                      │
 * └────┴──────────────────────────────────────────────────────┘
 *  82dp                     主舞台
 * </pre>
 */
public class DesktopActivity extends Activity {

    private static final int SLOTS = 4;
    /** 唯一对外联系方式 */
    private static final String ABOUT_EMAIL = "DeepSleep8@qq.com";
    private static final long CLOCK_MS = 1000L;
    private static final long LYRIC_MS = 300L;

    private final Handler handler = new Handler(Looper.getMainLooper());

    /** 进度条每秒走一格: 只有在前台且正在播放时才跑 */
    private final Runnable progressTask = new Runnable() {
        @Override
        public void run() {
            updatePlaybackProgress(ProbeService.progressRatio());
            handler.postDelayed(this, 1000L);
        }
    };
    private final SimpleDateFormat TIME_FMT = new SimpleDateFormat("HH:mm", Locale.getDefault());
    private final SimpleDateFormat DATE_FMT = new SimpleDateFormat("M月d日", Locale.getDefault());
    private final SimpleDateFormat WEEK_FMT = new SimpleDateFormat("EEE", Locale.getDefault());

    private FrameLayout root;
    private View dimmer;
    private FrameLayout settingsPanel;
    /** 380dp 的那块抽屉本体(动画作用在它身上, 不是遮罩) */
    private FrameLayout settingsDrawer;
    private ValueAnimator shadeAnim;
    /** 每次开合递增: 用来忽略被新请求取代的旧动画回调 */
    private int settingsAnimSeq;
    private boolean hwLogged;
    private FrameLayout debugDrawer;

    // Dock
    private TextView tvClock;
    private TextView tvDate;
    private TextView tvWeek;
    private View btnLyrics;
    private View btnDrawer;
    private final LinearLayout[] slotBox = new LinearLayout[SLOTS];
    private final ImageView[] slotIcon = new ImageView[SLOTS];

    // 舞台
    private View pageLyrics;
    private View pageApps;
    /** 舞台容器, 取自它的高度做滑动距离 */
    private View stageView;
    /** 舞台正在滑动: 期间暂停歌词刷新, 避免软件层反复重建 */
    private boolean pageAnimating;
    /** 舞台切换的动画序号: 旧动画的结束回调一律丢弃 */
    private int pageAnimSeq;

    // ---- 抽屉跟手滑动 ----
    private FrameLayout pagerOverlay;
    private ImageView pagerA;
    private ImageView pagerB;
    private Bitmap pagerBmpA;
    private Bitmap pagerBmpB;
    private int pagerWidth;
    /** 相邻页在拖动的哪一侧: -1=右(下一页), +1=左(上一页), 0=没有相邻页 */
    private int pagerDir;
    private boolean pagerDragging;
    /** 松手吸附的目标页, 触摸打断时用它落位 */
    private int pagerPendingTarget;

    // 应用列表缓存: 切页时不再重新枚举安装包(那是十几~几十毫秒的同步操作,
    // 正好压在"切到抽屉"的动画第一帧上, 实测只有 21fps)
    private boolean appListLoaded;
    private boolean appListSystemLoaded;
    private TextView tvSongInfo;
    private TextView tvHist3;
    private TextView tvHist2;
    private TextView tvHist1;
    private TextView tvCur;
    private TextView tvNext1;
    private TextView tvNext2;
    private final List<AppItem> appItems = new ArrayList<AppItem>();
    private boolean systemMode;
    private static final int COLS = 4;
    private static final int ROWS = 3;
    private static final int PER_PAGE = COLS * ROWS;
    private final LinearLayout[] cellBox = new LinearLayout[PER_PAGE];
    private final ImageView[] cellIcon = new ImageView[PER_PAGE];
    private final TextView[] cellLabel = new TextView[PER_PAGE];
    private int appPage;
    private int appPageCount = 1;
    private boolean showHidden;
    private TextView pageLabel;
    private TextView btnPrevPage;
    private TextView btnNextPage;
    private SwipeGrid swipeGrid;

    // 设置面板
    private final List<TextView> fontButtons = new ArrayList<TextView>();
    private final List<View> colorButtons = new ArrayList<View>();
    private final List<TextView> histButtons = new ArrayList<TextView>();
    private TextView btnAlignCenter;
    private TextView btnAlignLeft;
    private final List<TextView> dimButtons = new ArrayList<TextView>();

    // 调试面板
    private TextView debugText;

    private View pageSetLyric;
    private View pageSetOverlay;
    private View pageSetSystem;
    private int settingsTabIndex;
    private final List<TextView> tabViews = new ArrayList<TextView>();
    private final List<TextView> overlayModeButtons = new ArrayList<TextView>();
    private TextView btnLock;
    private final List<View> ovColorButtons = new ArrayList<View>();
    private final List<TextView> ovHistButtons = new ArrayList<TextView>();
    private final List<TextView> ovPreviewButtons = new ArrayList<TextView>();
    private TextView btnOvAlignCenter;
    private TextView btnOvAlignLeft;
    private final List<TextView> previewButtons = new ArrayList<TextView>();
    private TextView btnSettingsTop;
    private SeekBar seekOvFont;
    private SeekBar seekOvAlpha;
    private SeekBar seekOvWidth;
    private TextView valOvFont;
    private TextView valOvAlpha;
    private TextView valOvWidth;

    private boolean showLyricPage = true;
    private boolean playIconIsPause;
    private String lastLyricKey = "";

    private final Runnable clockTask = new Runnable() {
        @Override
        public void run() {
            updateClock();
            handler.postDelayed(this, CLOCK_MS);
        }
    };

    private ImageView playButton;
    private TextView playLabel;
    /** 分割线上的进度光条: 用 scaleX 推进, 不改 LayoutParams */
    /** 上一次渲染的当前句/预告句, 用来判断"整行推进"还是"半句原地更新" */
    private String lastCurrText = "";
    private String lastNext1Text = "";

    private View progressFill;
    private float progressShown = -1f;
    private int progressColor;

    private final Runnable lyricTask = new Runnable() {
        @Override
        public void run() {
            syncLyric();
            handler.postDelayed(this, LYRIC_MS);
        }
    };

    // ==================================================================
    //  生命周期
    // ==================================================================

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            setContentView(buildUi());
            initDefaults();
            startLyricService();
            applyAllPrefs();
            switchPage(true);
            handler.post(clockTask);
            handler.post(lyricTask);
            // 空闲时先把应用列表扫出来: 第一次切到抽屉就不会卡在枚举上
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (!appListLoaded) {
                        loadApps(systemMode, true, false);
                    }
                }
            }, 2500);
        } catch (Throwable t) {
            launchFactoryHome();
            finish();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 只打印一次: 用来判断这块屏做位移/缩放动画到底有没有 GPU 合成
        if (!hwLogged) {
            hwLogged = true;
            // ★ 必须等窗口真正 attach 之后再问。
            //   onResume 返回前 decorView 还没 addView, 此时 isHardwareAccelerated()
            //   一律是 false —— 之前就是在这里测的, 结论完全不可信。
            getWindow().getDecorView().post(new Runnable() {
                @Override
                public void run() {
                    try {
                        boolean hw = getWindow().getDecorView().isHardwareAccelerated();
                        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
                        String gl = "?";
                        try {
                            android.app.ActivityManager am =
                                    (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
                            int v = am.getDeviceConfigurationInfo().reqGlEsVersion;
                            gl = ((v >> 16) & 0xFFFF) + "." + (v & 0xFFFF);
                        } catch (Throwable ignored) {
                        }
                        XLog.i("DesktopActivity", "桌面硬件加速 = " + hw + "   GLES = " + gl
                                + "   屏幕 " + dm.widthPixels + "x" + dm.heightPixels
                                + "@" + dm.density);
                    } catch (Throwable t) {
                        XLog.w("DesktopActivity", "硬件加速探测失败: " + t);
                    }
                }
            });
        }
        // 兜底: 回到桌面时如果面板是关的, 右上角按钮必须可见(防止任何路径漏恢复)
        if (settingsPanel != null && settingsPanel.getVisibility() != View.VISIBLE
                && btnSettingsTop != null) {
            btnSettingsTop.setVisibility(View.VISIBLE);
        }
        // ★ v4.2 修复: 上次补丁漏了这行 —— 从别的应用回到桌面时
        //   "自动接力"模式收不回悬浮窗, 就是因为这里没重新判定。
        applyOverlayPolicy(true);
        refreshDockSlots();
        applyAllPrefs();
        syncLyric();
        handler.removeCallbacks(clockTask);
        handler.removeCallbacks(lyricTask);
        handler.post(clockTask);
        handler.post(lyricTask);
        handler.removeCallbacks(progressTask);
        handler.postDelayed(progressTask, 1000L);
    }

    @Override
    protected void onPause() {
        applyOverlayPolicy(false);
        handler.removeCallbacks(clockTask);
        handler.removeCallbacks(lyricTask);
        handler.removeCallbacks(progressTask);
        super.onPause();
    }

    @Override
    public void onBackPressed() {
        if (debugDrawer != null && debugDrawer.getVisibility() == View.VISIBLE) {
            debugDrawer.setVisibility(View.GONE);
            return;
        }
        if (settingsPanel != null && settingsPanel.getVisibility() == View.VISIBLE) {
            setSettingsVisible(false);
            return;
        }
        if (!showLyricPage) {
            switchPage(true);
        }
    }

    // ==================================================================
    //  歌词服务 / 悬浮窗策略
    // ==================================================================

    private void startLyricService() {
        try {
            Intent i = new Intent(this, ProbeService.class);
            i.setAction(ProbeService.ACTION_START);
            startService(i);
        } catch (Throwable t) {
            toast("歌词服务启动失败: " + t);
        }
    }

    /** 按 Prefs 的悬浮窗模式决定显示/隐藏 */
    private void applyOverlayPolicy(boolean foreground) {
        ProbeService svc = ProbeService.instance();
        if (svc == null) {
            return;
        }
        int mode = Prefs.overlayMode();
        boolean show;
        if (mode == Prefs.OV_OFF) {
            show = false;
        } else if (mode == Prefs.OV_ALWAYS) {
            show = true;
        } else {
            show = !foreground;
        }
        if (show) {
            svc.showOverlay();
        } else {
            svc.hideOverlay();
        }
    }

    private void applyOverlayDisplay() {
        ProbeService svc = ProbeService.instance();
        if (svc != null) {
            svc.applyOverlayDisplay();
        }
    }

    private void refreshOverlayValues() {
        if (seekOvFont == null) {
            return;
        }
        seekOvFont.setProgress(DisplayPrefs.fontPercent());
        valOvFont.setText(DisplayPrefs.fontSp() + "sp");
        seekOvAlpha.setProgress(DisplayPrefs.alphaPercent());
        valOvAlpha.setText((DisplayPrefs.bgAlpha() * 100 / 255) + "%");
        seekOvWidth.setProgress(DisplayPrefs.widthPercentSlider());
        valOvWidth.setText(DisplayPrefs.widthPercent() + "%");
    }

    private void syncLyric() {
        if (pageAnimating) {
            return;               // 舞台滑动中, 别让文字刷新把软件层重新渲染
        }
        if (tvCur == null) {
            return;
        }
        // 播放中显示"暂停"图标+文字, 暂停显示"播放"
        if (playButton != null) {
            boolean playing = ProbeService.isPlaying();
            if (playing != playIconIsPause) {
                playIconIsPause = playing;
                playButton.setImageDrawable(new MediaIconDrawable(
                        playing ? MediaIconDrawable.PAUSE : MediaIconDrawable.PLAY, 0xFF38BDF8));
                if (playLabel != null) {
                    playLabel.setText(playing ? "暂停" : "播放");
                }
            }
        }

        // 进度条每 tick 都要更新, 不能放到底下那个"文字没变就 return"的后面
        updatePlaybackProgress(ProbeService.progressRatio());

        String cur = ProbeService.currentLine();
        String song = ProbeService.songInfo();
        boolean conn = ProbeService.isAnwConnected();
        boolean running = ProbeService.isRunning();
        List<String> hist = ProbeService.lineHistory();

        String key = cur + "|" + song + "|" + conn + "|" + running + "|" + hist.size()
                + "|" + Prefs.historyLines() + "|" + ProbeService.isPlaying();
        if (key.equals(lastLyricKey)) {
            return;
        }
        lastLyricKey = key;

        String h1 = hist.size() >= 2 ? hist.get(hist.size() - 2) : "";
        String h2 = hist.size() >= 3 ? hist.get(hist.size() - 3) : "";
        String h3 = hist.size() >= 4 ? hist.get(hist.size() - 4) : "";

        if (cur != null && cur.length() > 0) {
            setTextIfChanged(tvCur, cur);
        } else if (!running) {
            setTextIfChanged(tvCur, "歌词服务未运行");
        } else if (!conn) {
            setTextIfChanged(tvCur, "蓝牙未连接");
        } else {
            setTextIfChanged(tvCur, "等待蓝牙音乐播放...");
        }
        // ★ v3.1 核心修复: lyricLine() 创建时是 INVISIBLE,
        //   这里以前只 setText 没恢复可见 —— 于是"当前正在唱的那句"永远不显示,
        //   屏幕上只剩三行历史歌词。
        tvCur.setVisibility(View.VISIBLE);

        setLine(tvHist1, h1, 1);
        setLine(tvHist2, h2, 2);
        setLine(tvHist3, h3, 3);

        // 在线词库的预告: 按"预告行数"档位决定显示几条
        int pv = Prefs.previewLines();
        String next1Text = pv >= 1 ? ProbeService.nextLine1() : "";
        setNextLine(tvNext1, next1Text);
        setNextLine(tvNext2, pv >= 2 ? ProbeService.nextLine2() : "");

        // ---- 歌词切换动效 ----
        // 只有"整行真的往前推了一格"才滚动: 新的一句能对上旧的历史首行。
        // 蓝牙把一句拆成前后半句推过来时, 历史不变, 只让当前句淡一下。
        String curNow = cur == null ? "" : cur;
        String prevCur = lastCurrText == null ? "" : lastCurrText;
        if (curNow.length() > 0 && prevCur.length() > 0 && !curNow.equals(prevCur)
                && Prefs.lyricScrollAnim() && showLyricPage && !pageAnimating) {
            boolean advanced = h1 != null && h1.equals(prevCur);
            if (advanced) {
                animateLyricAdvance();
            } else {
                fadeCurrentOnly();
            }
        }
        lastCurrText = curNow;
        lastNext1Text = next1Text == null ? "" : next1Text;

        if (song != null && song.length() > 0) {
            setTextIfChanged(tvSongInfo,
                    ProbeService.lrcSynced() ? (song + "  · 词库已同步") : song);
        } else if (conn) {
            setTextIfChanged(tvSongInfo, "蓝牙已连接 · 等待曲目信息");
        } else {
            setTextIfChanged(tvSongInfo, "未连接蓝牙");
        }
    }

    /** 预告行: 有内容才显示 */
    /** 只在文字真的变了才 setText —— 相同文本也会触发 TextView 的重新排版判定 */
    /**
     * 整行推进时的"上滚 + 当前句放大"。
     *
     * <p>不做真正的滚动列表: 六个槽位的文字已经换好了, 这里只是把每个槽位
     * <b>先摆到下一格的位置</b>(translationY = 单步高度、并带上一格的字号比例),
     * 再让它们一起归位 —— 视觉上就是整块歌词往上滚了一行。
     *
     * <p>全程只动 translationY / scale / alpha, 不碰 textSize 和 LayoutParams,
     * 所以 240ms 里一次 requestLayout 都不会发生。
     */
    private void animateLyricAdvance() {
        View[] slots = {tvHist3, tvHist2, tvHist1, tvCur, tvNext1, tvNext2};
        for (int i = 0; i < slots.length; i++) {
            if (slots[i] == null) {
                continue;
            }
            slots[i].animate().cancel();
            // 上一次被打断的槽位可能停在半途, 先归零, 免得下次显示时带着残留缩放
            if (slots[i].getVisibility() != View.VISIBLE) {
                slots[i].setTranslationY(0f);
                slots[i].setScaleX(1f);
                slots[i].setScaleY(1f);
            }
        }

        // 单步高度: 优先取相邻可见行的实际间距
        float stepY = 0f;
        if (tvCur != null && tvNext1 != null && tvNext1.getVisibility() == View.VISIBLE) {
            stepY = tvNext1.getTop() - tvCur.getTop();
        } else if (tvCur != null && tvHist1 != null && tvHist1.getVisibility() == View.VISIBLE) {
            stepY = tvCur.getTop() - tvHist1.getTop();
        }
        if (stepY <= 0f) {
            stepY = tvCur != null && tvCur.getHeight() > 0
                    ? tvCur.getHeight() : Ui.dp(this, 48);
        }

        boolean left = Prefs.alignLeft();
        float curSize = 72f;
        // 当前句: 从"下一句"的字号滑上来并放大
        animateSlot(tvCur, stepY, 0.62f, 0.55f, 1f, left);
        // 前一句: 从"当前句"的字号回缩变暗
        animateSlot(tvHist1, stepY, 1.40f, 1f, 1f, left);
        animateSlot(tvHist2, stepY, 1.10f, 1f, 1f, left);
        animateSlot(tvHist3, stepY, 1.10f, 1f, 1f, left);
        // 预告: 各自往上挪一格
        animateSlot(tvNext1, stepY, 1.00f, 0.38f, 0.55f, left);
        animateSlot(tvNext2, stepY, 1.00f, 0f, 0.38f, left);
    }

    private void animateSlot(View v, float stepY, float startScale,
                             float startAlpha, float endAlpha, boolean left) {
        if (v == null || v.getVisibility() != View.VISIBLE || v.getHeight() <= 0) {
            return;
        }
        v.setPivotY(v.getHeight() * 0.5f);
        v.setPivotX(left ? 0f : v.getWidth() * 0.5f);
        v.setTranslationY(stepY);
        v.setScaleX(startScale);
        v.setScaleY(startScale);
        v.setAlpha(startAlpha);
        v.animate()
                .translationY(0f)
                .scaleX(1f)
                .scaleY(1f)
                .alpha(endAlpha)
                .setDuration(240)
                .setInterpolator(new DecelerateInterpolator(2.0f))
                .start();
    }

    /** 半句更新(蓝牙把一句拆开推): 只让当前句淡一下, 绝不滚动邻行 */
    private void fadeCurrentOnly() {
        if (tvCur == null || tvCur.getVisibility() != View.VISIBLE) {
            return;
        }
        tvCur.animate().cancel();
        tvCur.setAlpha(0.45f);
        tvCur.animate().alpha(1f)
                .setDuration(160)
                .setInterpolator(new DecelerateInterpolator(2.0f))
                .start();
    }

    /**
     * 推进进度光条。
     *
     * <p>直接 setScaleX: 每 300ms 刷一次, 再叠动画只会自己打自己。
     * 比例无效(未知/-1)时退回 0, 分割线就还是原来那条暗灰细线。
     */
    private void updatePlaybackProgress(float ratio) {
        if (progressFill == null) {
            return;
        }
        float r = ratio;
        if (r < 0f || Float.isNaN(r)) {
            r = 0f;
        } else if (r > 1f) {
            r = 1f;
        }
        // 主题色变了就跟着换(一次 int 比较, 很便宜)
        int want = Prefs.lyricColor();
        if (want != progressColor) {
            progressColor = want;
            progressFill.setBackgroundColor(want);
        }
        if (Math.abs(r - progressShown) < 0.002f) {
            return;
        }
        progressShown = r;
        progressFill.setScaleX(r);
    }

    private void setTextIfChanged(TextView tv, String text) {
        if (tv == null) {
            return;
        }
        String s = text == null ? "" : text;
        CharSequence old = tv.getText();
        if (old != null && s.contentEquals(old)) {
            return;
        }
        tv.setText(s);
    }

    private void setNextLine(TextView tv, String text) {
        if (tv == null) {
            return;
        }
        setTextIfChanged(tv, text);
        tv.setVisibility(text == null || text.length() == 0 ? View.GONE : View.VISIBLE);
    }

    /** 历史行: 受"历史行数"设置与文本是否为空双重控制 */
    private void setLine(TextView tv, String text, int level) {
        if (tv == null) {
            return;
        }
        setTextIfChanged(tv, text);
        boolean show = text != null && text.length() > 0 && Prefs.historyLines() >= level;
        // 用 GONE 而不是 INVISIBLE: INVISIBLE 仍然占位, 会让歌词块上方多出一截空白,
        // 视觉上就是"上面留白比下面大"。
        tv.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    // ==================================================================
    //  UI 构建
    // ==================================================================

    private View buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Ui.BG_SCREEN);

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.HORIZONTAL);
        int pad = Ui.dp(this, 12);
        page.setPadding(pad, pad, pad, pad);

        page.addView(buildDock(), new LinearLayout.LayoutParams(
                Ui.dp(this, 88), LinearLayout.LayoutParams.MATCH_PARENT));

        FrameLayout stage = new FrameLayout(this);
        stageView = stage;
        LinearLayout.LayoutParams stageLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
        stageLp.leftMargin = Ui.dp(this, 12);
        page.addView(stage, stageLp);

        pageLyrics = buildLyricPage();
        pageApps = buildAppsPage();
        stage.addView(pageLyrics, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        stage.addView(pageApps, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // ★ 用 INVISIBLE 而不是 GONE: 两页都参与布局, 切页时 0 次 requestLayout,
        //   省掉首帧的全树 measure/layout。INVISIBLE 不绘制、也不接收触摸。
        pageApps.setVisibility(View.INVISIBLE);

        root.addView(page, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        dimmer = new View(this);
        dimmer.setBackgroundColor(Color.BLACK);
        dimmer.setClickable(false);
        dimmer.setFocusable(false);
        dimmer.setAlpha(0f);
        root.addView(dimmer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 设置面板 + 全屏遮罩: 点击遮罩空白处即可关闭
        FrameLayout scrim = new FrameLayout(this);
        scrim.setBackgroundColor(0x66000000);
        scrim.setVisibility(View.INVISIBLE);
        scrim.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setSettingsVisible(false);
            }
        });

        FrameLayout drawer = buildSettingsPanel();
        settingsDrawer = drawer;
        // 侧边栏内部必须吃掉点击, 否则点里面也会被遮罩关掉
        drawer.setClickable(true);
        FrameLayout.LayoutParams drawerLp = new FrameLayout.LayoutParams(
                Ui.dp(this, 380), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.RIGHT);
        scrim.addView(drawer, drawerLp);

        settingsPanel = scrim;
        root.addView(settingsPanel, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        debugDrawer = buildDebugDrawer();
        debugDrawer.setVisibility(View.GONE);
        root.addView(debugDrawer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        return root;
    }

    // ---------------- Dock ----------------

    private View buildDock() {
        LinearLayout dock = new LinearLayout(this);
        dock.setOrientation(LinearLayout.VERTICAL);
        dock.setBackgroundDrawable(Ui.cardBg(this));
        dock.setGravity(Gravity.CENTER_HORIZONTAL);
        int p = Ui.dp(this, 8);
        dock.setPadding(p, Ui.dp(this, 10), p, Ui.dp(this, 10));

        // 时间 / 日期 / 星期 —— 三行堆叠
        tvClock = Ui.text(this, "00:00", 24, Ui.TEXT_MAIN, true);
        tvClock.setGravity(Gravity.CENTER);
        dock.addView(tvClock, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        tvDate = Ui.text(this, "", 15, 0xFFA0AEC0, false);
        tvDate.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams dateLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dateLp.topMargin = Ui.dp(this, 6);
        dock.addView(tvDate, dateLp);

        tvWeek = Ui.text(this, "", 21, 0xFF8E9BB0, false);
        tvWeek.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams weekLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        weekLp.topMargin = Ui.dp(this, 2);
        dock.addView(tvWeek, weekLp);

        View divider = new View(this);
        divider.setBackgroundColor(Ui.PANEL_BORDER);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 1);
        divLp.topMargin = Ui.dp(this, 8);
        divLp.bottomMargin = Ui.dp(this, 8);
        dock.addView(divider, divLp);

        btnLyrics = dockButton("♪", 26);
        btnLyrics.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                switchPage(true);
            }
        });
        dock.addView(btnLyrics, dockButtonLp());

        dock.addView(dockShortDivider());

        dock.addView(new View(this), new LinearLayout.LayoutParams(1, 0, 1f));

        for (int i = 0; i < SLOTS; i++) {
            final int slot = i;
            LinearLayout box = new LinearLayout(this);
            box.setGravity(Gravity.CENTER);
            box.setBackgroundDrawable(Ui.cardBg(this));
            box.setClickable(true);
            box.setLongClickable(true);

            ImageView icon = new ImageView(this);
            int isz = Ui.dp(this, 34);
            icon.setLayoutParams(new LinearLayout.LayoutParams(isz, isz));
            icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
            box.addView(icon);

            box.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    onSlotClick(slot);
                }
            });
            box.setOnLongClickListener(new View.OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    showAppPicker(slot);
                    return true;
                }
            });

            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    Ui.dp(this, 60), Ui.dp(this, 60));
            blp.topMargin = Ui.dp(this, 14);
            dock.addView(box, blp);
            slotBox[i] = box;
            slotIcon[i] = icon;
        }

        dock.addView(new View(this), new LinearLayout.LayoutParams(1, 0, 1f));

        dock.addView(dockShortDivider());

        btnDrawer = dockButton(null, 24);
        ImageView dots = new ImageView(this);
        dots.setImageDrawable(new DotsDrawable(Color.WHITE));
        ((ViewGroup) btnDrawer).addView(dots, new FrameLayout.LayoutParams(
                Ui.dp(this, 22), Ui.dp(this, 22), Gravity.CENTER));
        btnDrawer.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                switchPage(!showLyricPage);
            }
        });
        dock.addView(btnDrawer, dockButtonLp());

        return dock;
    }

    /** Dock 里的短分割线: 34dp 宽, 居中, 上下各 8dp */
    private View dockShortDivider() {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.HORIZONTAL);
        wrap.setGravity(Gravity.CENTER_HORIZONTAL);
        wrap.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 8));
        View v = new View(this);
        v.setBackgroundColor(0xFF262B38);
        wrap.addView(v, new LinearLayout.LayoutParams(Ui.dp(this, 34), 1));
        return wrap;
    }

    private FrameLayout dockButton(String text, int textSp) {
        FrameLayout f = new FrameLayout(this);
        // Dock 按钮: 圆角矩形(与播控的正圆形成区分)
        f.setBackgroundDrawable(Ui.roundedSelector(this, 0xFF1E2330, 0xFF2C3347,
                18f, 0xFF2E3648));
        f.setClickable(true);
        if (text != null) {
            TextView t = Ui.text(this, text, textSp, Ui.TEXT_MAIN, true);
            t.setGravity(Gravity.CENTER);
            f.addView(t, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        return f;
    }

    private LinearLayout.LayoutParams dockButtonLp() {
        return new LinearLayout.LayoutParams(Ui.dp(this, 56), Ui.dp(this, 56));
    }

    // ---------------- 歌词页 ----------------

    private View buildLyricPage() {
        // 卡片本身 padding=0, 这样底部播控栏才能贴合卡片左右与底边
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundDrawable(Ui.cardBg(this));

        // ---------------- 上部内容区(带内边距) ----------------
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int p = Ui.dp(this, 26);
        content.setPadding(p, Ui.dp(this, 18), p, 0);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        tvSongInfo = Ui.text(this, "未连接蓝牙", 21, 0xFFE2E8F0, true);
        tvSongInfo.setSingleLine(true);
        tvSongInfo.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams songLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        songLp.rightMargin = Ui.dp(this, 16);
        top.addView(tvSongInfo, songLp);

        TextView btnSettings = Ui.pill(this, "⚙ 歌词与桌面设置", 14);
        btnSettingsTop = btnSettings;
        btnSettings.setPadding(Ui.dp(this, 16), Ui.dp(this, 8),
                Ui.dp(this, 16), Ui.dp(this, 8));
        btnSettings.setBackgroundDrawable(Ui.roundedSelector(this,
                0xFF1E2330, 0xFF2C3347, 18f, 0xFF2E3648));
        btnSettings.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setSettingsVisible(settingsPanel.getVisibility() != View.VISIBLE);
            }
        });
        top.addView(btnSettings);
        content.addView(top);

        LinearLayout lyricBox = new LinearLayout(this);
        lyricBox.setOrientation(LinearLayout.VERTICAL);
        lyricBox.setGravity(Gravity.CENTER);
        // 滚动动效里当前句会从下方放大滑入, 放大瞬间超出自身边界,
        // 必须让父容器不裁切, 否则会看到文字被切掉一条。
        lyricBox.setClipChildren(false);
        lyricBox.setClipToPadding(false);

        tvHist3 = lyricLine(20, 0x59FFFFFF, false);
        tvHist2 = lyricLine(22, 0x80FFFFFF, false);
        tvHist1 = lyricLine(24, 0xB3FFFFFF, false);
        lyricBox.addView(tvHist3, lineLp());
        lyricBox.addView(tvHist2, lineLp());
        lyricBox.addView(tvHist1, lineLp());

        tvCur = lyricLine(72, 0xFFFFFFFF, true);
        tvCur.setSingleLine(false);
        tvCur.setMaxLines(2);
        tvCur.setLineSpacing(0f, 1.10f);
        tvCur.setShadowLayer(Ui.dp(this, 6), 0, Ui.dp(this, 2), 0x553B82F6);
        LinearLayout.LayoutParams curLp = lineLp();
        curLp.topMargin = Ui.dp(this, 10);
        lyricBox.addView(tvCur, curLp);

        // 在线词库给出的"下一句/下下句"预告(默认隐藏, 降级时完全不占位)
        tvNext1 = lyricLine(24, 0xFFFFFFFF, false);
        tvNext1.setAlpha(0.55f);
        LinearLayout.LayoutParams n1Lp = lineLp();
        n1Lp.topMargin = Ui.dp(this, 12);
        lyricBox.addView(tvNext1, n1Lp);

        tvNext2 = lyricLine(22, 0xFFFFFFFF, false);
        tvNext2.setAlpha(0.38f);
        lyricBox.addView(tvNext2, lineLp());

        content.addView(lyricBox, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        card.addView(content, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // ---------------- 分割线(兼进度光条) ----------------
        // 底轨 1dp 暗灰保持不变; 上面叠一条 3dp 的高亮色, 用 scaleX 推进。
        // 只改 scaleX, 不碰 LayoutParams, 所以推进时 0 次 requestLayout。
        FrameLayout split = new FrameLayout(this);

        View track = new View(this);
        track.setBackgroundColor(0xFF262B38);
        FrameLayout.LayoutParams trackLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, Ui.dp(this, 1)));
        trackLp.gravity = Gravity.CENTER_VERTICAL;
        split.addView(track, trackLp);

        progressFill = new View(this);
        progressFill.setBackgroundColor(Prefs.lyricColor());
        FrameLayout.LayoutParams fillLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(2, Ui.dp(this, 3)));
        fillLp.gravity = Gravity.CENTER_VERTICAL;
        split.addView(progressFill, fillLp);
        progressFill.setPivotX(0f);
        progressFill.setScaleX(0f);

        LinearLayout.LayoutParams splitLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(2, Ui.dp(this, 3)));
        splitLp.topMargin = Ui.dp(this, 5);
        card.addView(split, splitLp);

        // ---------------- 底部三等分播控栏 ----------------
        card.addView(buildMediaBar(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 72)));

        return card;
    }

    /** 通栏三等分播控: [◀ 上一曲] 丨 [▶ 播放/暂停] 丨 [下一曲 ▶] */
    private View buildMediaBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);

        bar.addView(mediaZone(MediaIconDrawable.PREV, "上一曲", false,
                KeyEvent.KEYCODE_MEDIA_PREVIOUS, true), weightLp());
        bar.addView(mediaSep(), sepLp());
        bar.addView(mediaZone(MediaIconDrawable.PLAY, "播放", true,
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, false), weightLp());
        bar.addView(mediaSep(), sepLp());
        bar.addView(mediaZone(MediaIconDrawable.NEXT, "下一曲", false,
                KeyEvent.KEYCODE_MEDIA_NEXT, false), weightLp());

        return bar;
    }

    private LinearLayout.LayoutParams weightLp() {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
    }

    /** 悬空竖线: 宽 1dp, 高 28dp, 垂直居中 */
    private View mediaSep() {
        View v = new View(this);
        v.setBackgroundColor(0xFF2A3040);
        return v;
    }

    private LinearLayout.LayoutParams sepLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                Ui.dp(this, 1), Ui.dp(this, 28));
        lp.gravity = Gravity.CENTER_VERTICAL;
        return lp;
    }

    /**
     * 一个播控格: 图标 + 文字，整格可点。
     *
     * @param iconLeft true = 图标在左(上一曲) / false = 图标在右(下一曲),
     *                 中间格忽略(图标在左)
     */
    private View mediaZone(int icon, String label, boolean primary,
                           final int keyCode, final boolean iconLeft) {
        LinearLayout zone = new LinearLayout(this);
        zone.setOrientation(LinearLayout.HORIZONTAL);
        zone.setGravity(Gravity.CENTER);
        zone.setBackgroundDrawable(Ui.pressedOnly(this));
        zone.setClickable(true);

        ImageView iv = new ImageView(this);
        int sz = Ui.dp(this, primary ? 26 : 24);
        iv.setLayoutParams(new LinearLayout.LayoutParams(sz, sz));
        iv.setImageDrawable(new MediaIconDrawable(icon,
                primary ? 0xFF38BDF8 : 0xFFE2E8F0));
        if (primary) {
            playButton = iv;
        }

        LinearLayout.LayoutParams gap = new LinearLayout.LayoutParams(
                Ui.dp(this, 10), 1);

        TextView tv = Ui.text(this, label, 18, primary ? 0xFFFFFFFF : 0xFFE2E8F0, true);
        tv.setSingleLine(true);
        if (primary) {
            playLabel = tv;
        }

        if (iconLeft) {
            zone.addView(iv);
            zone.addView(new View(this), gap);
            zone.addView(tv);
        } else {
            zone.addView(tv);
            zone.addView(new View(this), gap);
            zone.addView(iv);
        }

        zone.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sendMediaKey(keyCode);
            }
        });
        return zone;
    }

    private TextView lyricLine(int sp, int color, boolean bold) {
        TextView t = Ui.text(this, "", sp, color, bold);
        t.setGravity(Gravity.CENTER);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        t.setVisibility(View.INVISIBLE);
        return t;
    }

    private LinearLayout.LayoutParams lineLp() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private View mediaButton(int icon, int sizeDp, boolean primary, final int keyCode) {
        ImageView iv = new ImageView(this);
        int sz = Ui.dp(this, sizeDp);
        iv.setLayoutParams(new LinearLayout.LayoutParams(sz, sz));
        // 播控按钮: 正圆
        iv.setBackgroundDrawable(primary
                ? Ui.circleSelector(this, 0xFF3B82F6, 0xFF2563EB)
                : Ui.circleSelector(this, 0xFF1E2330, 0xFF2C3347));
        int pad = Ui.dp(this, primary ? 16 : 14);
        iv.setPadding(pad, pad, pad, pad);
        iv.setImageDrawable(new MediaIconDrawable(icon, Color.WHITE));
        iv.setClickable(true);
        iv.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sendMediaKey(keyCode);
            }
        });
        return iv;
    }

    // ---------------- 应用抽屉页 ----------------

    private View buildAppsPage() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundDrawable(Ui.cardBg(this));

        // ---------------- 顶部: 标题 + 常规/系统 切换 ----------------
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        int hp = Ui.dp(this, 16);
        head.setPadding(hp, Ui.dp(this, 8), hp, Ui.dp(this, 8));

        head.addView(Ui.text(this, "应用", 18, Ui.TEXT_MAIN, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView btnNormal = Ui.pill(this, "常规", 12);
        btnNormal.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                loadApps(false, false, true);
            }
        });
        head.addView(btnNormal);

        TextView btnSystem = Ui.pill(this, "系统组件", 12);
        LinearLayout.LayoutParams sysLp = Ui.lp(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        sysLp.leftMargin = Ui.dp(this, 8);
        btnSystem.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                loadApps(true, false, true);
            }
        });
        head.addView(btnSystem, sysLp);
        card.addView(head);

        // ---------------- 3x4 细线网格 ----------------
        swipeGrid = new SwipeGrid(this);
        swipeGrid.setOrientation(LinearLayout.VERTICAL);

        for (int row = 0; row < ROWS; row++) {
            if (row > 0) {
                View hline = new View(this);
                hline.setBackgroundColor(0xFF262B38);
                swipeGrid.addView(hline, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, 1));
            }
            LinearLayout line = new LinearLayout(this);
            line.setOrientation(LinearLayout.HORIZONTAL);
            for (int col = 0; col < COLS; col++) {
                if (col > 0) {
                    View vline = new View(this);
                    vline.setBackgroundColor(0xFF262B38);
                    line.addView(vline, new LinearLayout.LayoutParams(
                            1, ViewGroup.LayoutParams.MATCH_PARENT));
                }
                final int idx = row * COLS + col;
                LinearLayout cell = new LinearLayout(this);
                cell.setOrientation(LinearLayout.VERTICAL);
                cell.setGravity(Gravity.CENTER);
                cell.setBackgroundDrawable(Ui.pressedOnly(this));

                ImageView icon = new ImageView(this);
                int isz = Ui.dp(this, 44);
                icon.setLayoutParams(new LinearLayout.LayoutParams(isz, isz));
                icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
                cell.addView(icon);

                TextView label = Ui.text(this, "", 14, 0xFFE2E8F0, false);
                label.setSingleLine(true);
                label.setEllipsize(TextUtils.TruncateAt.END);
                label.setGravity(Gravity.CENTER);
                // ★ 标签盒子固定成格子宽度, 不用 WRAP_CONTENT。
                //   用 WRAP_CONTENT 时盒子宽度随文字长度变化: 当前页是短名(窄盒子),
                //   邻页是长名, 拖动截图那一瞬若测量还没落到绘制上, 居中的文字会向
                //   左右溢出, 左边被格子裁掉一个字 —— 就是"拖动时名字少开头一个字"。
                //   盒子宽度恒定后, 无论何时绘制, 几何都一样。
                label.setPadding(Ui.dp(this, 6), 0, Ui.dp(this, 6), 0);
                LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                llp.topMargin = Ui.dp(this, 8);
                cell.addView(label, llp);

                cell.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        AppItem it = cellItem(idx);
                        if (it != null) {
                            openApp(it);
                        }
                    }
                });
                cell.setOnLongClickListener(new View.OnLongClickListener() {
                    @Override
                    public boolean onLongClick(View v) {
                        AppItem it = cellItem(idx);
                        if (it != null) {
                            showCellMenu(it);
                            return true;
                        }
                        return false;
                    }
                });

                line.addView(cell, new LinearLayout.LayoutParams(0,
                        LinearLayout.LayoutParams.MATCH_PARENT, 1f));
                cellBox[idx] = cell;
                cellIcon[idx] = icon;
                cellLabel[idx] = label;
            }
            swipeGrid.addView(line, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        }

        // 网格外面套一层: 拖动时用两张位图盖在上面做跟手, 松手后换回真实网格
        FrameLayout gridWrap = new FrameLayout(this);
        gridWrap.addView(swipeGrid, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        pagerOverlay = new FrameLayout(this);
        pagerOverlay.setVisibility(View.GONE);
        pagerA = new ImageView(this);
        pagerA.setScaleType(ImageView.ScaleType.FIT_XY);
        pagerB = new ImageView(this);
        pagerB.setScaleType(ImageView.ScaleType.FIT_XY);
        pagerOverlay.addView(pagerA, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        pagerOverlay.addView(pagerB, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        gridWrap.addView(pagerOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        card.addView(gridWrap, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // ---------------- 底部: 三等分翻页条 ----------------
        View div = new View(this);
        div.setBackgroundColor(0xFF262B38);
        card.addView(div, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 1));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);

        btnPrevPage = pageZone("< 上一页", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                prevPage();
            }
        });
        bar.addView(btnPrevPage, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        bar.addView(mediaSep(), sepLp());

        pageLabel = pageZone("第 1 / 1 页", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showHidden = !showHidden;
                loadApps(systemMode, true, true);   // 保留当前页码, 内容变了要重扫
                int total = appItems.size();
                int vis = visibleApps().size();
                toast(showHidden
                        ? ("显示全部 " + total + " 个应用")
                        : ("纯净模式：显示 " + vis + " 个（已隐藏 " + (total - vis) + "）"));
            }
        });
        bar.addView(pageLabel, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        bar.addView(mediaSep(), sepLp());

        btnNextPage = pageZone("下一页 >", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                nextPage();
            }
        });
        bar.addView(btnNextPage, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        card.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 56)));

        return card;
    }

    private TextView pageZone(String label, View.OnClickListener l) {
        TextView t = Ui.text(this, label, 15, 0xFFE2E8F0, true);
        t.setGravity(Gravity.CENTER);
        t.setBackgroundDrawable(Ui.pressedOnly(this));
        t.setClickable(true);
        t.setOnClickListener(l);
        return t;
    }

    /** 当前页的第 idx 个格子对应的应用(没有则 null) */
    private AppItem cellItem(int idx) {
        int pos = appPage * PER_PAGE + idx;
        List<AppItem> visible = visibleApps();
        if (pos < 0 || pos >= visible.size()) {
            return null;
        }
        return visible.get(pos);
    }

    /** 过滤隐藏项后的列表 */
    private List<AppItem> visibleApps() {
        if (showHidden) {
            return appItems;
        }
        List<AppItem> out = new ArrayList<AppItem>();
        for (AppItem it : appItems) {
            if (!Prefs.isHidden(it.pkg)) {
                out.add(it);
            }
        }
        return out;
    }

    /** 把当前页的数据绑到 12 个固定格子上(不创建/销毁任何 View) */
    private void bindDrawerPage() {
        List<AppItem> visible = visibleApps();
        appPageCount = Math.max(1, (visible.size() + PER_PAGE - 1) / PER_PAGE);
        if (appPage < 0) {
            appPage = 0;
        }
        if (appPage >= appPageCount) {
            appPage = appPageCount - 1;
        }

        bindPageCells(appPage);
        updatePageBar();
    }

    /** 只把某一页的 12 个格子填上内容(不动页码栏), 抓相邻页位图时用 */
    private void bindPageCells(int page) {
        List<AppItem> visible = visibleApps();
        for (int i = 0; i < PER_PAGE; i++) {
            int pos = page * PER_PAGE + i;
            LinearLayout cell = cellBox[i];
            if (cell == null) {
                continue;
            }
            if (pos < visible.size()) {
                AppItem it = visible.get(pos);
                cellIcon[i].setImageDrawable(it.icon);
                cellLabel[i].setText(it.label);
                cellLabel[i].setVisibility(View.VISIBLE);
                cell.setClickable(true);
                cell.setLongClickable(true);
            } else {
                // 空格子: 清内容并禁用点击, 但保留分割线
                cellIcon[i].setImageDrawable(null);
                cellLabel[i].setText("");
                cellLabel[i].setVisibility(View.INVISIBLE);
                cell.setClickable(false);
                cell.setLongClickable(false);
            }
        }
    }

    private void updatePageBar() {
        if (pageLabel != null) {
            pageLabel.setText("第 " + (appPage + 1) + " / " + appPageCount + " 页"
                    + (showHidden ? " · 全部" : ""));
        }
        if (btnPrevPage != null) {
            btnPrevPage.setTextColor(appPage == 0 ? 0xFF4B5568 : 0xFFE2E8F0);
        }
        if (btnNextPage != null) {
            btnNextPage.setTextColor(appPage >= appPageCount - 1 ? 0xFF4B5568 : 0xFFE2E8F0);
        }
    }

    private void nextPage() {
        if (appPage < appPageCount - 1) {
            animatePageStep(1);
        }
    }

    private void prevPage() {
        if (appPage > 0) {
            animatePageStep(-1);
        }
    }

    /** 按钮翻页: 和手指拖动走同一套位图滑动 */
    private void animatePageStep(int dir) {
        if (!canAnimatePager()) {
            appPage += dir;
            bindDrawerPage();
            return;
        }
        beginPagerDrag(dir > 0 ? -1f : 1f);
        animatePagerTo(appPage + dir);
    }

    // ==================================================================
    //  抽屉跟手滑动
    // ==================================================================

    private boolean canAnimatePager() {
        return swipeGrid != null && pagerOverlay != null && pagerA != null
                && swipeGrid.getWidth() > 0 && swipeGrid.getHeight() > 0
                && (!pageAnimating);
    }

    /** 把当前页和相邻页各画进一张位图, 然后盖在网格上 */
    private void beginPagerDrag(float dx) {
        if (!canAnimatePager()) {
            return;
        }
        pagerWidth = swipeGrid.getWidth();
        pagerBmpA = captureGrid();
        if (pagerBmpA == null) {
            return;
        }

        int neighbor = dx < 0 ? appPage + 1 : appPage - 1;
        boolean hasNeighbor = neighbor >= 0 && neighbor < appPageCount;

        pagerA.setImageBitmap(pagerBmpA);
        pagerA.setTranslationX(0f);
        pagerA.setVisibility(View.VISIBLE);

        pagerBmpB = null;
        if (hasNeighbor) {
            // 临时把邻页绑进同一个网格, 画完立刻切回当前页 —— 中间不让出主线程,
            // 所以屏幕上不会闪
            bindPageCells(neighbor);
            pagerBmpB = captureGrid();
            bindPageCells(appPage);
        }
        if (pagerBmpB != null) {
            pagerB.setImageBitmap(pagerBmpB);
            pagerB.setTranslationX(dx < 0 ? pagerWidth : -pagerWidth);
            pagerB.setVisibility(View.VISIBLE);
            pagerDir = dx < 0 ? 1 : -1;
        } else {
            pagerDir = 0;
            pagerB.setVisibility(View.GONE);
        }

        pagerOverlay.setVisibility(View.VISIBLE);
        swipeGrid.setVisibility(View.INVISIBLE);      // 用位图代替, 别再画真实网格
        pagerDragging = true;
        pagerPendingTarget = appPage;

        XLog.i("DesktopActivity", "抽屉拖动开始: 第 " + (appPage + 1) + "/" + appPageCount
                + " 页, 方向=" + (dx < 0 ? "下一页" : "上一页")
                + ", 邻页位图=" + (pagerBmpB != null ? "有" : "无")
                + ", 尺寸=" + pagerWidth + "x" + swipeGrid.getHeight());
    }

    /** 手指移动: 实时跟随, 边缘做橡皮筋阻尼 */
    private void movePager(float dx) {
        if (!pagerDragging) {
            return;
        }
        float d = dx;
        if (pagerDir == 0) {
            d = dx * 0.5f;      // 到头了: 半速橡皮筋, 让"到边界"看得出来
        }
        pagerA.setTranslationX(d);
        if (pagerDir != 0 && pagerB.getVisibility() == View.VISIBLE) {
            pagerB.setTranslationX(d + (pagerDir > 0 ? pagerWidth : -pagerWidth));
        }
    }

    /** 松手: 按距离/速度决定翻页还是回弹 */
    private void finishPagerDrag(float dx, float velocityX) {
        if (!pagerDragging) {
            return;
        }
        // ★ 位移优先: 只要拖过 15% 就按拖动方向翻页, 不再让松手瞬间的
        //   反向速度尖峰否决用户明显的拖拽动作(日志里 dx=-225 v=+7358 那种)。
        //   速度只在"拖得很少"时兜底, 且必须与位移同向。
        int target = appPage;
        float dist = pagerWidth * 0.15f;
        float flick = pagerWidth * 0.06f;
        if (pagerDir > 0) {
            if (dx <= -dist) {
                target = appPage + 1;
            } else if (dx <= -flick && velocityX < -550) {
                target = appPage + 1;
            }
        } else if (pagerDir < 0) {
            if (dx >= dist) {
                target = appPage - 1;
            } else if (dx >= flick && velocityX > 550) {
                target = appPage - 1;
            }
        }
        XLog.i("DesktopActivity", "抽屉松手: dx=" + (int) dx + " v=" + (int) velocityX
                + " 阈值=" + (int) (pagerWidth * 0.22f)
                + " 目标=" + (target + 1) + "/" + appPageCount);
        animatePagerTo(target);
    }

    /** 吸附动画: A 页滑出, B 页滑到位(或原路退回) */
    private void animatePagerTo(final int target) {
        final int w = pagerWidth;
        final boolean forward = target > appPage;
        final boolean backward = target < appPage;

        pagerPendingTarget = target;

        float toA;
        float toB;
        if (forward) {
            toA = -w;
            toB = 0f;
        } else if (backward) {
            toA = w;
            toB = 0f;
        } else {
            toA = 0f;
            toB = pagerDir > 0 ? w : -w;
        }

        startFrameProbe(forward ? "抽屉翻下一页" : (backward ? "抽屉翻上一页" : "抽屉回弹"), 320);

        pagerA.animate().translationX(toA)
                .setDuration(220)
                .setInterpolator(new DecelerateInterpolator(2.2f))
                .setListener(new AnimatorListenerAdapter() {
                    @Override
                    public void onAnimationEnd(Animator a) {
                        pagerA.animate().setListener(null);
                        commitPager(target);
                    }
                }).start();
        if (pagerDir != 0 && pagerB.getVisibility() == View.VISIBLE) {
            pagerB.animate().translationX(toB)
                    .setDuration(220)
                    .setInterpolator(new DecelerateInterpolator(2.2f))
                    .start();
        }
    }

    /** 动画结束(或被触摸打断): 落到真实网格 */
    private void commitPager(int target) {
        appPage = Math.max(0, Math.min(appPageCount - 1, target));
        bindDrawerPage();
        if (swipeGrid != null) {
            swipeGrid.setVisibility(View.VISIBLE);
        }
        if (pagerOverlay != null) {
            pagerOverlay.setVisibility(View.GONE);
        }
        if (pagerA != null) {
            pagerA.setTranslationX(0f);
            pagerA.setImageBitmap(null);
        }
        if (pagerB != null) {
            pagerB.setTranslationX(0f);
            pagerB.setImageBitmap(null);
            pagerB.setVisibility(View.GONE);
        }
        releasePagerBitmaps();
        pagerDragging = false;
        pagerDir = 0;
    }

    /** 把网格当前内容画成一张位图 */
    private Bitmap captureGrid() {
        try {
            int w = swipeGrid.getWidth();
            int h = swipeGrid.getHeight();
            if (w <= 0 || h <= 0) {
                return null;
            }
            // ★ 先把排版跑一遍再截图。
            //   setText() 只是提交文本, 真正排版要等下一次 measure/layout;
            //   紧接着 draw() 画出来的还是上一页的旧文字 —— 表现就是
            //   "拖动时应用名变了/被缩略, 松手后才正常"。
            swipeGrid.measure(
                    View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
            swipeGrid.layout(0, 0, w, h);

            // RGB_565: 每帧要整块贴图, 内存和带宽都省一半
            Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565);
            Canvas c = new Canvas(bmp);
            c.drawColor(Ui.PANEL_BG);      // 网格本身透明, 先铺卡片底色
            swipeGrid.draw(c);
            return bmp;
        } catch (Throwable t) {
            XLog.w("DesktopActivity", "抓抽屉位图失败: " + t);
            return null;
        }
    }

    private void releasePagerBitmaps() {
        try {
            if (pagerBmpA != null) {
                pagerBmpA.recycle();
                pagerBmpA = null;
            }
            if (pagerBmpB != null) {
                pagerBmpB.recycle();
                pagerBmpB = null;
            }
        } catch (Throwable ignored) {
        }
    }

    /** 长按格子: 绑定到 Dock / 隐藏 */
    private void showCellMenu(final AppItem it) {
        final String[] actions = new String[SLOTS + 2];
        for (int i = 0; i < SLOTS; i++) {
            actions[i] = "绑定到 Dock " + (i + 1);
        }
        actions[SLOTS] = Prefs.isHidden(it.pkg) ? "取消隐藏" : "从抽屉隐藏";
        actions[SLOTS + 1] = "打开应用信息";

        new AlertDialog.Builder(this)
                .setTitle(it.label)
                .setItems(actions, new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int which) {
                        if (which < SLOTS) {
                            Prefs.bind(which, it.pkg, it.cls);
                            refreshDockSlots();
                            toast("已绑定到 Dock " + (which + 1));
                        } else if (which == SLOTS) {
                            if (Prefs.isHidden(it.pkg)) {
                                Prefs.unhide(it.pkg);
                                toast("已取消隐藏");
                            } else {
                                Prefs.hide(it.pkg);
                                toast("已隐藏（点页码可显示全部）");
                            }
                            loadApps(systemMode, false, true);
                        } else {
                            try {
                                Intent i = new Intent(
                                        android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                        android.net.Uri.parse("package:" + it.pkg));
                                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                                startActivity(i);
                            } catch (Throwable t) {
                                toast("打不开应用信息");
                            }
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 首次进入时把工程残留组件加入隐藏集合 */
    private void initDefaultHidden() {
        if (Prefs.hiddenInited()) {
            return;
        }
        String[] junk = {"demo", "ublox", "keyguardtest", "loadkit"};
        try {
            List<PackageInfo> packs = getPackageManager().getInstalledPackages(0);
            for (PackageInfo pi : packs) {
                String pn = pi.packageName == null ? "" : pi.packageName.toLowerCase(Locale.US);
                if (pn.equals(getPackageName())) {
                    Prefs.hide(pi.packageName);
                    continue;
                }
                for (String key : junk) {
                    if (pn.contains(key)) {
                        Prefs.hide(pi.packageName);
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        Prefs.setHiddenInited();
    }

    /** 左右划翻页容器: 水平滑动时拦截, 否则交给子格子点击 */
    /**
     * 抽屉网格容器: 负责识别横划并驱动跟手翻页。
     *
     * <p>阈值只决定"什么时候开始拦", 一旦开始拦就由 {@link #movePager} 实时跟手;
     * 松手交给 {@link #finishPagerDrag} 按距离与速度决定翻页或回弹。
     */
    /**
     * 抽屉网格容器: 识别横向拖拽并驱动跟手翻页。
     *
     * <p><b>为什么两处都要判定</b>: 按在有应用的格子上时, 子 View 会消费 ACTION_DOWN,
     * 之后的事件走 {@link #onInterceptTouchEvent}; 但按在空白格子上, 没有任何子 View
     * 消费, 事件直接从 {@link #onTouchEvent} 进来 —— Android 在没有触摸目标时
     * 不会调用 onInterceptTouchEvent。之前只在拦截里判定, 所以按住空白处永远拖不动。
     */
    private class SwipeGrid extends LinearLayout {
        private float downX;
        private float downY;
        private boolean dragging;
        private VelocityTracker tracker;

        SwipeGrid(Context c) {
            super(c);
        }

        private void resetTracker(MotionEvent ev) {
            if (tracker == null) {
                tracker = VelocityTracker.obtain();
            } else {
                tracker.clear();
            }
            tracker.addMovement(ev);
        }

        private void recycleTracker() {
            if (tracker != null) {
                tracker.recycle();
                tracker = null;
            }
        }

        private void addTracker(MotionEvent ev) {
            if (tracker != null) {
                tracker.addMovement(ev);
            }
        }

        /** 按下: 记录起点, 并取消上一次还没跑完的吸附动画 */
        private void handleDown(MotionEvent ev) {
            downX = ev.getX();
            downY = ev.getY();
            dragging = false;
            if (pagerOverlay != null && pagerOverlay.getVisibility() == View.VISIBLE) {
                pagerA.animate().cancel();
                pagerB.animate().cancel();
                commitPager(pagerPendingTarget);
            }
            resetTracker(ev);
        }

        /** 位移够不够开始拖: 只判定, 不改状态 */
        private boolean shouldStartDrag(MotionEvent ev) {
            if (dragging) {
                return true;
            }
            float dx = ev.getX() - downX;
            float dy = ev.getY() - downY;
            return Math.abs(dx) > Ui.dp(DesktopActivity.this, 12)
                    && Math.abs(dx) > Math.abs(dy) * 1.3f;
        }

        private void startDrag(MotionEvent ev) {
            if (dragging) {
                return;
            }
            dragging = true;
            // 从这一刻起重新采样, 之前的样本不参与速度计算
            resetTracker(ev);
            beginPagerDrag(ev.getX() - downX);
        }

        private void handleUp(MotionEvent ev, boolean cancel) {
            float vel = 0f;
            if (tracker != null && !cancel) {
                addTracker(ev);
                tracker.computeCurrentVelocity(1000);
                vel = tracker.getXVelocity();
            }
            if (dragging) {
                finishPagerDrag(ev.getX() - downX, vel);
                dragging = false;
            }
            recycleTracker();
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent ev) {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    handleDown(ev);
                    break;
                case MotionEvent.ACTION_MOVE:
                    // ★ 这里不再喂 VelocityTracker: 拦截通过后同一个 MOVE 事件
                    //   还会进 onTouchEvent, 再喂一次就出现两个时间戳相同的样本,
                    //   算速度时 dt≈0 → 出现 +7358 这种反向速度尖峰。
                    if (shouldStartDrag(ev)) {
                        startDrag(ev);
                        return true;      // 从这里开始拦截, 格子不再收到点击
                    }
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (!dragging) {
                        recycleTracker();
                    }
                    break;
                default:
                    break;
            }
            return false;
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    handleDown(ev);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    addTracker(ev);
                    if (shouldStartDrag(ev)) {
                        startDrag(ev);
                    }
                    if (dragging) {
                        movePager(ev.getX() - downX);
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    handleUp(ev, false);
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    handleUp(ev, true);
                    return true;
                default:
                    return true;
            }
        }
    }

    // ==================================================================
    //  应用列表数据
    // ==================================================================

    private void loadApps(boolean system) {
        loadApps(system, false, false);
    }

    private void loadApps(boolean system, boolean keepPage) {
        loadApps(system, keepPage, false);
    }

    /**
     * @param force true 时强制重新扫描安装包(切换常规/系统组件、隐藏应用之后);
     *              普通切页走缓存, 避免把枚举开销压在动画首帧上。
     */
    private void loadApps(boolean system, boolean keepPage, boolean force) {
        if (!force && appListLoaded && appListSystemLoaded == system) {
            systemMode = system;
            if (!keepPage) {
                appPage = 0;
            }
            bindDrawerPage();
            return;
        }
        int oldPage = appPage;
        systemMode = system;
        appItems.clear();
        PackageManager pm = getPackageManager();

        if (!system) {
            Intent main = new Intent(Intent.ACTION_MAIN);
            main.addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> list = pm.queryIntentActivities(main, 0);
            for (ResolveInfo ri : list) {
                AppItem it = new AppItem();
                it.label = String.valueOf(ri.loadLabel(pm));
                it.pkg = ri.activityInfo.packageName;
                it.cls = ri.activityInfo.name;
                it.icon = ri.loadIcon(pm);
                appItems.add(it);
            }
        } else {
            List<PackageInfo> packs = pm.getInstalledPackages(0);
            for (PackageInfo pi : packs) {
                AppItem it = new AppItem();
                it.pkg = pi.packageName;
                try {
                    it.label = String.valueOf(pm.getApplicationLabel(pi.applicationInfo));
                } catch (Throwable t) {
                    it.label = pi.packageName;
                }
                try {
                    it.icon = pm.getApplicationIcon(pi.packageName);
                } catch (Throwable t) {
                    it.icon = null;
                }
                it.cls = "";
                appItems.add(it);
            }
        }

        Collections.sort(appItems, new Comparator<AppItem>() {
            @Override
            public int compare(AppItem a, AppItem b) {
                return String.valueOf(a.label).compareToIgnoreCase(String.valueOf(b.label));
            }
        });

        appListLoaded = true;
        appListSystemLoaded = system;
        appPage = keepPage ? oldPage : 0;
        bindDrawerPage();
    }

    private void openApp(final AppItem it) {
        if (it.cls != null && it.cls.length() > 0) {
            try {
                Intent i = new Intent();
                i.setComponent(new ComponentName(it.pkg, it.cls));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
                return;
            } catch (Throwable ignored) {
            }
        }
        try {
            Intent i = getPackageManager().getLaunchIntentForPackage(it.pkg);
            if (i != null) {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
                return;
            }
        } catch (Throwable ignored) {
        }
        // 系统组件: 列出该包的 Activity 手工挑
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(it.pkg,
                    PackageManager.GET_ACTIVITIES);
            final List<String> names = new ArrayList<String>();
            if (pi.activities != null) {
                for (ActivityInfo ai : pi.activities) {
                    names.add(ai.name);
                }
            }
            if (names.isEmpty()) {
                toast("这个包没有可启动的 Activity");
                return;
            }
            new AlertDialog.Builder(this)
                    .setTitle(it.label + "（" + names.size() + " 个 Activity）")
                    .setItems(names.toArray(new String[0]),
                            new android.content.DialogInterface.OnClickListener() {
                                @Override
                                public void onClick(android.content.DialogInterface d, int which) {
                                    try {
                                        Intent i = new Intent();
                                        i.setComponent(new ComponentName(it.pkg, names.get(which)));
                                        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                                        startActivity(i);
                                    } catch (Throwable t) {
                                        toast("拉不起来: " + t.getClass().getSimpleName());
                                    }
                                }
                            })
                    .setNegativeButton("关闭", null)
                    .show();
        } catch (Throwable t) {
            toast("打不开: " + it.pkg);
        }
    }

    private static class AppItem {
        String label;
        String pkg;
        String cls;
        Drawable icon;
    }

    // ==================================================================
    //  设置面板(三页标签)
    // ==================================================================

    private FrameLayout buildSettingsPanel() {
        FrameLayout layer = new FrameLayout(this);
        // 99% 不透明: 之前 95% 会让底下的大号歌词和按钮透出来形成重影
        layer.setBackgroundColor(0xFC141821);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);

        LinearLayout tabs = new LinearLayout(this);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        tabs.addView(settingsTab("歌词", 0), new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        tabs.addView(mediaSep(), sepLp());
        tabs.addView(settingsTab("悬浮窗", 1), new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        tabs.addView(mediaSep(), sepLp());
        tabs.addView(settingsTab("系统", 2), new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        col.addView(tabs, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 54)));

        View div = new View(this);
        div.setBackgroundColor(0xFF262B38);
        col.addView(div, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 1));

        FrameLayout content = new FrameLayout(this);
        pageSetLyric = wrapScroll(buildLyricSettings());
        pageSetOverlay = wrapScroll(buildOverlaySettings());
        pageSetSystem = wrapScroll(buildSystemSettings());
        content.addView(pageSetLyric, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        content.addView(pageSetOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        content.addView(pageSetSystem, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        pageSetOverlay.setVisibility(View.GONE);
        pageSetSystem.setVisibility(View.GONE);

        col.addView(content, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        layer.addView(col, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // ★ 蓝线必须最后加: FrameLayout 里后加的在最上层。
        //   之前先加, 结果被 Tab 的选中背景盖住左边 1dp, 看起来没顶到头。
        View border = new View(this);
        border.setBackgroundColor(Ui.ACCENT);
        layer.addView(border, new FrameLayout.LayoutParams(
                Math.max(2, Ui.dp(this, 1)),
                ViewGroup.LayoutParams.MATCH_PARENT, Gravity.LEFT));

        switchSettingsTab(0);
        return layer;
    }

    private ScrollView wrapScroll(View inner) {
        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        sv.addView(inner);
        return sv;
    }

    private TextView settingsTab(String label, final int idx) {
        final TextView t = Ui.text(this, label, 14, Ui.TEXT_DIM, true);
        t.setGravity(Gravity.CENTER);
        t.setBackgroundDrawable(Ui.pressedOnly(this));
        t.setClickable(true);
        t.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                switchSettingsTab(idx);
            }
        });
        tabViews.add(t);
        return t;
    }

    private void switchSettingsTab(int idx) {
        settingsTabIndex = idx;
        pageSetLyric.setVisibility(idx == 0 ? View.VISIBLE : View.GONE);
        pageSetOverlay.setVisibility(idx == 1 ? View.VISIBLE : View.GONE);
        pageSetSystem.setVisibility(idx == 2 ? View.VISIBLE : View.GONE);
        for (int i = 0; i < tabViews.size(); i++) {
            TextView t = tabViews.get(i);
            t.setTextColor(i == idx ? 0xFF38BDF8 : Ui.TEXT_DIM);
            t.setBackgroundDrawable(i == idx
                    ? Ui.round(this, 0xFF1B2230, 0f, 0, 0) : Ui.pressedOnly(this));
        }
    }

    /** 判断颜色是否偏亮(用于选字/描边的对比色) */
    private static boolean isLight(int color) {
        int r = (color >> 16) & 0xFF;
        int g = (color >> 8) & 0xFF;
        int b = color & 0xFF;
        return (r * 299 + g * 587 + b * 114) / 1000 > 180;
    }

    private TextView sectionTitle(String s) {
        TextView t = Ui.text(this, s, 12, Ui.TEXT_DIM, true);
        t.setPadding(0, Ui.dp(this, 14), 0, Ui.dp(this, 6));
        return t;
    }

    // ---------------- 歌词页 ----------------

    private View buildLyricSettings() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = Ui.dp(this, 18);
        box.setPadding(p, p, p, p);

        box.addView(sectionTitle("主歌词字号"));
        LinearLayout fontRow = new LinearLayout(this);
        fontRow.setOrientation(LinearLayout.HORIZONTAL);
        for (final int sp : Prefs.fontSteps()) {
            TextView b = Ui.pill(this, sp + "", 12);
            b.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    Prefs.setLyricFontSp(sp);
                    applyAllPrefs();
                }
            });
            LinearLayout.LayoutParams lp = Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.weight = 1f;
            lp.rightMargin = Ui.dp(this, 6);
            fontRow.addView(b, lp);
            fontButtons.add(b);
        }
        box.addView(fontRow);

        box.addView(sectionTitle("高亮颜色"));
        LinearLayout colorRow = new LinearLayout(this);
        colorRow.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < Prefs.COLORS.length; i++) {
            final int idx = i;
            View sw = new View(this);
            int sz = Ui.dp(this, 34);
            sw.setBackgroundDrawable(Ui.round(this, Prefs.COLORS[i], 17, 0, 0));
            sw.setClickable(true);
            sw.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    Prefs.setColorIndex(idx);
                    applyAllPrefs();
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(sz, sz);
            lp.rightMargin = Ui.dp(this, 10);
            colorRow.addView(sw, lp);
            colorButtons.add(sw);
        }
        box.addView(colorRow);

        box.addView(sectionTitle("历史歌词"));
        LinearLayout histRow = new LinearLayout(this);
        histRow.setOrientation(LinearLayout.HORIZONTAL);
        String[] names = {"单行", "前1句", "前2句", "前3句"};
        for (int i = 0; i < names.length; i++) {
            final int n = i;
            TextView b = Ui.pill(this, names[i], 12);
            b.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    Prefs.setHistoryLines(n);
                    applyAllPrefs();
                    syncLyric();
                }
            });
            LinearLayout.LayoutParams lp = Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.weight = 1f;
            lp.rightMargin = Ui.dp(this, 6);
            histRow.addView(b, lp);
            histButtons.add(b);
        }
        box.addView(histRow);

        box.addView(sectionTitle("歌词对齐"));
        LinearLayout alignRow = new LinearLayout(this);
        alignRow.setOrientation(LinearLayout.HORIZONTAL);
        btnAlignCenter = Ui.pill(this, "居中对齐", 12);
        btnAlignCenter.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Prefs.setAlignLeft(false);
                applyAllPrefs();
            }
        });
        LinearLayout.LayoutParams ac = Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT);
        ac.weight = 1f;
        ac.rightMargin = Ui.dp(this, 6);
        alignRow.addView(btnAlignCenter, ac);

        btnAlignLeft = Ui.pill(this, "左对齐", 12);
        btnAlignLeft.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Prefs.setAlignLeft(true);
                applyAllPrefs();
            }
        });
        LinearLayout.LayoutParams al = Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT);
        al.weight = 1f;
        alignRow.addView(btnAlignLeft, al);
        box.addView(alignRow);

        box.addView(sectionTitle("在线预告歌词"));
        LinearLayout onlineRow = new LinearLayout(this);
        onlineRow.setOrientation(LinearLayout.HORIZONTAL);
        String[] pvNames = {"关闭", "后1句", "后2句"};
        for (int i = 0; i < pvNames.length; i++) {
            final int n = i;
            TextView b = Ui.pill(this, pvNames[i], 12);
            b.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    Prefs.setPreviewLines(n);
                    lastLyricKey = "";
                    applyAllPrefs();
                    toast(n == 0 ? "预告已关闭" : ("显示后 " + n + " 句预告"));
                }
            });
            LinearLayout.LayoutParams lp = Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.weight = 1f;
            lp.rightMargin = Ui.dp(this, 6);
            onlineRow.addView(b, lp);
            previewButtons.add(b);
        }
        box.addView(onlineRow);

        box.addView(sectionTitle("歌词滚动动效"));
        LinearLayout animRow = new LinearLayout(this);
        animRow.setOrientation(LinearLayout.HORIZONTAL);
        String[] animNames = {"开启", "关闭"};
        for (int i = 0; i < animNames.length; i++) {
            final boolean on = i == 0;
            TextView b = Ui.pill(this, animNames[i], 12);
            b.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    Prefs.setLyricScrollAnim(on);
                    toast(on ? "歌词滚动动效已开启" : "已关闭, 歌词原地切换");
                }
            });
            LinearLayout.LayoutParams lp = Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.weight = 1f;
            lp.rightMargin = Ui.dp(this, 6);
            animRow.addView(b, lp);
        }
        box.addView(animRow);

        box.addView(sectionTitle("夜间护眼压暗"));
        LinearLayout dimRow = new LinearLayout(this);
        dimRow.setOrientation(LinearLayout.HORIZONTAL);
        String[] dimNames = {"100%", "80%", "60%", "40%"};
        for (int i = 0; i < dimNames.length; i++) {
            final int d = i;
            TextView b = Ui.pill(this, dimNames[i], 12);
            b.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    Prefs.setDimIndex(d);
                    applyAllPrefs();
                }
            });
            LinearLayout.LayoutParams lp = Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.weight = 1f;
            lp.rightMargin = Ui.dp(this, 6);
            dimRow.addView(b, lp);
            dimButtons.add(b);
        }
        box.addView(dimRow);

        return box;
    }

    // ---------------- 悬浮窗页 ----------------

    private View buildOverlaySettings() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = Ui.dp(this, 18);
        box.setPadding(p, p, p, p);

        box.addView(sectionTitle("显示模式"));
        LinearLayout modeRow = new LinearLayout(this);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        String[] modeNames = {"关闭", "自动接力", "始终显示"};
        for (int i = 0; i < modeNames.length; i++) {
            final int m = i;
            TextView b = Ui.pill(this, modeNames[i], 12);
            b.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    Prefs.setOverlayMode(m);
                    applyOverlayPolicy(true);
                    refreshSettingButtons();
                }
            });
            LinearLayout.LayoutParams lp = Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.weight = 1f;
            lp.rightMargin = Ui.dp(this, 6);
            modeRow.addView(b, lp);
            overlayModeButtons.add(b);
        }
        box.addView(modeRow);

        box.addView(sectionTitle("位置与触控"));
        LinearLayout lockRow = new LinearLayout(this);
        lockRow.setOrientation(LinearLayout.HORIZONTAL);

        btnLock = Ui.pill(this, "锁定位置", 12);
        btnLock.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Prefs.setOverlayLocked(!Prefs.overlayLocked());
                ProbeService svc = ProbeService.instance();
                if (svc != null) {
                    svc.refreshOverlayLock();
                }
                refreshSettingButtons();
                toast(Prefs.overlayLocked() ? "已锁定：点击穿透" : "已解锁：可拖动");
            }
        });
        LinearLayout.LayoutParams lk = Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT);
        lk.weight = 1f;
        lk.rightMargin = Ui.dp(this, 6);
        lockRow.addView(btnLock, lk);

        TextView btnReset = Ui.pill(this, "重置位置", 12);
        btnReset.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                ProbeService svc = ProbeService.instance();
                if (svc != null) {
                    svc.resetOverlayPosition();
                }
                toast("悬浮窗位置已重置");
            }
        });
        LinearLayout.LayoutParams rs = Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT);
        rs.weight = 1f;
        lockRow.addView(btnReset, rs);
        box.addView(lockRow);

        box.addView(sectionTitle("悬浮窗外观"));
        LinearLayout params = new LinearLayout(this);
        params.setOrientation(LinearLayout.VERTICAL);

        seekOvFont = addSeek(params, "字号");
        valOvFont = (TextView) seekOvFont.getTag();
        seekOvFont.setOnSeekBarChangeListener(new SimpleSeekListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (!fromUser) {
                    return;
                }
                DisplayPrefs.setFontPercent(progress);
                refreshOverlayValues();
                applyOverlayDisplay();
            }
        });

        seekOvAlpha = addSeek(params, "不透明度");
        valOvAlpha = (TextView) seekOvAlpha.getTag();
        seekOvAlpha.setOnSeekBarChangeListener(new SimpleSeekListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (!fromUser) {
                    return;
                }
                DisplayPrefs.setAlphaPercent(progress);
                refreshOverlayValues();
                applyOverlayDisplay();
            }
        });

        seekOvWidth = addSeek(params, "宽度");
        valOvWidth = (TextView) seekOvWidth.getTag();
        seekOvWidth.setOnSeekBarChangeListener(new SimpleSeekListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (!fromUser) {
                    return;
                }
                DisplayPrefs.setWidthPercent(progress);
                refreshOverlayValues();
                applyOverlayDisplay();
            }
        });
        box.addView(params);

        box.addView(sectionTitle("悬浮窗字色"));
        LinearLayout ovColorRow = new LinearLayout(this);
        ovColorRow.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < Prefs.COLORS.length; i++) {
            final int idx = i;
            View sw = new View(this);
            int sz = Ui.dp(this, 32);
            sw.setBackgroundDrawable(Ui.round(this, Prefs.COLORS[i], 16, 0, 0));
            sw.setClickable(true);
            sw.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    DisplayPrefs.setColorIndex(idx);
                    applyOverlayDisplay();
                    refreshSettingButtons();
                    toast("悬浮窗字色: " + Prefs.COLOR_NAMES[idx]);
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(sz, sz);
            lp.rightMargin = Ui.dp(this, 10);
            ovColorRow.addView(sw, lp);
            ovColorButtons.add(sw);
        }
        box.addView(ovColorRow);

        box.addView(sectionTitle("悬浮窗历史歌词"));
        LinearLayout ovHistRow = new LinearLayout(this);
        ovHistRow.setOrientation(LinearLayout.HORIZONTAL);
        String[] ovHistNames = {"单句", "前1句", "前2句", "前3句"};
        for (int i = 0; i < ovHistNames.length; i++) {
            final int n = i;
            TextView b = Ui.pill(this, ovHistNames[i], 12);
            b.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    DisplayPrefs.setShowHistory(n > 0);
                    DisplayPrefs.setPrevLines(n == 0 ? 1 : n);
                    applyOverlayDisplay();
                    refreshSettingButtons();
                }
            });
            LinearLayout.LayoutParams lp = Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.weight = 1f;
            lp.rightMargin = Ui.dp(this, 6);
            ovHistRow.addView(b, lp);
            ovHistButtons.add(b);
        }
        box.addView(ovHistRow);

        box.addView(sectionTitle("悬浮窗预告歌词"));
        LinearLayout ovPrevRow = new LinearLayout(this);
        ovPrevRow.setOrientation(LinearLayout.HORIZONTAL);
        String[] ovPrevNames = {"关闭", "后1句", "后2句"};
        for (int i = 0; i < ovPrevNames.length; i++) {
            final int n = i;
            TextView b = Ui.pill(this, ovPrevNames[i], 12);
            b.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    DisplayPrefs.setPreviewLines(n);
                    applyOverlayDisplay();
                    refreshSettingButtons();
                }
            });
            LinearLayout.LayoutParams lp = Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.weight = 1f;
            lp.rightMargin = Ui.dp(this, 6);
            ovPrevRow.addView(b, lp);
            ovPreviewButtons.add(b);
        }
        box.addView(ovPrevRow);

        box.addView(sectionTitle("悬浮窗对齐"));
        LinearLayout ovAlignRow = new LinearLayout(this);
        ovAlignRow.setOrientation(LinearLayout.HORIZONTAL);

        btnOvAlignCenter = Ui.pill(this, "居中对齐", 12);
        btnOvAlignCenter.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                DisplayPrefs.setAlignLeft(false);
                applyOverlayDisplay();
                refreshSettingButtons();
            }
        });
        LinearLayout.LayoutParams oc = Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT);
        oc.weight = 1f;
        oc.rightMargin = Ui.dp(this, 6);
        ovAlignRow.addView(btnOvAlignCenter, oc);

        btnOvAlignLeft = Ui.pill(this, "左对齐", 12);
        btnOvAlignLeft.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                DisplayPrefs.setAlignLeft(true);
                applyOverlayDisplay();
                refreshSettingButtons();
            }
        });
        LinearLayout.LayoutParams ol = Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT);
        ol.weight = 1f;
        ovAlignRow.addView(btnOvAlignLeft, ol);
        box.addView(ovAlignRow);

        return box;
    }

    // ---------------- 系统页 ----------------

    private View buildSystemSettings() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = Ui.dp(this, 18);
        box.setPadding(p, p, p, p);

        box.addView(sectionTitle("工具"));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);

        TextView bDbg = Ui.pill(this, "调试/诊断", 12);
        bDbg.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setSettingsVisible(false);
                debugText.setText(buildDiagnostics());
                debugDrawer.setVisibility(View.VISIBLE);
            }
        });
        LinearLayout.LayoutParams bl1 = Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT);
        bl1.weight = 1f;
        bl1.rightMargin = Ui.dp(this, 6);
        row.addView(bDbg, bl1);

        TextView bSys = Ui.pill(this, "系统设置", 12);
        bSys.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    startActivity(new Intent(android.provider.Settings.ACTION_SETTINGS)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                } catch (Throwable t) {
                    toast("打不开系统设置");
                }
            }
        });
        LinearLayout.LayoutParams bl2 = Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT);
        bl2.weight = 1f;
        row.addView(bSys, bl2);
        box.addView(row);

        box.addView(sectionTitle("关于"));
        LinearLayout aboutRow = new LinearLayout(this);
        aboutRow.setOrientation(LinearLayout.HORIZONTAL);

        TextView bAbout = Ui.pill(this, "免责声明 / 关于", 12);
        bAbout.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showAbout();
            }
        });
        LinearLayout.LayoutParams abLp = Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT);
        abLp.weight = 1f;
        abLp.rightMargin = Ui.dp(this, 10);
        aboutRow.addView(bAbout, abLp);

        TextView bMail = Ui.pill(this, "复制反馈邮箱", 12);
        bMail.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                copy(ABOUT_EMAIL);
                toast("邮箱已复制: " + ABOUT_EMAIL);
            }
        });
        LinearLayout.LayoutParams mlLp = Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT);
        mlLp.weight = 1f;
        aboutRow.addView(bMail, mlLp);
        box.addView(aboutRow);

        TextView tvNote = Ui.text(this,
                "本软件为个人独立开发的第三方工具，与车机厂商无关联；仅供个人学习研究。",
                10, 0xFF718096, false);
        tvNote.setPadding(0, Ui.dp(this, 8), 0, 0);
        box.addView(tvNote);

        box.addView(sectionTitle("歌词缓存"));
        TextView bClearLrc = Ui.pill(this, "清空本地歌词缓存", 12);
        bClearLrc.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                ProbeService svc = ProbeService.instance();
                if (svc != null) {
                    svc.clearLrcCache();
                    toast("已清空歌词缓存");
                } else {
                    toast("服务未运行");
                }
                refreshSettingButtons();
            }
        });
        LinearLayout.LayoutParams bcLp = Ui.lp(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        bcLp.topMargin = Ui.dp(this, 6);
        box.addView(bClearLrc, bcLp);

        box.addView(sectionTitle("桌面"));
        LinearLayout deskRow = new LinearLayout(this);
        deskRow.setOrientation(LinearLayout.HORIZONTAL);

        TextView bHome = Ui.pill(this, "返回原厂桌面", 12);
        bHome.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!launchFactoryHome()) {
                    toast("没找到原厂桌面候选");
                }
            }
        });
        LinearLayout.LayoutParams bl3 = Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT);
        bl3.weight = 1f;
        bl3.rightMargin = Ui.dp(this, 10);
        deskRow.addView(bHome, bl3);

        TextView bClock = Ui.pill(this, "时钟显示/隐藏", 12);
        bClock.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Prefs.setShowClock(!Prefs.showClock());
                boolean show = Prefs.showClock();
                if (tvClock != null) {
                    tvClock.setVisibility(show ? View.VISIBLE : View.GONE);
                }
                if (tvDate != null) {
                    tvDate.setVisibility(show ? View.VISIBLE : View.GONE);
                }
                if (tvWeek != null) {
                    tvWeek.setVisibility(show ? View.VISIBLE : View.GONE);
                }
                toast(show ? "时钟: 显示" : "时钟: 隐藏");
            }
        });
        LinearLayout.LayoutParams bl4 = Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT);
        bl4.weight = 1f;
        deskRow.addView(bClock, bl4);
        box.addView(deskRow);

        return box;
    }

    // ==================================================================
    //  调试抽屉
    // ==================================================================

    private FrameLayout buildDebugDrawer() {
        FrameLayout layer = new FrameLayout(this);
        layer.setBackgroundColor(0xF20B0D12);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = Ui.dp(this, 24);
        box.setPadding(p, p, p, p);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(Ui.text(this, "诊断", 18, Ui.TEXT_MAIN, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView close = Ui.pill(this, "关闭", 12);
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                debugDrawer.setVisibility(View.GONE);
            }
        });
        head.addView(close);
        box.addView(head);

        ScrollView sv = new ScrollView(this);
        debugText = Ui.text(this, "", 11, 0xFFB8C0CE, false);
        debugText.setTypeface(Typeface.MONOSPACE);
        debugText.setTextIsSelectable(true);
        debugText.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 10));
        sv.addView(debugText);
        box.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.addView(debugBtn("复制诊断", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                copy(debugText.getText().toString());
            }
        }));
        row.addView(debugBtn("刷新", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                debugText.setText(buildDiagnostics());
            }
        }));
        row.addView(debugBtn("测媒体键", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sendMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE);
                toast("已发送 PLAY_PAUSE");
            }
        }));
        box.addView(row);

        layer.addView(box, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return layer;
    }

    private abstract static class SimpleSeekListener implements SeekBar.OnSeekBarChangeListener {
        @Override
        public void onStartTrackingTouch(SeekBar seekBar) {
        }

        @Override
        public void onStopTrackingTouch(SeekBar seekBar) {
        }
    }

    private SeekBar addSeek(LinearLayout parent, String label) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 10));

        TextView lab = Ui.text(this, label, 12, Ui.TEXT_DIM, false);
        lab.setWidth(Ui.dp(this, 90));
        row.addView(lab);

        SeekBar sb = new SeekBar(this);
        sb.setMax(100);
        Ui.styleSeekBar(this, sb);
        row.addView(sb);

        TextView val = Ui.text(this, "", 12, Ui.TEXT_MAIN, false);
        val.setWidth(Ui.dp(this, 70));
        val.setGravity(Gravity.RIGHT);
        row.addView(val);
        sb.setTag(val);

        parent.addView(row);
        return sb;
    }

    private TextView debugBtn(String label, View.OnClickListener l) {
        TextView t = Ui.pill(this, label, 12);
        t.setOnClickListener(l);
        LinearLayout.LayoutParams lp = Ui.lp(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = Ui.dp(this, 8);
        t.setLayoutParams(lp);
        return t;
    }

    // ==================================================================
    //  应用设置
    // ==================================================================

    private void applyAllPrefs() {
        applyFontAndColor();
        applyAlign();
        applyDim();
        refreshSettingButtons();
        lastLyricKey = "";
        syncLyric();
    }

    /**
     * 应用歌词字号与配色。
     *
     * <p>这里带一个"垂直防溢出"逻辑：当同屏行数多（前3句历史 + 后2句预告 = 6 行）
     * 且字号又调得很大时，按可用高度把**副歌词**（历史/预告）等比压缩并收紧行距，
     * 保证整块歌词始终装在舞台内，不会顶穿上下分割线。
     *
     * <p>当前主歌词的字号**永远不动** —— 那是用户自己调的。
     */
    private void applyFontAndColor() {
        int sp = Prefs.lyricFontSp();
        int color = Prefs.lyricColor();

        if (tvCur != null) {
            tvCur.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
            tvCur.setTextColor(color);
        }

        int histCount = Prefs.historyLines();
        int pvCount = Prefs.previewLines();
        int total = 1 + histCount + pvCount;

        // 可用高度: 屏幕高 - 页面上内边距/标题栏/播控栏/卡片内边距
        float avail;
        try {
            avail = getResources().getDisplayMetrics().heightPixels - Ui.dp(this, 170);
        } catch (Throwable t) {
            avail = 480;
        }

        // 逐步压缩，直到装得下（下限 0.55，避免文字小到看不清）
        float squeeze = 1f;
        for (int i = 0; i < 8; i++) {
            float sec = sp * 0.52f * squeeze;
            float need = sp * 1.25f + (total - 1) * sec * 1.35f + Ui.dp(this, 24);
            if (need <= avail || squeeze <= 0.55f) {
                break;
            }
            squeeze -= 0.07f;
        }

        float s1 = sp * 0.56f * squeeze;
        float s2 = sp * 0.50f * squeeze;
        float s3 = sp * 0.45f * squeeze;
        if (squeeze < 0.99f) {
            // 压缩时才给副歌词设上限，正常情况保持原来的比例观感
            s1 = Math.min(s1, 30f);
            s2 = Math.min(s2, 28f);
            s3 = Math.min(s3, 26f);
        }
        s1 = Math.max(12f, s1);
        s2 = Math.max(11f, s2);
        s3 = Math.max(10f, s3);

        if (tvHist1 != null) {
            tvHist1.setTextSize(TypedValue.COMPLEX_UNIT_SP, Math.round(s1));
            tvHist1.setTextColor(color);
        }
        if (tvHist2 != null) {
            tvHist2.setTextSize(TypedValue.COMPLEX_UNIT_SP, Math.round(s2));
            tvHist2.setTextColor(color);
        }
        if (tvHist3 != null) {
            tvHist3.setTextSize(TypedValue.COMPLEX_UNIT_SP, Math.round(s3));
            tvHist3.setTextColor(color);
        }
        // 由近及远渐进变淡（历史与预告对称）
        if (tvHist1 != null) {
            tvHist1.setAlpha(0.72f);
        }
        if (tvHist2 != null) {
            tvHist2.setAlpha(0.52f);
        }
        if (tvHist3 != null) {
            tvHist3.setAlpha(0.36f);
        }
        if (tvNext1 != null) {
            tvNext1.setAlpha(0.55f);
        }
        if (tvNext2 != null) {
            tvNext2.setAlpha(0.38f);
        }

        if (tvNext1 != null) {
            tvNext1.setTextSize(TypedValue.COMPLEX_UNIT_SP, Math.round(s1));
            tvNext1.setTextColor(color);
        }
        if (tvNext2 != null) {
            tvNext2.setTextSize(TypedValue.COMPLEX_UNIT_SP, Math.round(s2));
            tvNext2.setTextColor(color);
        }

        // 压缩时同时收紧行距
        int curTop = squeeze < 0.99f ? 6 : 10;
        int nxtTop = squeeze < 0.99f ? 6 : 12;
        try {
            if (tvCur != null) {
                LinearLayout.LayoutParams p1 =
                        (LinearLayout.LayoutParams) tvCur.getLayoutParams();
                p1.topMargin = Ui.dp(this, curTop);
                tvCur.setLayoutParams(p1);
            }
            if (tvNext1 != null) {
                LinearLayout.LayoutParams p2 =
                        (LinearLayout.LayoutParams) tvNext1.getLayoutParams();
                p2.topMargin = Ui.dp(this, nxtTop);
                tvNext1.setLayoutParams(p2);
            }
        } catch (Throwable ignored) {
        }
    }

    private void applyAlign() {
        int g = Prefs.alignLeft() ? Gravity.LEFT : Gravity.CENTER;
        if (tvCur != null) {
            tvCur.setGravity(g);
        }
        if (tvHist1 != null) {
            tvHist1.setGravity(g);
        }
        if (tvHist2 != null) {
            tvHist2.setGravity(g);
        }
        if (tvHist3 != null) {
            tvHist3.setGravity(g);
        }
        if (tvNext1 != null) {
            tvNext1.setGravity(g);
        }
        if (tvNext2 != null) {
            tvNext2.setGravity(g);
        }
    }

    private void applyDim() {
        if (dimmer != null) {
            dimmer.setAlpha(Prefs.dimAlpha() / 255f);
            dimmer.setVisibility(Prefs.dimIndex() == 0 ? View.GONE : View.VISIBLE);
        }
    }

    private void refreshSettingButtons() {
        int sp = Prefs.lyricFontSp();
        for (int i = 0; i < fontButtons.size(); i++) {
            boolean on = Prefs.fontSteps()[i] == sp;
            fontButtons.get(i).setBackgroundDrawable(on
                    ? Ui.round(this, Ui.ACCENT, 14, 1f, Ui.ACCENT) : Ui.pillBg(this));
        }
        int ci = Prefs.colorIndex();
        for (int i = 0; i < colorButtons.size(); i++) {
            boolean on = i == ci;
            // 浅色块配白环等于没画, 按亮度自动换深环
            int ring = isLight(Prefs.COLORS[i]) ? 0xFF303845 : 0xFFFFFFFF;
            colorButtons.get(i).setBackgroundDrawable(
                    Ui.round(this, Prefs.COLORS[i], 17, on ? 2.5f : 0f, ring));
        }
        int hl = Prefs.historyLines();
        for (int i = 0; i < histButtons.size(); i++) {
            histButtons.get(i).setBackgroundDrawable(i == hl
                    ? Ui.round(this, Ui.ACCENT, 14, 1f, Ui.ACCENT) : Ui.pillBg(this));
        }
        if (btnAlignCenter != null) {
            btnAlignCenter.setBackgroundDrawable(!Prefs.alignLeft()
                    ? Ui.round(this, Ui.ACCENT, 14, 1f, Ui.ACCENT) : Ui.pillBg(this));
        }
        if (btnAlignLeft != null) {
            btnAlignLeft.setBackgroundDrawable(Prefs.alignLeft()
                    ? Ui.round(this, Ui.ACCENT, 14, 1f, Ui.ACCENT) : Ui.pillBg(this));
        }
        int pv = Prefs.previewLines();
        for (int i = 0; i < previewButtons.size(); i++) {
            previewButtons.get(i).setBackgroundDrawable(i == pv
                    ? Ui.round(this, Ui.ACCENT, 14, 1f, Ui.ACCENT) : Ui.pillBg(this));
        }

        int di = Prefs.dimIndex();
        for (int i = 0; i < dimButtons.size(); i++) {
            dimButtons.get(i).setBackgroundDrawable(i == di
                    ? Ui.round(this, Ui.ACCENT, 14, 1f, Ui.ACCENT) : Ui.pillBg(this));
        }

        refreshOverlayValues();

        int om = Prefs.overlayMode();
        for (int i = 0; i < overlayModeButtons.size(); i++) {
            overlayModeButtons.get(i).setBackgroundDrawable(i == om
                    ? Ui.round(this, Ui.ACCENT, 14, 1f, Ui.ACCENT) : Ui.pillBg(this));
        }
        if (btnLock != null) {
            boolean locked = Prefs.overlayLocked();
            btnLock.setText(locked ? "已锁定" : "锁定位置");
            btnLock.setBackgroundDrawable(locked
                    ? Ui.round(this, Ui.ACCENT, 14, 1f, Ui.ACCENT) : Ui.pillBg(this));
        }
        int oc = DisplayPrefs.colorIndex();
        for (int i = 0; i < ovColorButtons.size(); i++) {
            boolean on = i == oc;
            int ring = isLight(Prefs.COLORS[i]) ? 0xFF303845 : 0xFFFFFFFF;
            ovColorButtons.get(i).setBackgroundDrawable(
                    Ui.round(this, Prefs.COLORS[i], 16, on ? 2.5f : 0f, ring));
        }
        int oh = DisplayPrefs.showHistory() ? Math.max(1, DisplayPrefs.prevLines()) : 0;
        for (int i = 0; i < ovHistButtons.size(); i++) {
            ovHistButtons.get(i).setBackgroundDrawable(i == oh
                    ? Ui.round(this, Ui.ACCENT, 14, 1f, Ui.ACCENT) : Ui.pillBg(this));
        }
        int opv = DisplayPrefs.previewLines();
        for (int i = 0; i < ovPreviewButtons.size(); i++) {
            ovPreviewButtons.get(i).setBackgroundDrawable(i == opv
                    ? Ui.round(this, Ui.ACCENT, 14, 1f, Ui.ACCENT) : Ui.pillBg(this));
        }

        if (btnOvAlignCenter != null) {
            btnOvAlignCenter.setBackgroundDrawable(!DisplayPrefs.alignLeft()
                    ? Ui.round(this, Ui.ACCENT, 14, 1f, Ui.ACCENT) : Ui.pillBg(this));
        }
        if (btnOvAlignLeft != null) {
            btnOvAlignLeft.setBackgroundDrawable(DisplayPrefs.alignLeft()
                    ? Ui.round(this, Ui.ACCENT, 14, 1f, Ui.ACCENT) : Ui.pillBg(this));
        }
    }

    private void switchPage(boolean lyrics) {
        if (stageView == null) {
            // 极端兜底: 布局还没建好
            showLyricPage = lyrics;
            pageLyrics.setVisibility(lyrics ? View.VISIBLE : View.INVISIBLE);
            pageApps.setVisibility(lyrics ? View.INVISIBLE : View.VISIBLE);
            updateDockPageState(lyrics);
            return;
        }
        if (pageAnimating) {
            settlePages();                 // 上一段动画没跑完, 先落位再开始新的
        }
        if (lyrics == showLyricPage) {
            updateDockPageState(lyrics);   // 已经在这一页, 只同步按钮状态
            return;
        }
        showLyricPage = lyrics;
        updateDockPageState(lyrics);
        if (!lyrics) {
            loadApps(systemMode);
        }
        animatePageSwitch(lyrics);
    }

    private void updateDockPageState(boolean lyrics) {
        if (btnLyrics == null || btnDrawer == null) {
            return;
        }
        btnLyrics.setBackgroundDrawable(lyrics
                ? Ui.roundedSelector(this, 0xFF3B82F6, 0xFF2563EB, 18f, 0xFF3B82F6)
                : Ui.roundedSelector(this, 0xFF1E2330, 0xFF2C3347, 18f, 0xFF2E3648));
        btnDrawer.setBackgroundDrawable(!lyrics
                ? Ui.roundedSelector(this, 0xFF3B82F6, 0xFF2563EB, 18f, 0xFF3B82F6)
                : Ui.roundedSelector(this, 0xFF1E2330, 0xFF2C3347, 18f, 0xFF2E3648));
    }

    /**
     * 舞台上下滑动切换。
     *
     * <p>这台车机 GLES 3.0 但系统关掉了硬件加速, 所以两页都套一层
     * {@link View#LAYER_TYPE_SOFTWARE}: 先把整页画进位图, 动画每帧只做贴图,
     * 不重画里面的文字。层在动画结束时立刻释放。
     *
     * <p>不做 alpha 渐变 —— 软件渲染下整屏半透明混合的代价比位移高得多。
     */
    private void animatePageSwitch(final boolean toLyrics) {
        final int h = stageView.getHeight() > 0
                ? stageView.getHeight()
                : getResources().getDisplayMetrics().heightPixels;

        startFrameProbe(toLyrics ? "舞台切回歌词" : "舞台切到抽屉", 380);

        final int seq = ++pageAnimSeq;
        pageAnimating = true;
        // ★ 不再给两页套离屏图层。
        //   实车日志: 单次切换稳定 50~55fps, 但 2 秒内连点 10 次时会掉到 5~10fps,
        //   因为每次都要重新分配两张 1280x672 纹理(各约 3.4MB), 直接引发 GC 抖动。
        //   硬件加速已确认开启, 纯 translationY 由 GPU 合成, 不需要图层。

        final View in = toLyrics ? pageLyrics : pageApps;
        final View out = toLyrics ? pageApps : pageLyrics;

        // ★ 关键: ViewPropertyAnimator 是每个 View 复用的对象, 上一次挂的监听器
        //   会一直留在上面。不清掉的话, 某个页面在"上一次当滑出页"时挂的
        //   setVisibility(GONE) 会在这一轮它当滑入页时执行 —— 刚滑进来就把自己藏了,
        //   表现就是右侧内容整块消失且再也回不来。
        pageLyrics.animate().setListener(null);
        pageApps.animate().setListener(null);

        in.setVisibility(View.VISIBLE);
        in.setTranslationY(toLyrics ? -h : h);

        in.animate().translationY(0f)
                .setDuration(260)
                .setInterpolator(new DecelerateInterpolator(2.2f))
                .start();
        out.animate().translationY(toLyrics ? h : -h)
                .setDuration(260)
                .setInterpolator(new DecelerateInterpolator(2.2f))
                .setListener(new AnimatorListenerAdapter() {
                    @Override
                    public void onAnimationEnd(Animator a) {
                        if (seq != pageAnimSeq) {
                            return;         // 已被新一轮切换取代
                        }
                        settlePages();
                    }
                }).start();
    }

    /**
     * 把两页立刻落到"已切换完成"的状态。
     *
     * <p>可见性一律按 {@link #showLyricPage} 重新对齐, 而不是按"谁是 in/out" ——
     * 这样即使有遗漏的动画监听器跑错, 最终状态也一定是自洽的。
     */
    private void settlePages() {
        pageAnimSeq++;                      // 让所有在途回调失效
        pageLyrics.animate().cancel();
        pageApps.animate().cancel();
        pageLyrics.animate().setListener(null);
        pageApps.animate().setListener(null);
        pageAnimating = false;
        pageLyrics.setTranslationY(0f);
        pageApps.setTranslationY(0f);
        pageLyrics.setVisibility(showLyricPage ? View.VISIBLE : View.INVISIBLE);
        pageApps.setVisibility(showLyricPage ? View.INVISIBLE : View.VISIBLE);
        releasePageLayers();
        XLog.v("DesktopActivity", "舞台落位: 歌词页="
                + (showLyricPage ? "显示" : "隐藏"));
    }

    private void applyPageLayer(View v) {
        try {
            boolean hw = v.isHardwareAccelerated();
            v.setLayerType(hw ? View.LAYER_TYPE_HARDWARE : View.LAYER_TYPE_SOFTWARE, null);
            XLog.v("Perf", "舞台图层: " + (hw ? "硬件" : "软件"));
        } catch (Throwable t) {
            XLog.w("DesktopActivity", "舞台图层失败: " + t);
        }
    }

    private void releasePageLayers() {
        try {
            if (pageLyrics != null) {
                pageLyrics.setLayerType(View.LAYER_TYPE_NONE, null);
            }
            if (pageApps != null) {
                pageApps.setLayerType(View.LAYER_TYPE_NONE, null);
            }
        } catch (Throwable ignored) {
        }
    }

    // ==================================================================
    //  Dock 槽位
    // ==================================================================

    private void initDefaults() {
        // 隐藏名单要在启动时就建好, 否则"纯净模式"从一开场就是失效的
        initDefaultHidden();

        if (Prefs.defaultsInited()) {
            return;
        }
        try {
            String[] guess = {"carlife", "autonavi", "com.android.settings", "music"};
            PackageManager pm = getPackageManager();
            Intent main = new Intent(Intent.ACTION_MAIN);
            main.addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> all = pm.queryIntentActivities(main, 0);
            int slot = 0;
            for (String key : guess) {
                if (slot >= SLOTS) {
                    break;
                }
                for (ResolveInfo ri : all) {
                    String pn = ri.activityInfo.packageName;
                    if (pn != null && pn.toLowerCase(Locale.US).contains(key)) {
                        Prefs.bind(slot, pn, ri.activityInfo.name);
                        slot++;
                        break;
                    }
                }
            }
            Prefs.setDefaultsInited();
        } catch (Throwable ignored) {
        }
    }

    private void refreshDockSlots() {
        for (int i = 0; i < SLOTS; i++) {
            LinearLayout box = slotBox[i];
            ImageView icon = slotIcon[i];
            if (box == null || icon == null) {
                continue;
            }
            String pkg = Prefs.pkg(i);
            if (pkg.length() == 0) {
                icon.setImageDrawable(null);
                continue;
            }
            try {
                icon.setImageDrawable(getPackageManager().getApplicationIcon(pkg));
            } catch (Throwable t) {
                icon.setImageDrawable(null);
            }
        }
    }

    private void onSlotClick(int slot) {
        if (!Prefs.isBound(slot)) {
            showAppPicker(slot);
            return;
        }
        try {
            Intent i = new Intent();
            i.setComponent(new ComponentName(Prefs.pkg(slot), Prefs.cls(slot)));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Throwable t) {
            try {
                Intent i = getPackageManager().getLaunchIntentForPackage(Prefs.pkg(slot));
                if (i != null) {
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(i);
                    return;
                }
            } catch (Throwable ignored) {
            }
            toast("打不开这个应用");
        }
    }

    private void showAppPicker(final int slot) {
        final List<ResolveInfo> apps;
        try {
            Intent main = new Intent(Intent.ACTION_MAIN);
            main.addCategory(Intent.CATEGORY_LAUNCHER);
            apps = getPackageManager().queryIntentActivities(main, 0);
        } catch (Throwable t) {
            toast("读取应用列表失败");
            return;
        }
        final List<String> labels = new ArrayList<String>();
        final List<String> pkgs = new ArrayList<String>();
        final List<String> clss = new ArrayList<String>();
        labels.add("（清空）");
        pkgs.add("");
        clss.add("");
        for (ResolveInfo ri : apps) {
            labels.add(ri.loadLabel(getPackageManager()) + "\n" + ri.activityInfo.packageName);
            pkgs.add(ri.activityInfo.packageName);
            clss.add(ri.activityInfo.name);
        }
        new AlertDialog.Builder(this)
                .setTitle("Dock " + (slot + 1))
                .setItems(labels.toArray(new String[0]),
                        new android.content.DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(android.content.DialogInterface d, int which) {
                                if (pkgs.get(which).length() == 0) {
                                    Prefs.clear(slot);
                                } else {
                                    Prefs.bind(slot, pkgs.get(which), clss.get(which));
                                }
                                refreshDockSlots();
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    // ==================================================================
    //  时钟 / 播控 / 逃生舱
    // ==================================================================

    private void updateClock() {
        Date now = new Date();
        if (tvClock != null) {
            tvClock.setText(TIME_FMT.format(now));
        }
        if (tvDate != null) {
            tvDate.setText(DATE_FMT.format(now));
        }
        if (tvWeek != null) {
            tvWeek.setText(WEEK_FMT.format(now));
        }
    }

    /**
     * 播控: 优先走车机蓝牙服务自己的 play()/pause()/next()/prev()。
     *
     * <p>之前用 AudioManager.dispatchMediaKeyEvent 完全无效 —— 那只是把媒体键
     * 丢给系统里"注册了媒体按钮接收器"的应用, 车机上没有这个接收者, 事件直接消失。
     */
    private void sendMediaKey(int keyCode) {
        String action = null;
        if (keyCode == KeyEvent.KEYCODE_MEDIA_NEXT) {
            action = "next";
        } else if (keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS) {
            action = "prev";
        } else if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
            action = "playPause";
        }
        ProbeService svc = ProbeService.instance();
        if (svc != null && action != null) {
            // 只写日志, 不再弹测试提示
            svc.sendControl(action);
            return;
        }
        // 服务没起来: 退回系统媒体键(可能无效, 但聊胜于无)
        try {
            AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, keyCode));
                am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, keyCode));
                toast("歌词服务未运行, 已试系统媒体键");
            }
        } catch (Throwable t) {
            toast("播控失败: " + t);
        }
    }

    private boolean launchFactoryHome() {
        try {
            Intent home = new Intent(Intent.ACTION_MAIN);
            home.addCategory(Intent.CATEGORY_HOME);
            List<ResolveInfo> list = getPackageManager().queryIntentActivities(home, 0);
            for (ResolveInfo ri : list) {
                String pn = ri.activityInfo.packageName;
                if (pn == null || pn.equals(getPackageName())) {
                    continue;
                }
                Intent i = new Intent(Intent.ACTION_MAIN);
                i.addCategory(Intent.CATEGORY_HOME);
                i.setComponent(new ComponentName(pn, ri.activityInfo.name));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    // ==================================================================
    //  诊断
    // ==================================================================

    private String buildDiagnostics() {
        StringBuilder sb = new StringBuilder(2048);
        try {
            DisplayMetrics app = getResources().getDisplayMetrics();
            DisplayMetrics real = new DisplayMetrics();
            if (Build.VERSION.SDK_INT >= 17) {
                getWindowManager().getDefaultDisplay().getRealMetrics(real);
            }
            sb.append("=== 环境 ===\n");
            sb.append("SDK     : ").append(Build.VERSION.SDK_INT).append("  ")
                    .append(Build.VERSION.RELEASE).append('\n');
            sb.append("机型    : ").append(Build.MANUFACTURER).append(' ')
                    .append(Build.MODEL).append('\n');
            sb.append("屏幕app : ").append(app.widthPixels).append('x').append(app.heightPixels)
                    .append("  density=").append(app.density).append('\n');
            sb.append("屏幕real: ").append(real.widthPixels).append('x').append(real.heightPixels)
                    .append("  density=").append(real.density).append('\n');
            sb.append("状态栏差: ").append(real.heightPixels - app.heightPixels).append(" px\n");
            int flags = getWindow().getAttributes().flags;
            sb.append("全屏标志: ")
                    .append((flags & WindowManager.LayoutParams.FLAG_FULLSCREEN) != 0 ? "有" : "无")
                    .append('\n');

            sb.append("\n=== 歌词引擎 ===\n");
            sb.append("服务运行: ").append(ProbeService.isRunning() ? "是" : "否").append('\n');
            sb.append("蓝牙连接: ").append(ProbeService.isAnwConnected() ? "是" : "否").append('\n');
            sb.append("当前歌词: ").append(ProbeService.currentLine()).append('\n');
            sb.append("当前歌曲: ").append(ProbeService.songInfo()).append('\n');
            sb.append("歌词行数: ").append(ProbeService.lineHistory().size()).append('\n');
            sb.append("日志文件: ").append(XLog.logPath()).append('\n');

            sb.append("\n=== 桌面参数 ===\n");
            sb.append("主歌词字号: ").append(Prefs.lyricFontSp()).append("sp\n");
            sb.append("高亮颜色: ")
                    .append(Prefs.COLOR_NAMES[Math.max(0, Math.min(Prefs.COLOR_NAMES.length - 1,
                            Prefs.colorIndex()))]).append('\n');
            sb.append("历史行数: ").append(Prefs.historyLines()).append('\n');
            sb.append("对齐: ").append(Prefs.alignLeft() ? "左" : "居中").append('\n');
            sb.append("护眼: ").append(100 - Prefs.dimIndex() * 20).append("%\n");

            sb.append("\n=== HOME 候选 ===\n");
            Intent home = new Intent(Intent.ACTION_MAIN);
            home.addCategory(Intent.CATEGORY_HOME);
            List<ResolveInfo> homes = getPackageManager().queryIntentActivities(home, 0);
            for (ResolveInfo ri : homes) {
                boolean self = getPackageName().equals(ri.activityInfo.packageName);
                sb.append(self ? "  [本机] " : "  [原厂] ")
                        .append(ri.activityInfo.packageName).append(" / ")
                        .append(ri.activityInfo.name).append('\n');
            }

            sb.append("\n=== 反馈 ===\n");
            sb.append("邮箱: ").append(ABOUT_EMAIL).append('\n');
            try {
                sb.append("版本: ").append(getPackageManager()
                        .getPackageInfo(getPackageName(), 0).versionName).append('\n');
            } catch (Throwable ignored) {
            }

            sb.append("\n=== Dock ===\n");
            for (int i = 0; i < SLOTS; i++) {
                sb.append("  ").append(i + 1).append(": ")
                        .append(Prefs.isBound(i) ? Prefs.pkg(i) : "(空)").append('\n');
            }
        } catch (Throwable t) {
            sb.append("\n[诊断异常] ").append(t).append('\n');
        }
        return sb.toString();
    }

    // ==================================================================

    /**
     * 设置面板唯一的显示/隐藏入口。
     *
     * <p>为什么不各写各的：打开面板时要把右上角按钮藏掉（否则透过半透明面板会重影），
     * 关闭时必须成对恢复。之前有 4 条关闭路径，只给 1 条加了恢复逻辑，
     * 于是「调试/诊断」和返回键这两条路径一关，右上角按钮就永久消失了。
     */
    private void setSettingsVisible(boolean show) {
        if (settingsPanel == null) {
            return;
        }

        final int seq = ++settingsAnimSeq;
        final int w = Ui.dp(this, 380);
        final FrameLayout scrim = settingsPanel;
        final FrameLayout drawer = settingsDrawer;

        startFrameProbe(show ? "设置面板打开" : "设置面板关闭", 320);

        if (show) {
            scrim.setVisibility(View.VISIBLE);
            // 遮罩不再做逐帧 Alpha 渐变: 全屏 1280x672 每帧重绘纯属浪费填充率。
            // 直接给固定半透明, 只让右侧 380dp 的抽屉滑动。
            setShadeAlpha(0x66);
            if (drawer != null) {
                applyDrawerLayer(drawer);
                drawer.setTranslationX(w);
                drawer.animate().translationX(0f)
                        .setDuration(240)
                        .setInterpolator(new DecelerateInterpolator(2.2f))
                        .withLayer()
                        .setListener(new AnimatorListenerAdapter() {
                            @Override
                            public void onAnimationEnd(Animator a) {
                                if (seq != settingsAnimSeq || drawer == null) {
                                    return;
                                }
                                drawer.setLayerType(View.LAYER_TYPE_NONE, null);
                            }
                        }).start();
            }
            if (btnSettingsTop != null) {
                btnSettingsTop.setVisibility(View.INVISIBLE);
            }
        } else {
            if (drawer != null) {
                applyDrawerLayer(drawer);
                drawer.animate().translationX(w)
                        .setDuration(200)
                        .setInterpolator(new DecelerateInterpolator(1.8f))
                        .withLayer()
                        .setListener(new AnimatorListenerAdapter() {
                            @Override
                            public void onAnimationEnd(Animator a) {
                                if (seq != settingsAnimSeq) {
                                    return;         // 已被新的开合请求取代
                                }
                                if (drawer != null) {
                                    drawer.setLayerType(View.LAYER_TYPE_NONE, null);
                                    drawer.setTranslationX(0f);
                                }
                                scrim.setVisibility(View.INVISIBLE);
                                setShadeAlpha(0x66);
                                if (btnSettingsTop != null) {
                                    btnSettingsTop.setVisibility(View.VISIBLE);
                                }
                            }
                        }).start();
            } else {
                scrim.setVisibility(View.INVISIBLE);
                if (btnSettingsTop != null) {
                    btnSettingsTop.setVisibility(View.VISIBLE);
                }
            }
        }
    }

    /**
     * 给抽屉加"动画期间可缓存"的图层。
     *
     * <p>有硬件加速时用硬件层; 这台车机是软件渲染, 就退回软件层:
     * 把 380x672 的抽屉先画进一张位图, 动画每帧只做贴图, 不用重画整棵视图树。
     * 用完在动画结束时清掉, 否则一直占内存。
     */
    private void applyDrawerLayer(View drawer) {
        try {
            boolean hw = drawer.isHardwareAccelerated();
            drawer.setLayerType(hw ? View.LAYER_TYPE_HARDWARE : View.LAYER_TYPE_SOFTWARE, null);
            XLog.v("Perf", "抽屉图层: " + (hw ? "硬件" : "软件"));
        } catch (Throwable t) {
            XLog.w("DesktopActivity", "设置图层失败: " + t);
        }
    }

    /**
     * 统计接下来 ms 毫秒内真实绘制了多少帧。
     *
     * <p>软件渲染下没有别的办法知道动画流不流畅, 直接数帧最可靠:
     * 320ms 内 19 帧 ≈ 60fps, 10 帧 ≈ 31fps, 6 帧 ≈ 19fps。
     */
    private void startFrameProbe(final String tag, final int ms) {
        try {
            final android.view.Choreographer ch = android.view.Choreographer.getInstance();
            final long start = SystemClock.uptimeMillis();
            final long end = start + ms;
            final int[] frames = {0};
            android.view.Choreographer.FrameCallback cb =
                    new android.view.Choreographer.FrameCallback() {
                        @Override
                        public void doFrame(long frameTimeNanos) {
                            frames[0]++;
                            if (SystemClock.uptimeMillis() < end) {
                                ch.postFrameCallback(this);
                            } else {
                                int fps = (int) (frames[0] * 1000L / ms);
                                XLog.i("Perf", tag + ": " + frames[0] + " 帧 / "
                                        + ms + "ms  ≈ " + fps + " fps");
                            }
                        }
                    };
            ch.postFrameCallback(cb);
        } catch (Throwable t) {
            XLog.w("DesktopActivity", "帧率探针失败: " + t);
        }
    }

    /** 遮罩底色透明度: 0(全透) ~ 0x66(原始值) */
    private void setShadeAlpha(int a) {
        if (settingsPanel == null) {
            return;
        }
        android.graphics.drawable.Drawable bg = settingsPanel.getBackground();
        if (bg != null) {
            bg.mutate().setAlpha(a);
            settingsPanel.invalidate();
        }
    }

    private void animateShade(int from, int to, int dur) {
        if (shadeAnim != null) {
            shadeAnim.cancel();
        }
        shadeAnim = ValueAnimator.ofInt(from, to);
        shadeAnim.setDuration(dur);
        shadeAnim.setInterpolator(new DecelerateInterpolator(2.2f));
        shadeAnim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator a) {
                setShadeAlpha((Integer) a.getAnimatedValue());
            }
        });
        shadeAnim.start();
    }

    /** 免责声明弹窗 */
    private void showAbout() {
        String ver = "";
        try {
            ver = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable ignored) {
        }

        StringBuilder sb = new StringBuilder(1400);
        sb.append("车机桌面  v").append(ver).append("\n");
        sb.append("包名 ").append(getPackageName()).append("\n");
        sb.append("反馈邮箱 ").append(ABOUT_EMAIL).append("\n\n");

        sb.append("【免责声明】\n\n");
        sb.append("1. 本软件为个人独立开发的第三方工具，与日产（Nissan）、")
                .append("车机厂商及任何音乐平台均无关联，未获其授权或认可。\n\n");
        sb.append("2. 本软件仅供个人学习与技术研究使用，请勿用于商业用途。\n\n");
        sb.append("3. 安装与使用风险由使用者自行承担。将本软件设为默认桌面")
                .append("可能导致车机界面异常，请确保你具备恢复原厂固件的能力，")
                .append("并在操作前备份重要数据。\n\n");
        sb.append("4. 在线歌词来自第三方公开接口，版权归原作者及版权方所有，")
                .append("本软件仅作展示，不存储、不传播音频内容。若相关方认为不妥，")
                .append("请联系上述邮箱，我会立即移除该功能。\n\n");
        sb.append("5. 本软件不收集、不上传任何个人数据。日志仅保存在车机本地，")
                .append("用于排查问题。\n\n");
        sb.append("6. 行车中请勿操作本软件界面，所有设置请在停车后完成。")
                .append("歌词仅作辅助显示，驾驶员应始终以路况为主、不得分心观看。\n\n");
        sb.append("7. 本软件按“现状”提供，不提供任何明示或暗示的担保。\n");

        final String text = sb.toString();

        TextView tv = Ui.text(this, text, 12, 0xFFD7DEE8, false);
        tv.setLineSpacing(Ui.dp(this, 3), 1.1f);
        tv.setTextIsSelectable(true);
        tv.setPadding(Ui.dp(this, 20), Ui.dp(this, 16), Ui.dp(this, 20), Ui.dp(this, 16));

        ScrollView sv = new ScrollView(this);
        sv.addView(tv, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        new AlertDialog.Builder(this)
                .setTitle("关于 · 免责声明")
                .setView(sv)
                .setPositiveButton("知道了", null)
                .setNeutralButton("复制全文", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int w) {
                        copy(text);
                        toast("已复制声明全文");
                    }
                })
                .show();
    }

    private void copy(String s) {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("diag", s));
            toast("已复制 " + s.length() + " 字符");
        } catch (Throwable t) {
            toast("复制失败: " + t);
        }
    }

    private void toast(String s) {
        try {
            Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
        }
    }
}
