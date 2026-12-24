package in.noshorts.opera;

import java.util.Locale;

/** Pure decision logic. No Android imports, so it can be tested on a plain JVM. */
final class Rules {
    enum Page {
        SHORTS,        // definitely a Shorts URL
        YOUTUBE_OTHER, // YouTube, and the path proves it is not Shorts
        YOUTUBE_BARE,  // YouTube, but only the domain is visible, so the path is unknown
        OTHER,         // some other site, or text that is not a URL
        UNKNOWN        // nothing to read
    }

    enum Action { BACK, NEW_PAGE, HOME }

    private Rules() {}

    static Page classify(CharSequence raw) {
        if (raw == null) return Page.UNKNOWN;
        // Address bars may add direction marks and zero-width characters.
        String s = raw.toString().replaceAll("[\\p{Cf}\\u00A0]", "").trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty()) return Page.UNKNOWN;
        if (s.equals("youtube") || s.endsWith(" - youtube")) return Page.YOUTUBE_BARE; // page title shown instead
        if (s.matches(".*\\s.*")) return Page.OTHER; // a search phrase
        int scheme = s.indexOf("://");
        if (scheme >= 0) {
            String name = s.substring(0, scheme);
            if (!name.equals("http") && !name.equals("https")) return Page.OTHER;
            s = s.substring(scheme + 3);
        }
        int end = 0;
        while (end < s.length() && "/?#".indexOf(s.charAt(end)) < 0) end++;
        String host = s.substring(0, end), rest = s.substring(end);
        host = host.substring(host.lastIndexOf('@') + 1).replaceAll(":\\d+$", "").replaceAll("\\.$", "");
        if (!host.equals("youtube.com") && !host.endsWith(".youtube.com")) return Page.OTHER;
        rest = rest.replaceAll("^/+", "/");
        if (rest.matches("/shorts([/?#…].*)?")) return Page.SHORTS;
        if (rest.isEmpty() || rest.equals("/")) return Page.YOUTUBE_BARE;
        return Page.YOUTUBE_OTHER;
    }

    /** HTML ids used for the Shorts player, as opposed to Shorts shelves on normal pages. */
    static boolean isShortsPlayerId(String viewId) {
        if (viewId == null) return false;
        String id = viewId.substring(viewId.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
        return id.contains("shorts") && (id.contains("player") || id.contains("container") || id.contains("video"))
                && !id.contains("shelf");
    }

    static boolean isShortsLabel(CharSequence c) {
        return c != null && c.toString().trim().equalsIgnoreCase("shorts");
    }

    static boolean isTallVideo(int w, int h, int screenH) {
        return w > 0 && h * 10 >= w * 13 && h * 10 >= screenH * 6;
    }

    /** What to do on the nth consecutive block (from 1). Opening a page stops Opera getting trapped on Shorts. */
    static Action actionFor(int attempt) {
        if (attempt <= 2) return Action.BACK;
        return attempt == 3 ? Action.NEW_PAGE : Action.HOME;
    }
}
