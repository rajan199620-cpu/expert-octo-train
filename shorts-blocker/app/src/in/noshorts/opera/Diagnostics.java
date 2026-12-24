package in.noshorts.opera;

import android.content.Context;
import android.content.SharedPreferences;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** A daily counter and one troubleshooting line. Stored on the phone only; holds no video titles or addresses. */
final class Diagnostics {
    private Diagnostics() {}

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("noshorts", Context.MODE_PRIVATE); }

    private static String today() { return new SimpleDateFormat("yyyyMMdd", Locale.ROOT).format(new Date()); }

    static void countBlock(Context c) { prefs(c).edit().putString("day", today()).putInt("count", blockedToday(c) + 1).apply(); }

    static int blockedToday(Context c) {
        return today().equals(prefs(c).getString("day", "")) ? prefs(c).getInt("count", 0) : 0;
    }

    static void save(Context c, String pkg, Rules.Page bar, boolean barVisible, String why, String seen) {
        String line = "app=" + pkg + " bar=" + bar + " barVisible=" + barVisible + " match=" + why + " seen=[" + seen.trim() + "]";
        if (!line.equals(prefs(c).getString("diag", null))) prefs(c).edit().putString("diag", line).apply();
    }
}
