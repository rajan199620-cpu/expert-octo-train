package in.noshorts.opera;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.TextView;
import java.util.ArrayDeque;
import java.util.List;

public class BlockerService extends AccessibilityService {
    static final String TAG = "NoShorts";
    private static final String[] BAR_IDS = {"url_field", "addressbarEdit", "url_bar"};
    private static final long SCAN_GAP_MS = 300, ACTION_GAP_MS = 1200, CONFIRM_MS = 400, STREAK_MS = 9000;
    private static final int MAX_NODES = 1500;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable scan = this::scanSafely;
    private long lastScan, lastAction, slowness, suspectSince, scanGap = SCAN_GAP_MS;
    private int streak;
    private boolean scheduled;
    private Rules.Page lastBar = Rules.Page.UNKNOWN;
    private TextView banner;

    @Override public void onAccessibilityEvent(AccessibilityEvent e) { schedule(0); }

    @Override public void onInterrupt() {}

    @Override public boolean onUnbind(Intent i) {
        handler.removeCallbacksAndMessages(null);
        hideBanner();
        return super.onUnbind(i);
    }

    /** At most one scan per scanGap, and always one after the last event. */
    private void schedule(long minDelay) {
        if (scheduled) return;
        scheduled = true;
        handler.postDelayed(scan, Math.max(minDelay, lastScan + scanGap - SystemClock.uptimeMillis()));
    }

    private void scanSafely() {
        scheduled = false;
        lastScan = SystemClock.uptimeMillis();
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null || root.getPackageName() == null) return;
            String pkg = root.getPackageName().toString();
            if (!pkg.startsWith("com.opera.")) return;
            String why = findShorts(root, pkg);
            if (why != null) block(pkg, why);
            else suspectSince = 0;
        } catch (RuntimeException ex) { // the page can change under us while it is being read
            Log.w(TAG, "scan failed", ex);
        } finally { // slow pages are scanned less often, so scanning stays a small share of the time
            long took = SystemClock.uptimeMillis() - lastScan;
            lastScan += took;
            slowness = Math.max(took, slowness * 3 / 4);
            scanGap = Math.max(SCAN_GAP_MS, Math.min(2000, took * 5));
        }
    }

    /** Returns the reason this screen is Shorts, or null. */
    private String findShorts(AccessibilityNodeInfo root, String pkg) {
        AccessibilityNodeInfo bar = null;
        for (String id : BAR_IDS) {
            List<AccessibilityNodeInfo> l = root.findAccessibilityNodeInfosByViewId(pkg + ":id/" + id);
            if (l != null && !l.isEmpty()) { bar = l.get(0); break; }
        }
        if (bar != null && bar.isFocused() && keyboardOpen()) return null; // the user is typing an address
        Rules.Page page = lastBar;
        if (bar != null && bar.isVisibleToUser()) {
            page = Rules.classify(bar.getText());
            if (page == Rules.Page.UNKNOWN) page = Rules.classify(bar.getContentDescription());
            lastBar = page;
        }
        boolean barVisible = bar != null && bar.isVisibleToUser();
        if (barVisible && page == Rules.Page.SHORTS) return "address";
        if (barVisible && (page == Rules.Page.YOUTUBE_OTHER || page == Rules.Page.OTHER)) return null;
        String why = scanPage(root, page, barVisible);
        if (page == Rules.Page.YOUTUBE_BARE || why != null) Diagnostics.save(this, pkg, page, barVisible, why, seen.toString());
        return why;
    }

    private final StringBuilder seen = new StringBuilder();

    /** Used when the address bar is hidden or shows only the domain. */
    private String scanPage(AccessibilityNodeInfo root, Rules.Page bar, boolean barVisible) {
        seen.setLength(0);
        Rect screen = new Rect(), r = new Rect();
        root.getBoundsInScreen(screen);
        boolean youtube = bar == Rules.Page.YOUTUBE_BARE;
        String why = null;
        ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<>();
        queue.add(root);
        for (int n = 0; n < MAX_NODES && !queue.isEmpty(); n++) {
            AccessibilityNodeInfo node = queue.poll();
            CharSequence cls = node.getClassName();
            if (cls != null && cls.toString().equals("android.webkit.WebView")) {
                Rules.Page title = Rules.classify(node.getText());
                if (title == Rules.Page.UNKNOWN) title = Rules.classify(node.getContentDescription());
                if (title == Rules.Page.YOUTUBE_BARE) youtube = true;
                else if (title != Rules.Page.UNKNOWN && !barVisible) youtube = false; // the remembered address is out of date
                Rules.Page url = pageUrl(node);
                if (url == Rules.Page.SHORTS) return "page url";
                if (url == Rules.Page.YOUTUBE_OTHER || url == Rules.Page.OTHER) return null;
            }
            if (why == null && node.isVisibleToUser()) {
                String id = node.getViewIdResourceName();
                if (id != null && id.toLowerCase().contains("shorts") && seen.length() < 400) seen.append(id).append(' ');
                if (Rules.isShortsPlayerId(id)) {
                    node.getBoundsInScreen(r);
                    if (r.height() * 2 >= screen.height()) why = "player";
                }
                if ("video".equals(String.valueOf(node.getExtras().get("AccessibilityNodeInfo.chromeRole")))) {
                    node.getBoundsInScreen(r);
                    if (seen.length() < 400) seen.append("video:").append(r.width()).append('x').append(r.height())
                            .append('/').append(screen.height()).append(' ');
                    // With the address bar showing this is not a normal video in full screen.
                    if (barVisible && Rules.isTallVideo(r.width(), r.height(), screen.height())) why = "tall video";
                }
                if (Rules.isShortsLabel(node.getText()) || Rules.isShortsLabel(node.getContentDescription())) {
                    if (seen.length() < 400) seen.append("label:").append(node.isSelected()).append(' ');
                    if (node.isSelected()) why = "tab";
                }
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo c = node.getChild(i);
                if (c != null) queue.add(c);
            }
        }
        return youtube ? why : null;
    }

    private boolean keyboardOpen() {
        for (AccessibilityWindowInfo w : getWindows()) if (w.getType() == AccessibilityWindowInfo.TYPE_INPUT_METHOD) return true;
        return false;
    }

    private static Rules.Page pageUrl(AccessibilityNodeInfo web) {
        Bundle b = web.getExtras();
        for (String k : b.keySet()) {
            if (!k.toLowerCase().contains("url")) continue;
            Object v = b.get(k);
            if (v instanceof CharSequence && v.toString().startsWith("http")) return Rules.classify((CharSequence) v);
        }
        return Rules.Page.UNKNOWN;
    }

    private void block(String pkg, String why) {
        long now = SystemClock.uptimeMillis();
        boolean repeat = lastAction != 0 && now - lastAction < STREAK_MS;
        if (repeat) {
            // Opera needs time to leave the page. Pressing Back again on stale information would close
            // a page the user wants, so wait (longer on slow phones) and then look twice.
            long wait = lastAction + actionGap() - now;
            if (wait > 0) { suspectSince = 0; schedule(wait); return; }
            if (suspectSince == 0) { suspectSince = now; schedule(CONFIRM_MS); return; }
            if (now - suspectSince < CONFIRM_MS) { schedule(CONFIRM_MS); return; }
        }
        suspectSince = 0;
        streak = repeat ? streak + 1 : 1;
        lastAction = now;
        Rules.Action action = Rules.actionFor(streak);
        Log.i(TAG, "block why=" + why + " attempt=" + streak + " action=" + action);
        if (streak == 1) { Diagnostics.countBlock(this); showBanner(); }
        switch (action) {
            case BACK: performGlobalAction(GLOBAL_ACTION_BACK); break;
            case NEW_PAGE:
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/"))
                            .setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                } catch (RuntimeException e) { performGlobalAction(GLOBAL_ACTION_HOME); }
                break;
            default: performGlobalAction(GLOBAL_ACTION_HOME); streak = 0;
        }
        schedule(actionGap()); // check that it worked
    }

    private long actionGap() { return ACTION_GAP_MS + Math.min(3000, slowness * 5); }

    private void showBanner() {
        hideBanner();
        TextView t = new TextView(this);
        t.setText("Shorts blocked");
        t.setTextColor(Color.WHITE);
        t.setBackgroundColor(0xFF1F3A5F);
        t.setTextSize(18);
        t.setPadding(48, 28, 48, 28);
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(-2, -2,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT);
        p.gravity = Gravity.CENTER;
        try {
            getSystemService(WindowManager.class).addView(t, p);
            banner = t;
            handler.postDelayed(this::hideBanner, 1500);
        } catch (RuntimeException e) { Log.w(TAG, "banner", e); }
    }

    private void hideBanner() {
        if (banner == null) return;
        try { getSystemService(WindowManager.class).removeView(banner); } catch (RuntimeException ignored) {}
        banner = null;
    }
}
