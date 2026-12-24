package in.noshorts.opera;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

public class MainActivity extends Activity {
    private TextView status, count;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = Math.round(24 * getResources().getDisplayMetrics().density);
        box.setPadding(p, p, p, p);
        text(box, "No Shorts for Opera", 26);
        status = text(box, "", 20);
        count = text(box, "", 16);
        button(box, "Open Accessibility settings", () -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        text(box, "Find \"No Shorts for Opera\" (often under Installed or Downloaded apps) and turn it on.", 16);
        text(box, "If the switch is greyed out, tap the button below, then the ⋮ menu, then \"Allow restricted settings\", and try again.", 16);
        button(box, "Open this app's info page", () -> startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", getPackageName(), null))));
        text(box, "If a Short gets through, leave it open for 3 seconds, come back here and copy the report. It has no video titles or addresses.", 16);
        button(box, "Copy troubleshooting report", this::copyReport);
        ScrollView s = new ScrollView(this);
        s.setFitsSystemWindows(true);
        s.addView(box);
        setContentView(s);
    }

    @Override protected void onResume() {
        super.onResume();
        boolean on = isOn();
        status.setText(on ? "ON: Shorts are blocked in Opera" : "OFF: Shorts are not blocked yet");
        status.setTextColor(on ? 0xFF1B7F3B : 0xFFB3261E);
        count.setText("Blocked today: " + Diagnostics.blockedToday(this));
    }

    private boolean isOn() {
        String all = Settings.Secure.getString(getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (all == null) return false;
        ComponentName me = new ComponentName(this, BlockerService.class);
        for (String s : all.split(":")) if (me.equals(ComponentName.unflattenFromString(s))) return true;
        return false;
    }

    private void copyReport() {
        StringBuilder r = new StringBuilder("android=" + Build.VERSION.SDK_INT + " on=" + isOn() + " ");
        for (String pkg : new String[]{"com.opera.browser", "com.opera.browser.beta", "com.opera.mini.native", "com.opera.mini.native.beta", "com.opera.gx"}) {
            try {
                PackageInfo i = getPackageManager().getPackageInfo(pkg, 0);
                r.append(pkg).append('=').append(i.versionName).append(' ');
            } catch (android.content.pm.PackageManager.NameNotFoundException ignored) {}
        }
        r.append(Diagnostics.prefs(this).getString("diag", "no YouTube page seen yet"));
        getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("report", r));
        Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show();
    }

    private TextView text(LinearLayout box, String s, int size) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        t.setPadding(0, 16, 0, 16);
        box.addView(t);
        return t;
    }

    private void button(LinearLayout box, String s, Runnable r) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setOnClickListener(v -> r.run());
        box.addView(b);
    }
}
