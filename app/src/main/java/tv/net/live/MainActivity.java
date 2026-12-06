package tv.web.live;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.TrafficStats;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;
import android.view.GestureDetector;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.AbsListView;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * TVWeb v1.0 加载央视频 tv/home，inject.js 只留视频全屏，
 * 遥控器换台、频道列表、EPG、网速、无画面自动切 cctv.com 备用线路。
 *
 * 分辨率逻辑（已按要求改为左右键）：
 *   右键 KEYCODE_DPAD_RIGHT：清晰度 +1（1080P -> 720P -> 540P -> 1080P）
 *   左键 KEYCODE_DPAD_LEFT ：清晰度 -1（反向）
 *   播放态和列表态都生效；左键不再打开/关闭频道列表，
 *   列表改由 OK / ENTER / MENU 打开，返回键 / MENU 关闭。
 *   点清晰度那一行仍是向前循环（触屏用）。
 */
public class MainActivity extends Activity {

    private static final String TAG = "LiveTV";
    private static final String HOME = "https://www.yangshipin.cn/tv/home";
    private static final String DEFAULT_PID = "600001859"; // CCTV-1
    private static final int MIN_CHROME = 60;

    private static final long MASK_MIN_MS = 240;        // 播放后遮罩至少留 240ms 再消失
    private static final long MASK_SLOW_MS = 14000;     // 14s 还没出画面提示"还在连接"
    private static final long NO_PICTURE_MS = 20000;    // 20s 无画面走备用/重连
    private static final long NO_PICTURE_COLD_MS = 35000;// 冷启动 35s
    private static final long KEY_SETTLE_MS = 350;      // 换台防抖
    private static final long LIST_IDLE_MS = 10000;     // 列表 10s 无操作自动关闭
    private static final long SPEED_EVERY_MS = 1000;    // 网速刷新间隔
    private static final long EXIT_WINDOW_MS = 2000;    // 双击返回退出窗口

    private static final int PANEL = 300;   // 频道列表宽 dp
    private static final int ROW_DP = 60;   // 列表行高 dp
    private static final int BLUE = 0xFF3D9BFF;
    private static final int GREY = 0xFF9AA3AD;
    private static final int ROW_ON = 0xFF1F6FEB; // 选中行底色

    // 清晰度档位：顺序即右键方向，左键反向
    private static final String[] QUALITY_IDS = {"fhd", "shd", "hd"};
    private static final String[] QUALITY_NAMES = {"1080P", "720P", "540P"};

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final List<Channel> channels = new ArrayList<>();
    private final Map<String, String> epg = new HashMap<>();

    private FrameLayout root;
    private WebView web;
    private View mask;
    private TextView maskNum, maskName, maskStatus, maskSpeed;
    private LinearLayout panel;
    private ListView list;
    private TextView qualityRow;
    private ChannelAdapter adapter;
    private GestureDetector gestures;

    private SharedPreferences prefs;
    private String injectJs;
    private String currentPid = DEFAULT_PID;
    private int qualityIndex;
    private int cursor;
    private boolean touch;
    private boolean listOpen;
    private boolean waiting;
    private boolean coldLoad;
    private boolean onBackupPage;
    private boolean triedBackup;
    private boolean triedReload;
    private boolean stopped;
    private long lastBack;
    private long maskShownAt;
    private long speedAt;
    private long speedBytes;

    // 字段与同名方法共存：字段是 Runnable，方法是动作
    private final Runnable commitTune = this::commitTune;
    private final Runnable slowNotice = () -> maskStatus.setText("还在连接，请稍候…");
    private final Runnable noPicture = this::onNoPicture;
    private final Runnable hideMask = () -> mask.setVisibility(View.GONE);
    private final Runnable closeList = this::closeList;
    private final Runnable speedTick = this::speedTick;

    // ---------- 生命周期 ----------

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_FULLSCREEN);
        prefs = getSharedPreferences("live", MODE_PRIVATE);
        touch = getPackageManager().hasSystemFeature("android.hardware.touchscreen");
        gestures = new GestureDetector(this, new Gestures());
        currentPid = prefs.getString("pid", DEFAULT_PID);
        qualityIndex = Math.max(0, Arrays.asList(QUALITY_IDS)
                .indexOf(prefs.getString("quality", QUALITY_IDS[0])));
        restoreChannels();

        root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);
        setContentView(root);
        hideSystemBars();

        int chrome = chromeMajor();
        Log.i(TAG, "webview chrome=" + chrome);
        if (chrome < 0) {
            showFatal("这台设备缺少系统网页组件，无法使用", "请先安装或更新 Android System WebView");
        } else if (chrome < MIN_CHROME) {
            showFatal("这台设备的网页内核太旧，不支持（Chrome " + chrome + "）",
                    "需要 Chrome 60 以上，可尝试升级 Android System WebView");
        } else {
            try {
                injectJs = readAsset("inject.js");
                buildWeb();
                buildMask();
                buildPanel();
                showMask();
                startWaiting(true);
                web.loadUrl(homeUrl(currentPid));
            } catch (IOException e) {
                showFatal("程序文件损坏", "请重新安装");
            }
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (stopped && web != null) {
            stopped = false;
            web.onResume();
            web.resumeTimers();
            web.evaluateJavascript("window.__live&&__live.resume()", null);
            if (waiting) {
                armTimers();
                startSpeed();
            }
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (web != null && !isFinishing()) {
            stopped = true;
            handler.removeCallbacks(slowNotice);
            handler.removeCallbacks(noPicture);
            handler.removeCallbacks(speedTick);
            web.evaluateJavascript("window.__live&&__live.pause()", null);
            web.onPause();
            web.pauseTimers();
        }
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (web != null) {
            root.removeView(web);
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemBars();
    }

    // ---------- 搭建界面（全部代码生成，无 XML 布局） ----------

    private void buildWeb() {
        web = new WebView(this);
        web.setBackgroundColor(0xFF000000);
        web.setFocusable(false);
        web.setFocusableInTouchMode(false);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setUserAgentString(desktopUa());
        s.setSupportMultipleWindows(false);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true);
        web.addJavascriptInterface(new Bridge(), "LiveBridge");
        web.setWebViewClient(new LiveClient());
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage m) {
                if (m.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    Log.w(TAG, "console: " + m.message() + " @" + m.sourceId() + ":" + m.lineNumber());
                }
                return true;
            }
        });
        root.addView(web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void buildMask() {
        FrameLayout box = new FrameLayout(this);
        box.setBackgroundColor(0xFF000000);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(1); // CENTER_HORIZONTAL
        float scale = getResources().getConfiguration().smallestScreenWidthDp >= 600 ? 1.0f : 0.6f;
        maskNum = text(Math.round(44 * scale), BLUE, true);
        // 右上角小角标：半透明圆角背景
        GradientDrawable badge = new GradientDrawable();
        badge.setColor(0x66000000);
        badge.setCornerRadius(dp(10));
        maskNum.setBackground(badge);
        maskNum.setPadding(dp(16), dp(6), dp(16), dp(6));
        maskName = text(Math.round(30 * scale), 0xFFFFFFFF, false);
        maskStatus = text(Math.round(16 * scale), GREY, false);
        maskSpeed = text(Math.round(16 * scale), GREY, false);
        maskNum.setGravity(17);
        maskName.setGravity(17);
        maskStatus.setGravity(17);
        maskSpeed.setGravity(17);
        // 中央：只剩状态提示
        col.addView(maskStatus, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        box.addView(col, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 17));
        // 频道序号：右上角（Gravity.TOP | Gravity.END）
        FrameLayout.LayoutParams np = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0x800035);
        np.setMargins(0, dp(24), dp(48), 0);
        box.addView(maskNum, np);
        // 频道名：底部居中（Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL）
        FrameLayout.LayoutParams nameLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0x51);
        nameLp.setMargins(0, 0, 0, dp(72));
        box.addView(maskName, nameLp);
        // 网速：底部右侧（Gravity.BOTTOM | Gravity.END）
        FrameLayout.LayoutParams speedLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0x800055);
        speedLp.setMargins(0, 0, dp(48), dp(36));
        box.addView(maskSpeed, speedLp);
        mask = box;
        root.addView(box, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void buildPanel() {
        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(0xE6101418);
        panel.setVisibility(View.GONE);
        qualityRow = text(14, 0xFFFFFFFF, false);
        qualityRow.setGravity(16); // CENTER_VERTICAL
        qualityRow.setPadding(dp(16), 0, dp(16), 0);
        // 抽屉顶部固定显示：应用名-LIVE-版本号
        qualityRow.setText(getString(R.string.app_name) + "-live-v" + BuildConfig.VERSION_NAME);
        panel.addView(qualityRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));
        list = new ListView(this);
        list.setDivider(null);
        list.setFocusable(false);
        list.setVerticalScrollBarEnabled(false);
        list.setSelector(android.R.color.transparent);
        adapter = new ChannelAdapter();
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, position, id) -> {
            cursor = position;
            closeList();
            if (!channels.get(position).pid.equals(currentPid)) selectChannel(position, 0);
        });
        panel.addView(list, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(panel, new FrameLayout.LayoutParams(
                dp(PANEL), ViewGroup.LayoutParams.MATCH_PARENT, 0x800003));
    }

    // ---------- 分辨率：左右键 ----------

    /** dir=+1 右键（下一档），dir=-1 左键（上一档），到头循环。 */
    private void stepQuality(int dir) {
        if (onBackupPage) {
            Toast.makeText(this, "备用线路固定 720P", Toast.LENGTH_SHORT).show();
            return;
        }
        qualityIndex = (qualityIndex + dir + QUALITY_IDS.length) % QUALITY_IDS.length;
        prefs.edit().putString("quality", QUALITY_IDS[qualityIndex]).apply();
        sendQuality();
        Log.i(TAG, "quality " + QUALITY_NAMES[qualityIndex]);
        Toast.makeText(this, "清晰度 " + QUALITY_NAMES[qualityIndex], Toast.LENGTH_SHORT).show();
    }

    private void sendQuality() {
        web.evaluateJavascript("window.__live&&__live.quality('"
                + QUALITY_IDS[qualityIndex] + "')", null);
    }

    private void inject() {
        if (web != null) {
            web.evaluateJavascript(injectJs, null);
            sendQuality();
        }
    }

    // ---------- 按键 ----------

    private static boolean isHandledKey(int code) {
        switch (code) {
            case KeyEvent.KEYCODE_BACK:        // 4
            case KeyEvent.KEYCODE_ENTER:       // 66
            case KeyEvent.KEYCODE_MENU:        // 82
            case 160:
            case KeyEvent.KEYCODE_CHANNEL_UP:  // 166
            case KeyEvent.KEYCODE_CHANNEL_DOWN:// 167
            case KeyEvent.KEYCODE_DPAD_UP:     // 19
            case KeyEvent.KEYCODE_DPAD_DOWN:   // 20
            case KeyEvent.KEYCODE_DPAD_LEFT:   // 21
            case KeyEvent.KEYCODE_DPAD_RIGHT:  // 22
            case KeyEvent.KEYCODE_DPAD_CENTER: // 23
                return true;
            default:
                return false;
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (web == null) return super.dispatchKeyEvent(e);
        int code = e.getKeyCode();
        if (!isHandledKey(code)) return super.dispatchKeyEvent(e);
        if (e.getAction() == KeyEvent.ACTION_DOWN) {
            if (!listOpen) {
                if (e.getRepeatCount() == 0) onPlayKey(code); // 播放态不响应长按连发
            } else {
                onListKey(code); // 列表态长按可连续移动光标
            }
        }
        return true;
    }

    /** 播放态按键。 */
    private void onPlayKey(int code) {
        switch (code) {
            case KeyEvent.KEYCODE_BACK:
                confirmExit();
                break;
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_MENU:
            case 160:
            case KeyEvent.KEYCODE_DPAD_CENTER:
                openList();
                break;
            case KeyEvent.KEYCODE_CHANNEL_UP:
            case KeyEvent.KEYCODE_DPAD_UP:
                switchBy(-1);
                break;
            case KeyEvent.KEYCODE_CHANNEL_DOWN:
            case KeyEvent.KEYCODE_DPAD_DOWN:
                switchBy(1);
                break;
            case KeyEvent.KEYCODE_DPAD_LEFT:
                stepQuality(-1); // 左键：清晰度降一档（反向）
                break;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                stepQuality(1);  // 右键：清晰度升一档
                break;
            default:
                break;
        }
    }

    /** 列表态按键。 */
    private void onListKey(int code) {
        touchList(); // 任意键重置 10s 自动关闭
        switch (code) {
            case KeyEvent.KEYCODE_BACK:
            case KeyEvent.KEYCODE_MENU:
                closeList();
                break;
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_DPAD_CENTER:
                closeList();
                if (!channels.get(cursor).pid.equals(currentPid)) selectChannel(cursor, 0);
                break;
            case 160:
                break;
            case KeyEvent.KEYCODE_CHANNEL_UP:
            case KeyEvent.KEYCODE_DPAD_UP:
                moveCursor(-1);
                break;
            case KeyEvent.KEYCODE_CHANNEL_DOWN:
            case KeyEvent.KEYCODE_DPAD_DOWN:
                moveCursor(1);
                break;
            case KeyEvent.KEYCODE_DPAD_LEFT:
                stepQuality(-1); // 左键：清晰度降一档（列表里也一样）
                break;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                stepQuality(1);  // 右键：清晰度升一档
                break;
            default:
                break;
        }
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent e) {
        if (web == null) return super.dispatchTouchEvent(e);
        if (!listOpen || e.getX() >= panel.getWidth()) {
            gestures.onTouchEvent(e); // 列表外触摸走手势
            return true;
        }
        touchList(); // 点列表内只重置自动关闭，事件交给 ListView
        return super.dispatchTouchEvent(e);
    }

    // ---------- 换台 / 列表 ----------

    private void switchBy(int delta) {
        if (channels.isEmpty()) return;
        int i = indexOf(currentPid);
        int next = i >= 0 ? (i + delta + channels.size()) % channels.size() : 0;
        selectChannel(next, KEY_SETTLE_MS);
    }

    private void selectChannel(int index, long delayMs) {
        currentPid = channels.get(index).pid;
        prefs.edit().putString("pid", currentPid).apply();
        showMask();
        handler.removeCallbacks(commitTune);
        handler.postDelayed(commitTune, delayMs);
    }

    private void commitTune() {
        Log.i(TAG, "tune pid=" + currentPid);
        startWaiting(onBackupPage);
        if (!onBackupPage) {
            web.evaluateJavascript("window.__live&&__live.tune('"
                    + currentPid.replaceAll("\\D", "") + "')", null);
        } else {
            onBackupPage = false;
            web.loadUrl(homeUrl(currentPid));
        }
    }

    private void openList() {
        if (channels.isEmpty()) return;
        cursor = Math.max(0, indexOf(currentPid));
        listOpen = true;
        adapter.notifyDataSetChanged();
        panel.setVisibility(View.VISIBLE);
        panel.animate().cancel();
        panel.setTranslationX(-panel.getLayoutParams().width);
        panel.animate().translationX(0).setDuration(160).start();
        centerCursor();
        touchList();
    }

    private void closeList() {
        if (!listOpen) return;
        listOpen = false;
        handler.removeCallbacks(closeList);
        panel.animate().cancel();
        panel.animate().translationX(-panel.getLayoutParams().width).setDuration(140)
                .withEndAction(() -> panel.setVisibility(View.GONE)).start();
    }

    private void touchList() {
        handler.removeCallbacks(closeList);
        handler.postDelayed(closeList, LIST_IDLE_MS);
    }

    private void moveCursor(int delta) {
        cursor = (cursor + delta + channels.size()) % channels.size();
        adapter.notifyDataSetChanged();
        centerCursor();
    }

    private void centerCursor() {
        list.post(() -> list.setSelectionFromTop(cursor, (list.getHeight() - dp(ROW_DP)) / 2));
    }

    private int indexOf(String pid) {
        for (int i = 0; i < channels.size(); i++) {
            if (channels.get(i).pid.equals(pid)) return i;
        }
        return -1;
    }

    // ---------- 播放状态（JS 桥接回调） ----------

    private void playing(int w, int h, String host, String pid) {
        if (pid.isEmpty() || pid.equals(currentPid)) {
            long delay = Math.max(0, MASK_MIN_MS - (SystemClock.uptimeMillis() - maskShownAt));
            Log.i(TAG, "playing " + w + "x" + h + " host=" + host + " pid=" + currentPid
                    + " afterMask=" + (SystemClock.uptimeMillis() - maskShownAt) + "ms");
            waiting = false;
            handler.removeCallbacks(slowNotice);
            handler.removeCallbacks(noPicture);
            handler.removeCallbacks(speedTick);
            handler.removeCallbacks(hideMask);
            handler.postDelayed(hideMask, delay);
        }
    }

    private void channelsLoaded(String json) {
        try {
            List<Channel> parsed = parseChannels(new JSONArray(json));
            if (!parsed.isEmpty()) {
                channels.clear();
                channels.addAll(parsed);
                prefs.edit().putString("channels", json).apply();
                adapter.notifyDataSetChanged();
                updateMaskText();
                Log.i(TAG, "channels=" + channels.size());
            }
        } catch (JSONException e) {
            Log.w(TAG, "bad channel list", e);
        }
    }

    private void epgLoaded(String json) {
        try {
            JSONObject obj = new JSONObject(json);
            Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                epg.put(k, obj.getString(k));
            }
            adapter.notifyDataSetChanged();
            Log.i(TAG, "epg=" + epg.size());
        } catch (JSONException e) {
            Log.w(TAG, "bad epg", e);
        }
    }

    private List<Channel> parseChannels(JSONArray arr) throws JSONException {
        List<Channel> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.getJSONObject(i);
            Channel c = new Channel();
            c.pid = o.getString("pid");
            c.name = o.getString("name");
            out.add(c);
        }
        return out;
    }

    private void restoreChannels() {
        try {
            channels.addAll(parseChannels(new JSONArray(prefs.getString("channels", "[]"))));
        } catch (JSONException e) {
            channels.clear();
        }
    }

    // ---------- 无画面：备用线路 / 重连 ----------

    private void onNoPicture() {
        if (!waiting) return;
        String backup = triedBackup ? null : backupUrl();
        if (backup == null) {
            if (triedReload) {
                Log.w(TAG, "no picture, gave up");
                handler.removeCallbacks(slowNotice);
                handler.removeCallbacks(speedTick);
                maskSpeed.setText("");
                maskStatus.setText(touch ? "这个台暂时放不出来，上下滑动换个台试试"
                        : "这个台暂时放不出来，按 ▲▼ 换个台试试");
            } else {
                Log.w(TAG, "no picture, reload");
                triedReload = true;
                onBackupPage = false;
                maskStatus.setText("重新连接…");
                armTimers();
                web.loadUrl(homeUrl(currentPid));
            }
        } else {
            Log.w(TAG, "no picture, backup " + backup);
            triedBackup = true;
            onBackupPage = true;
            coldLoad = true;
            maskStatus.setText("切换备用线路…");
            armTimers();
            web.loadUrl(backup);
        }
    }

    /** 只有 CCTV 系频道有 cctv.com 备用页（固定 720P）。 */
    private String backupUrl() {
        int i = indexOf(currentPid);
        if (i < 0) return null;
        Matcher m = Pattern.compile("^CCTV(\\d+)(\\+?)").matcher(channels.get(i).name);
        if (!m.find()) return null;
        return "https://tv.cctv.com/live/cctv" + m.group(1)
                + ("+".equals(m.group(2)) ? "plus" : "") + "/";
    }

    private void reloadCurrent() {
        showMask();
        startWaiting(true);
        onBackupPage = false;
        web.loadUrl(homeUrl(currentPid));
    }

    // ---------- 计时器 / 网速 / 遮罩 ----------

    private void startWaiting(boolean cold) {
        waiting = true;
        coldLoad = cold;
        triedBackup = false;
        triedReload = false;
        armTimers();
        startSpeed();
    }

    private void armTimers() {
        handler.removeCallbacks(slowNotice);
        handler.removeCallbacks(noPicture);
        handler.postDelayed(slowNotice, MASK_SLOW_MS);
        handler.postDelayed(noPicture, coldLoad ? NO_PICTURE_COLD_MS : NO_PICTURE_MS);
    }

    private void startSpeed() {
        handler.removeCallbacks(speedTick);
        speedBytes = TrafficStats.getUidRxBytes(Process.myUid());
        speedAt = SystemClock.uptimeMillis();
        if (speedBytes != -1) handler.postDelayed(speedTick, SPEED_EVERY_MS);
    }

    private void speedTick() {
        long rx = TrafficStats.getUidRxBytes(Process.myUid());
        long now = SystemClock.uptimeMillis();
        double speed = (rx - speedBytes) * 1000.0 / Math.max(1, now - speedAt);
        speedBytes = rx;
        speedAt = now;
        if (speed < 1024 * 1024) {
            maskSpeed.setText(String.format("网速 %d KB/s", Math.round(speed / 1024)));
        } else {
            maskSpeed.setText(String.format("网速 %.1f MB/s", speed / 1024 / 1024));
        }
        handler.postDelayed(speedTick, SPEED_EVERY_MS);
    }

    private void showMask() {
        handler.removeCallbacks(hideMask);
        maskShownAt = SystemClock.uptimeMillis();
        updateMaskText();
        maskStatus.setText("");
        maskSpeed.setText("");
        mask.setVisibility(View.VISIBLE);
    }

    private void updateMaskText() {
        int i = indexOf(currentPid);
        maskNum.setText(i >= 0 ? String.valueOf(i + 1) : "");
        maskName.setText(i >= 0 ? channels.get(i).name : getString(R.string.app_name));
    }

    private void confirmExit() {
        long now = SystemClock.uptimeMillis();
        if (now - lastBack >= EXIT_WINDOW_MS) {
            lastBack = now;
            String hint = touch ? "上下换台 左右换源"
                    : "▲▼ 换台 ◀▶ 清晰度";
            showHintToast(hint + "\n再按一次返回键退出");
        } else {
            finish();
        }
    }

    // 自定义小字号 Toast（系统默认偏大）
    private void showHintToast(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(11);
        tv.setTextColor(0xFFFFFFFF);
        tv.setGravity(17);
        tv.setPadding(dp(24), dp(12), dp(24), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xE6000000);
        bg.setCornerRadius(dp(12));
        tv.setBackground(bg);
        Toast toast = new Toast(this);
        toast.setView(tv);
        toast.setDuration(Toast.LENGTH_SHORT);
        toast.show();
    }

    private void showFatal(String title, String subtitle) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(17);
        TextView t = text(36, 0xFFFFFFFF, true);
        t.setText(title);
        TextView s = text(24, GREY, false);
        s.setText(subtitle);
        col.addView(t);
        col.addView(s);
        root.addView(col, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 17));
    }

    // ---------- 工具 ----------

    private static String homeUrl(String pid) {
        return HOME + "?pid=" + Uri.encode(pid);
    }

    private void hideSystemBars() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private TextView text(int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private String readAsset(String name) throws IOException {
        InputStream in = getAssets().open(name);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toString("UTF-8");
        } finally {
            in.close();
        }
    }

    private int chromeMajor() {
        try {
            Matcher m = Pattern.compile("Chrome/(\\d+)")
                    .matcher(WebSettings.getDefaultUserAgent(this));
            return m.find() ? Integer.parseInt(m.group(1)) : 0;
        } catch (RuntimeException e) {
            return -1;
        }
    }

    /** 桌面版 Chrome UA（央视频 TV 页按桌面端出流）。 */
    private String desktopUa() {
        Matcher m = Pattern.compile("Chrome/([\\d.]+)")
                .matcher(WebSettings.getDefaultUserAgent(this));
        String ver = m.find() ? m.group(1) : "83.0.0.0";
        return "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                + "(KHTML, like Gecko) Chrome/" + ver + " Safari/537.36";
    }

    // ---------- JS 桥接 ----------

    private class Bridge {
        @JavascriptInterface
        public void onPlaying(int w, int h, String host, String pid) {
            handler.post(() -> playing(w, h, host, pid));
        }

        @JavascriptInterface
        public void onStall() {
            handler.post(() -> {
                Log.w(TAG, "stall");
                reloadCurrent();
            });
        }

        @JavascriptInterface
        public void onHeight(int height) {
            Log.i(TAG, "video height=" + height);
        }

        @JavascriptInterface
        public void onChannels(String json) {
            handler.post(() -> channelsLoaded(json));
        }

        @JavascriptInterface
        public void onEpg(String json) {
            handler.post(() -> epgLoaded(json));
        }
    }

    // ---------- WebViewClient ----------

    private class LiveClient extends WebViewClient {
        @Override
        public void onPageCommitVisible(WebView view, String url) {
            inject();
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            inject();
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            String host = request.getUrl().getHost();
            boolean ok = host != null && (host.endsWith("yangshipin.cn")
                    || host.endsWith("cctv.com") || host.endsWith("cctv.cn"));
            if (!ok) Log.i(TAG, "blocked navigation: " + request.getUrl());
            return !ok;
        }

        @Override
        public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
            Log.w(TAG, "renderer gone, crash=" + detail.didCrash());
            root.removeView(web);
            web.destroy();
            buildWeb();
            root.bringChildToFront(mask);
            root.bringChildToFront(panel);
            reloadCurrent();
            return true;
        }
    }

    // ---------- 手势（触屏） ----------

    private class Gestures extends GestureDetector.SimpleOnGestureListener {
        @Override
        public boolean onDown(MotionEvent e) {
            return true;
        }

        @Override
        public boolean onSingleTapConfirmed(MotionEvent e) {
            if (!listOpen) openList();
            else closeList();
            return true;
        }

        @Override
        public boolean onFling(MotionEvent e1, MotionEvent e2, float vx, float vy) {
            if (e1 == null) return false;
            float dx = e2.getX() - e1.getX();
            float dy = e2.getY() - e1.getY();
            if (Math.abs(dy) <= Math.abs(dx) || Math.abs(dy) <= dp(48)) {
                if (Math.abs(dx) > dp(48)) {
                    if (dx <= 0) closeList();
                    else openList();
                }
            } else if (!listOpen) {
                switchBy(dy >= 0 ? -1 : 1); // 下滑上一个台，上滑下一个台
            }
            return true;
        }
    }

    // ---------- 频道列表 ----------

    private static class Channel {
        String pid;
        String name;
    }

    private class ChannelAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return channels.size();
        }

        @Override
        public Object getItem(int position) {
            return channels.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            Row row = convertView != null ? (Row) convertView.getTag() : new Row();
            Channel c = channels.get(position);
            String program = epg.get(c.pid);
            boolean selected = position == cursor;
            row.view.setBackgroundColor(selected ? ROW_ON : 0);
            row.num.setText(String.valueOf(position + 1));
            row.num.setTextColor(selected ? 0xFFFFFFFF : BLUE);
            row.name.setText(c.pid.equals(currentPid) ? "▶ " + c.name : c.name);
            row.program.setText(program == null ? " " : program);
            row.program.setTextColor(selected ? 0xFFFFFFFF : GREY);
            return row.view;
        }
    }

    private class Row {
        final LinearLayout view;
        final TextView num, name, program;

        Row() {
            view = new LinearLayout(MainActivity.this);
            num = text(14, BLUE, true);
            name = text(14, 0xFFFFFFFF, false);
            program = text(13, GREY, false);
            view.setOrientation(LinearLayout.HORIZONTAL);
            view.setGravity(16);
            view.setPadding(dp(16), 0, dp(16), 0);
            view.setLayoutParams(new AbsListView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(ROW_DP)));
            view.setTag(this);
            num.setGravity(0x800005); // END
            view.addView(num, new LinearLayout.LayoutParams(dp(44),
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            LinearLayout col = new LinearLayout(MainActivity.this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.addView(name);
            col.addView(program);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp.leftMargin = dp(16);
            view.addView(col, lp);
        }
    }
}
