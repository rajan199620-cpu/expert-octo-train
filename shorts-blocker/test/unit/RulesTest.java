package in.noshorts.opera;

import in.noshorts.opera.Rules.Page;
import java.util.Random;

public class RulesTest {
    static int n, bad;
    static void is(Page want, String s) { n++; Page g = Rules.classify(s); if (g != want) { bad++; System.out.println("FAIL " + s + " -> " + g + ", want " + want); } }
    static void ok(boolean b, String m) { n++; if (!b) { bad++; System.out.println("FAIL " + m); } }
    public static void main(String[] a) {
        for (String s : new String[]{"https://m.youtube.com/shorts/abc123", "m.youtube.com/shorts/abc?feature=share", "youtube.com/shorts", "www.youtube.com/shorts/",
                "HTTPS://WWW.YOUTUBE.COM/Shorts/X", " m.youtube.com/shorts/x ", "\u200em.youtube.com/shorts/x\u200e", "http://m.youtube.com:443/shorts/x",
                "m.youtube.com//shorts/x", "youtube.com/shorts?x=1", "m.youtube.com/shorts…", "m.youtube.com./shorts/x"}) is(Page.SHORTS, s);
        for (String s : new String[]{"m.youtube.com/watch?v=abc", "m.youtube.com/@chan/shorts", "m.youtube.com/results?search_query=shorts", "m.youtube.com/shortsfoo",
                "https://m.youtube.com/watch?v=1&next=/shorts/x", "m.youtube.com/feed/subscriptions", "m.youtube.com/#/shorts/a"}) is(Page.YOUTUBE_OTHER, s);
        for (String s : new String[]{"m.youtube.com", "https://www.youtube.com/", "Funny cat - YouTube", "YouTube"}) is(Page.YOUTUBE_BARE, s);
        for (String s : new String[]{"google.com/search?q=youtube.com/shorts", "notyoutube.com/shorts/x", "youtube.com.evil.in/shorts/x", "https://example.com/https://youtube.com/shorts/x",
                "buy cotton shorts", "youtube shorts", "youtube.com/shorts how to", "ajio.com/shorts", "opera://history", "file:///shorts", "x"}) is(Page.OTHER, s);
        is(Page.UNKNOWN, null); is(Page.UNKNOWN, ""); is(Page.UNKNOWN, "  \u200b ");
        for (String s : new String[]{"shorts-player", "player-shorts-container", "shorts-container", "com.x:id/shorts-video"}) ok(Rules.isShortsPlayerId(s), s);
        for (String s : new String[]{null, "", "player", "shorts-shelf-container", "shorts", "container"}) ok(!Rules.isShortsPlayerId(s), "not " + s);
        ok(Rules.isShortsLabel(" Shorts "), "label"); ok(!Rules.isShortsLabel("Shorts for men"), "label2"); ok(!Rules.isShortsLabel(null), "label3");
        ok(Rules.actionFor(1) == Rules.Action.BACK && Rules.actionFor(3) == Rules.Action.NEW_PAGE && Rules.actionFor(4) == Rules.Action.HOME, "escalation");
        ok(Rules.isTallVideo(1080, 1900, 2300), "tall"); ok(Rules.isTallVideo(540, 680, 960), "tall on 16:9"); ok(!Rules.isTallVideo(1080, 1350, 2300), "4:5 post"); ok(!Rules.isTallVideo(1080, 1080, 1700), "square"); ok(!Rules.isTallVideo(1080, 608, 2300), "wide"); ok(!Rules.isTallVideo(600, 900, 2300), "small tall"); ok(!Rules.isTallVideo(0, 0, 0), "zero");
        // Fuzz: never throws, and any /shorts result must really contain both parts.
        Random r = new Random(1); String[] t = {"youtube.com", "m.", "/", "shorts", "?", "#", "@", ":", "https://", " ", ".", "\u200e", "…", "क", "%2F", "watch", "\n", "\\"};
        for (int i = 0; i < 300000; i++) {
            StringBuilder b = new StringBuilder(); for (int k = r.nextInt(9); k > 0; k--) b.append(t[r.nextInt(t.length)]);
            if (Rules.classify(b) == Page.SHORTS && !(b.indexOf("youtube.com") >= 0 && b.indexOf("shorts") > 0)) ok(false, "fuzz " + b);
        }
        System.out.println(n + " checks + 300000 fuzz inputs, " + bad + " failed");
        if (bad > 0) System.exit(1);
    }
}
