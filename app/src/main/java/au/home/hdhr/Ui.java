package au.home.hdhr;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.Log;
import android.view.Choreographer;
import android.view.View;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Everything drawn over the picture, and what the buttons do: the channel list, the guide for a channel,
 * settings, help, the banner, and messages. One view, drawn directly; laid out for a 1920x1080 screen and
 * scaled to whatever the screen is.
 *
 * Made for a remote with only the direction pad, OK and Back. While watching: OK, Up or Down open the
 * channel list, holding OK shows the signal, Left goes back to the previous channel, Right opens
 * settings, Back leaves. In the list: OK watches, holding OK steps through All, HD, SD and Radio, Right
 * shows what is on later, Left or Back closes it. Channel up / down and number buttons work where a
 * remote has them.
 */
class Ui extends View {
    interface Host {
        int current();
        void tune(int index, boolean quick);
        void previous();
        void step(int by);
        void leave();
        String shapeText();
        void toggleShape();
        String trackText();
        void nextTrack();
        String subtitlesText();
        void toggleSubtitles();
        String boxText();
        void nextBox();
    }

    static final int UP = 1, DOWN = 2, LEFT = 3, RIGHT = 4, OK = 5, HOLD_OK = 6, BACK = 7, CH_UP = 8, CH_DOWN = 9, INFO = 10, FILTER = 11, DIGIT0 = 100;
    static final int NONE = 0, LIST = 1, GUIDE = 2, SETTINGS = 3, HELP = 4;
    private static final int LIST_ROWS = 11, GUIDE_ROWS = 7;
    private static final String[] FILTERS = { "All", "HD", "SD", "Radio" };
    private static final int WHITE = Color.WHITE, GREY = Color.rgb(184, 192, 204), YELLOW = Color.rgb(255, 210, 74), GREEN = Color.rgb(58, 208, 106),
            RED = Color.rgb(255, 90, 77), PANEL = Color.argb(235, 12, 14, 20), SELECTED = Color.rgb(47, 111, 214), EDGE = Color.rgb(58, 65, 80);

    private final Data data;
    private final Host host;
    private final SharedPreferences prefs;
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), line = new Paint(Paint.ANTI_ALIAS_FLAG), image = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final TextPaint text = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final RectF box = new RectF();
    private final SimpleDateFormat clock = new SimpleDateFormat("h:mm a", Locale.US);

    private android.graphics.Shader backdrop;
    private android.graphics.Bitmap picture;

    void setPicture(android.graphics.Bitmap b) {
        picture = b;
        invalidate();
    }

    int mode = NONE;
    private int listFilter, listSel, guideSel, setSel;
    private final List<Integer> listItems = new ArrayList<>();
    private Data.Channel guideChan;
    private List<Data.Prog> guideRows = new ArrayList<>();
    private Data.Channel bannerChan;
    private String bannerNumber = "", bannerName = "", bannerSub = "", bannerSignal;
    private int bannerLevel;
    private long bannerUntil;
    private String message = "", radioName = "", digits = "";
    long keyAt;                                     // when the button being handled was pressed (uptime, ms), for timing
    private List<Teletext.Run> subtitle = new ArrayList<>();
    private long subtitleUntil;

    Ui(Context context, Data data, Host host, SharedPreferences prefs) {
        super(context);
        this.data = data;
        this.host = host;
        this.prefs = prefs;
        listFilter = Math.max(0, Math.min(FILTERS.length - 1, prefs.getInt("list-kind", 0)));
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeWidth(2);
    }

    // ---- what the rest of the app tells it ----

    void setMessage(String s) {
        if (!message.equals(s == null ? "" : s)) {
            message = s == null ? "" : s;
            invalidate();
        }
    }

    /** the subtitle to show from now on (no runs: none). One that is never replaced is taken down after twelve seconds. */
    void setSubtitle(List<Teletext.Run> runs) {
        subtitle = runs == null ? new ArrayList<>() : runs;
        subtitleUntil = SystemClock.uptimeMillis() + 12000;
        if (!subtitle.isEmpty())
            postDelayed(this::invalidate, 12050);
        invalidate();
    }

    void setRadio(String name) {
        radioName = name == null ? "" : name;
        invalidate();
    }

    /** the banner for a channel: its number, name, what is on, and (once asked for) the signal */
    void showBanner(Data.Channel c, boolean withSignal, long holdMs) {
        bannerChan = c;
        bannerNumber = c.number;
        bannerName = c.name;
        Data.Prog[] nn = data.nowNext(c);
        String on = nn[0] == null ? "" : "Now: " + nn[0].title + " (until " + time(nn[0].end) + ")" + (nn[1] == null ? "" : "  Next: " + nn[1].title);
        bannerSub = on.isEmpty() ? c.kind() : on + "  ·  " + c.kind();
        bannerSignal = null;
        bannerUntil = SystemClock.uptimeMillis() + holdMs;
        postDelayed(this::invalidate, holdMs + 30);
        invalidate();
        if (withSignal)
            data.signal(c, (word, level) -> {
                if (bannerChan == c && word != null && SystemClock.uptimeMillis() < bannerUntil) {
                    bannerSignal = word;
                    bannerLevel = level;
                    invalidate();
                }
            });
    }

    private void plainBanner(String title, String sub, long holdMs) {
        bannerChan = null;
        bannerNumber = "";
        bannerName = title;
        bannerSub = sub;
        bannerSignal = null;
        bannerUntil = SystemClock.uptimeMillis() + holdMs;
        postDelayed(this::invalidate, holdMs + 30);
        invalidate();
    }

    /** a press of OK only counts on release where holding it means something else */
    boolean holdMatters() {
        return mode == NONE || mode == LIST;
    }

    String state() {
        Data.Channel sel = mode == LIST && listSel < listItems.size() ? data.channels.get(listItems.get(listSel)) : null;
        int cur = host.current();
        return "mode " + new String[] { "watching", "list", "guide", "settings", "help" }[mode] + ", channel " + (cur >= 0 && cur < data.channels.size() ? data.channels.get(cur).number : "-")
                + (mode == LIST ? ", list shows " + FILTERS[listFilter] + " (" + listItems.size() + "), on " + (sel == null ? "-" : sel.number) : "")
                + (mode == GUIDE ? ", guide for " + guideChan.number + " row " + guideSel + " of " + guideRows.size() : "")
                + (mode == SETTINGS ? ", settings row " + setSel : "")
                + (SystemClock.uptimeMillis() < bannerUntil ? ", banner \"" + bannerName + "\"" + (bannerSignal != null ? " " + bannerSignal : "") : "")
                + (message.isEmpty() ? "" : ", message \"" + message + "\"");
    }

    // ---- the buttons ----

    void key(int k) {
        if (mode == HELP)
            mode = NONE;                            // any button closes the help
        else if (mode == GUIDE)
            guideKey(k);
        else if (mode == LIST)
            listKey(k);
        else if (mode == SETTINGS)
            settingsKey(k);
        else
            watchingKey(k);
        invalidate();
        Log.i(PlayerActivity.TAG, "ui: " + state());
    }

    private void watchingKey(int k) {
        int cur = host.current();
        if (k >= DIGIT0 && k <= DIGIT0 + 9) {
            digits += (char) ('0' + k - DIGIT0);
            plainBanner(digits, "Channel number", 2000);
            removeCallbacks(commitDigits);
            postDelayed(commitDigits, 1600);
        } else if (k == OK && !digits.isEmpty())
            commitDigits.run();
        else if (cur < 0)
            return;                                 // nothing to choose from yet
        else if (k == OK || k == UP || k == DOWN)
            openList(k == UP ? -1 : k == DOWN ? 1 : 0);
        else if (k == HOLD_OK || k == INFO)
            showBanner(data.channels.get(cur), true, 8000);
        else if (k == LEFT)
            host.previous();
        else if (k == RIGHT) {
            mode = SETTINGS;
            setSel = 0;
            bannerUntil = 0;
        } else if (k == CH_UP)
            host.step(1);
        else if (k == CH_DOWN)
            host.step(-1);
        else if (k == BACK)
            host.leave();
    }

    private final Runnable commitDigits = new Runnable() {
        @Override
        public void run() {
            removeCallbacks(this);
            String want = digits;
            digits = "";
            for (int i = 0; i < data.channels.size(); i++)
                if (data.channels.get(i).number.equals(want)) {
                    host.tune(i, true);
                    return;
                }
            if (!want.isEmpty())
                plainBanner(want, "No such channel", 2500);
        }
    };

    private void buildList() {
        listItems.clear();
        for (int i = 0; i < data.channels.size(); i++) {
            Data.Channel c = data.channels.get(i);
            if (listFilter == 0 || (listFilter == 1 && c.hd && !c.radio) || (listFilter == 2 && !c.hd && !c.radio) || (listFilter == 3 && c.radio))
                listItems.add(i);
        }
    }

    private void openList(int move) {
        buildList();
        listSel = Math.max(0, listItems.indexOf(host.current()));
        if (move != 0 && !listItems.isEmpty())
            listSel = (listSel + move + listItems.size()) % listItems.size();
        mode = LIST;
        bannerUntil = 0;
        data.loadGuide(listItems.isEmpty() ? null : data.channels.get(listItems.get(listSel)));
    }

    private void listKey(int k) {
        int n = listItems.size();
        if (k == UP) {
            if (n > 0)
                listSel = (listSel - 1 + n) % n;
        } else if (k == DOWN) {
            if (n > 0)
                listSel = (listSel + 1) % n;
        } else if (k == CH_UP)
            listSel = Math.max(0, listSel - (LIST_ROWS - 1));
        else if (k == CH_DOWN)
            listSel = Math.max(0, Math.min(n - 1, listSel + (LIST_ROWS - 1)));
        else if (k == OK) {
            if (n > 0) {
                int i = listItems.get(listSel);
                mode = NONE;
                if (i != host.current())
                    host.tune(i, true);
                else
                    showBanner(data.channels.get(i), false, 4000);
            }
        } else if (k == HOLD_OK || k == FILTER) {
            int keep = n > 0 ? listItems.get(listSel) : host.current();
            listFilter = (listFilter + 1) % FILTERS.length;
            prefs.edit().putInt("list-kind", listFilter).apply();
            buildList();
            listSel = Math.max(0, listItems.indexOf(keep));
        } else if (k == RIGHT) {
            if (n > 0)
                openGuide(data.channels.get(listItems.get(listSel)));
        } else if (k == LEFT || k == BACK)
            mode = NONE;
        else if (k >= DIGIT0 && k <= DIGIT0 + 9) {
            mode = NONE;
            watchingKey(k);
        }
    }

    private List<Data.Prog> guideFrom;              // the channel's programme list the rows were made from

    private void guideFill() {
        long now = System.currentTimeMillis() / 1000;
        guideFrom = guideChan.guide;
        guideRows = new ArrayList<>();
        for (Data.Prog p : guideFrom)
            if (p.end > now)
                guideRows.add(p);
        guideSel = Math.max(0, Math.min(guideSel, guideRows.size() - 1));
    }

    private void openGuide(Data.Channel c) {
        guideChan = c;
        guideSel = 0;
        guideFill();
        mode = GUIDE;
        data.airSchedule(c);
    }

    private void guideKey(int k) {
        int n = guideRows.size();
        if (k == UP)
            guideSel = Math.max(0, guideSel - 1);
        else if (k == DOWN)
            guideSel = Math.max(0, Math.min(n - 1, guideSel + 1));
        else if (k == CH_UP)
            guideSel = Math.max(0, guideSel - (GUIDE_ROWS - 1));
        else if (k == CH_DOWN)
            guideSel = Math.max(0, Math.min(n - 1, guideSel + (GUIDE_ROWS - 1)));
        else if (k == OK) {
            int i = data.channels.indexOf(guideChan);
            mode = NONE;
            if (i >= 0 && i != host.current())
                host.tune(i, true);
        } else if (k == BACK || k == LEFT)
            mode = LIST;
    }

    private String[][] settingsRows() {
        return new String[][] {
                { "Picture shape, this channel", host.shapeText() },
                { "Sound track, this channel", host.trackText() },
                { "Subtitles", host.subtitlesText() },
                { "Programme guide and logos", data.guideUse ? "From Silicondust's service" : "Guide from the broadcast, no logos" },
                { "HDHomeRun", host.boxText() },
                { "Help", "the buttons" } };
    }

    private void settingsKey(int k) {
        int n = settingsRows().length;
        if (k == UP)
            setSel = (setSel - 1 + n) % n;
        else if (k == DOWN)
            setSel = (setSel + 1) % n;
        else if (k == OK || k == RIGHT) {
            if (setSel == 0)
                host.toggleShape();
            else if (setSel == 1)
                host.nextTrack();
            else if (setSel == 2)
                host.toggleSubtitles();
            else if (setSel == 3) {
                data.guideUse = !data.guideUse;
                prefs.edit().putBoolean("guide-service", data.guideUse).apply();
                data.forgetGuide();
                data.loadGuide();
            } else if (setSel == 4)
                host.nextBox();
            else if (setSel == 5)
                mode = HELP;
        } else if (k == LEFT || k == BACK)
            mode = NONE;
    }

    // ---- drawing ----

    private String time(long seconds) {
        return clock.format(new Date(seconds * 1000)).toLowerCase(Locale.US);
    }

    private void panel(Canvas c, float x, float y, float w, float h) {
        fill.setColor(PANEL);
        box.set(x, y, x + w, y + h);
        c.drawRoundRect(box, 12, 12, fill);
    }

    private void row(Canvas c, float x, float y, float w, boolean selected) {
        if (!selected)
            return;
        fill.setColor(SELECTED);
        box.set(x, y, x + w, y + 66);
        c.drawRoundRect(box, 8, 8, fill);
    }

    private float say(Canvas c, String s, float x, float baseline, float size, int colour, boolean bold, float room) {
        text.setTextSize(size);
        text.setColor(colour);
        text.setTypeface(bold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        text.setTextAlign(Paint.Align.LEFT);
        CharSequence shown = room > 0 ? TextUtils.ellipsize(s, text, room, TextUtils.TruncateAt.END) : s;
        c.drawText(shown, 0, shown.length(), x, baseline, text);
        return text.measureText(shown, 0, shown.length());
    }

    private void sayRight(Canvas c, String s, float right, float baseline, float size, int colour) {
        text.setTextSize(size);
        text.setColor(colour);
        text.setTypeface(Typeface.DEFAULT);
        text.setTextAlign(Paint.Align.RIGHT);
        c.drawText(s, right, baseline, text);
        text.setTextAlign(Paint.Align.LEFT);
    }

    private void logo(Canvas c, Bitmap b, float x, float y, float w, float h) {
        if (b == null)
            return;
        float k = Math.min(w / b.getWidth(), h / b.getHeight()), bw = b.getWidth() * k, bh = b.getHeight() * k;
        box.set(x + (w - bw) / 2, y + (h - bh) / 2, x + (w + bw) / 2, y + (h + bh) / 2);
        c.drawBitmap(b, null, box, image);
    }

    @Override
    protected void onDraw(Canvas c) {
        float s = getWidth() / 1920f;
        c.save();
        c.scale(s, s);
        if (picture != null) {                      // a still picture in place of the broadcast, for the read-me's pictures
            box.set(0, 0, 1920, 1080);
            c.drawBitmap(picture, null, box, image);
        } else if (data.demo) {                     // no broadcast behind the menus: a plain backdrop
            if (backdrop == null)
                backdrop = new android.graphics.LinearGradient(0, 0, 1920, 1080, Color.rgb(28, 74, 96), Color.rgb(16, 24, 48), android.graphics.Shader.TileMode.CLAMP);
            fill.setShader(backdrop);
            c.drawRect(0, 0, 1920, 1080, fill);
            fill.setShader(null);
        }
        if (!radioName.isEmpty() && mode == NONE)
            drawRadio(c);
        if (!message.isEmpty())
            drawMessage(c);
        if (!subtitle.isEmpty() && SystemClock.uptimeMillis() < subtitleUntil && picture == null)
            drawSubtitle(c);
        if (mode == LIST)
            drawList(c);
        else if (mode == GUIDE)
            drawGuide(c);
        else if (mode == SETTINGS)
            drawSettings(c);
        else if (mode == HELP)
            drawHelp(c);
        else if (SystemClock.uptimeMillis() < bannerUntil)
            drawBanner(c);
        c.restore();
        if (keyAt > 0) {
            // how long the press took to get onto the screen: to the frame after this drawing was handed over
            final long pressed = keyAt, drawn = SystemClock.uptimeMillis();
            keyAt = 0;
            Choreographer.getInstance().postFrameCallback(t -> Log.i(PlayerActivity.TAG,
                    "button: drawn " + (drawn - pressed) + " ms after the press, on its way to the screen by " + (SystemClock.uptimeMillis() - pressed) + " ms"));
        }
    }

    private static final int[] TELETEXT_COLOURS = { Color.WHITE, Color.rgb(255, 80, 80), Color.rgb(80, 255, 80), Color.rgb(255, 255, 80), Color.rgb(110, 140, 255),
            Color.rgb(255, 100, 255), Color.rgb(90, 255, 255), Color.WHITE };

    /** Subtitles as the broadcaster sends them: lines near the bottom, each run in its own colour (the
     *  colours tell speakers apart), on a dark band so that they read over any picture. Lines keep their
     *  order; each is centred. */
    private void drawSubtitle(Canvas c) {
        List<Integer> rows = new ArrayList<>();
        for (Teletext.Run r : subtitle)
            if (!rows.contains(r.row))
                rows.add(r.row);
        java.util.Collections.sort(rows);
        text.setTextSize(46);
        text.setTypeface(Typeface.DEFAULT_BOLD);
        text.setTextAlign(Paint.Align.LEFT);
        float space = text.measureText(" ");
        boolean lifted = mode == NONE && SystemClock.uptimeMillis() < bannerUntil;   // clear of the banner
        for (int i = 0; i < rows.size(); i++) {
            float base = (lifted ? 740 : 1000) - (rows.size() - 1 - i) * 66, width = 0;
            int end = -1;
            List<Teletext.Run> line = new ArrayList<>();
            for (Teletext.Run r : subtitle)
                if (r.row == rows.get(i))
                    line.add(r);
            for (Teletext.Run r : line) {
                if (end >= 0 && r.col > end)
                    width += (r.col - end) * space;
                width += text.measureText(r.text);
                end = r.col + r.text.length();
            }
            float x = 960 - width / 2;
            fill.setColor(Color.argb(200, 0, 0, 0));
            box.set(x - 18, base - 50, x + width + 18, base + 16);
            c.drawRoundRect(box, 8, 8, fill);
            end = -1;
            for (Teletext.Run r : line) {
                if (end >= 0 && r.col > end)
                    x += (r.col - end) * space;
                text.setColor(TELETEXT_COLOURS[r.colour & 7]);
                c.drawText(r.text, x, base, text);
                x += text.measureText(r.text);
                end = r.col + r.text.length();
            }
        }
    }

    private void drawMessage(Canvas c) {
        text.setTextSize(40);
        text.setTypeface(Typeface.DEFAULT);
        text.setTextAlign(Paint.Align.CENTER);
        text.setColor(Color.BLACK);
        c.drawText(message, 962, 482, text);
        text.setColor(WHITE);
        c.drawText(message, 960, 480, text);
        text.setTextAlign(Paint.Align.LEFT);
    }

    private void drawRadio(Canvas c) {
        text.setTextSize(64);
        text.setTypeface(Typeface.DEFAULT_BOLD);
        text.setTextAlign(Paint.Align.CENTER);
        text.setColor(WHITE);
        c.drawText(radioName, 960, 380, text);
        text.setTextSize(30);
        text.setTypeface(Typeface.DEFAULT);
        text.setColor(GREY);
        c.drawText("Radio", 960, 430, text);
        text.setTextAlign(Paint.Align.LEFT);
    }

    private void drawList(Canvas c) {
        int n = listItems.size(), top = Math.max(0, Math.min(listSel - LIST_ROWS / 2, n - LIST_ROWS));
        boolean logos = data.anyLogo;
        float x = 60, y = 70, w = 1180;
        panel(c, x, y, w, 872);
        say(c, "Channels", 90, 133, 40, WHITE, false, 0);
        // the four kinds, the one in use picked out
        float right = 1210;
        text.setTextSize(26);
        for (int k = FILTERS.length - 1; k >= 0; k--) {
            float tw = text.measureText(FILTERS[k]) + 36;
            box.set(right - tw, 98, right, 150);
            if (k == listFilter) {
                fill.setColor(GREEN);
                c.drawRoundRect(box, 26, 26, fill);
            } else {
                line.setColor(EDGE);
                c.drawRoundRect(box, 26, 26, line);
            }
            say(c, FILTERS[k], right - tw + 18, 133, 26, k == listFilter ? Color.rgb(16, 19, 26) : GREY, k == listFilter, 0);
            right -= tw + 10;
        }
        if (n == 0)
            say(c, listFilter == 0 ? "No channels" : "No " + FILTERS[listFilter] + " channels in the list", 106, 197, 32, WHITE, false, 0);
        int cur = host.current();
        float xLogo = 136, xNum = logos ? 222 : 138, xName = xNum + 110;
        for (int i = top; i < Math.min(n, top + LIST_ROWS); i++) {
            Data.Channel ch = data.channels.get(listItems.get(i));
            float ry = 153 + (i - top) * 66, base = ry + 44;
            row(c, 90, ry, 1120, i == listSel);
            if (listItems.get(i) == cur) {
                fill.setColor(GREEN);
                c.drawCircle(115, ry + 33, 9, fill);
            }
            if (logos)
                logo(c, ch.logo, xLogo, ry + 7, 70, 52);
            say(c, ch.number, xNum, base, 32, WHITE, true, 0);
            String kind = ch.kind();
            text.setTextSize(24);
            float kindW = text.measureText(kind), room = 1194 - kindW - 32 - xName;
            float nameW = say(c, ch.name, xName, base, 32, WHITE, false, room);
            Data.Prog[] nn = data.nowNext(ch);
            if (nn[0] != null && room - nameW > 80)
                say(c, nn[0].title, xName + nameW + 22, base, 26, i == listSel ? Color.rgb(214, 226, 245) : GREY, false, room - nameW - 22);
            sayRight(c, kind, 1194, base - 2, 24, i == listSel ? Color.rgb(214, 226, 245) : GREY);
        }
        say(c, "OK: watch    Hold OK: show " + FILTERS[(listFilter + 1) % FILTERS.length] + "    Right: what is on later    Left or Back: close", 90, 912, 24, GREY, false, 1120);
    }

    private void drawGuide(Canvas c) {
        float x = 60, y = 70, w = 1300;
        panel(c, x, y, w, 838);
        float tx = 90;
        if (guideChan.logo != null) {
            logo(c, guideChan.logo, 90, 95, 96, 72);
            tx = 204;
        }
        tx += say(c, guideChan.number, tx, 143, 40, WHITE, false, 0) + 30;
        say(c, guideChan.name, tx, 143, 40, WHITE, false, 1330 - tx);
        if (guideChan.guide != guideFrom)
            guideFill();                            // more has arrived since the guide was opened
        int n = guideRows.size(), top = Math.max(0, Math.min(guideSel - GUIDE_ROWS / 2, n - GUIDE_ROWS));
        long now = System.currentTimeMillis() / 1000;
        if (n == 0)
            say(c, "Nothing is known about what is on this channel", 106, 222, 32, WHITE, false, 1200);
        for (int i = top; i < Math.min(n, top + GUIDE_ROWS); i++) {
            Data.Prog p = guideRows.get(i);
            float ry = 178 + (i - top) * 66, base = ry + 44;
            row(c, 90, ry, 1240, i == guideSel);
            say(c, time(p.start), 106, base, 32, YELLOW, false, 0);
            say(c, p.title, 296, base, 32, WHITE, false, p.start <= now ? 880 : 1020);
            if (p.start <= now && p.end > now)
                sayRight(c, "on now", 1314, base - 2, 24, i == guideSel ? Color.rgb(214, 226, 245) : GREY);
        }
        if (guideSel < n) {
            Data.Prog p = guideRows.get(guideSel);
            float ty = 688;
            if (!p.episode.isEmpty()) {
                say(c, p.episode, 90, ty, 27, GREY, false, 1240);
                ty += 38;
            }
            if (!p.text.isEmpty()) {
                text.setTextSize(27);
                text.setColor(Color.rgb(230, 233, 238));
                text.setTypeface(Typeface.DEFAULT);
                StaticLayout sl = StaticLayout.Builder.obtain(p.text, 0, p.text.length(), text, 1240).setAlignment(Layout.Alignment.ALIGN_NORMAL)
                        .setLineSpacing(0, 1.15f).setMaxLines(3).setEllipsize(TextUtils.TruncateAt.END).build();
                c.save();
                c.translate(90, ty - 28);
                sl.draw(c);
                c.restore();
                ty += sl.getHeight() + 2;
            }
            say(c, time(p.start) + " to " + time(p.end), 90, ty, 27, GREY, false, 0);
        }
        say(c, (data.fromAir ? "From the broadcast" : "From Silicondust's guide service") + "    OK: watch this channel    Left or Back: channel list", 90, 878, 24, GREY, false, 1240);
    }

    private void drawSettings(Canvas c) {
        String[][] rows = settingsRows();
        panel(c, 210, 70, 1560, 148 + rows.length * 66);
        say(c, "Settings", 240, 133, 40, WHITE, false, 0);
        for (int i = 0; i < rows.length; i++) {
            float ry = 153 + i * 66;
            row(c, 240, ry, 1500, i == setSel);
            say(c, rows[i][0], 256, ry + 44, 32, WHITE, false, 640);
            say(c, rows[i][1], 924, ry + 44, 32, YELLOW, false, 800);
        }
        say(c, "Up / Down: choose    OK or Right: change    Left or Back: close", 240, 153 + rows.length * 66 + 42, 24, GREY, false, 0);
    }

    private static final String[][] HELP_ROWS = {
            { "OK, Up or Down", "open the channel list" },
            { "Hold OK", "the signal (good, interference or bad), and what is on now and next" },
            { "Left", "back to the channel you were on before" },
            { "Right", "settings (subtitles, the sound track and the picture shape are chosen there)" },
            { "Back", "leave" },
            { "In the channel list", "OK watches a channel, Hold OK shows All, HD, SD or Radio, Right shows what is on later, Left or Back closes the list" },
            { "Other buttons", "Channel up / down and the number buttons change channel, on a remote that has them" } };

    private void drawHelp(Canvas c) {
        text.setTextSize(32);
        text.setTypeface(Typeface.DEFAULT);
        List<StaticLayout> layouts = new ArrayList<>();
        float h = 0;
        for (String[] r : HELP_ROWS) {
            text.setColor(WHITE);
            StaticLayout sl = StaticLayout.Builder.obtain(r[1], 0, r[1].length(), new TextPaint(text), 680).setLineSpacing(0, 1.25f).build();
            layouts.add(sl);
            h += sl.getHeight() + 6;
        }
        panel(c, 420, 100, 1090, 150 + h + 70);
        say(c, "The buttons", 464, 186, 44, WHITE, true, 0);
        float y = 220;
        for (int i = 0; i < HELP_ROWS.length; i++) {
            say(c, HELP_ROWS[i][0], 464, y + 36, 32, YELLOW, false, 320);
            c.save();
            c.translate(800, y);
            layouts.get(i).draw(c);
            c.restore();
            y += layouts.get(i).getHeight() + 6;
        }
        say(c, "Volume and mute are the TV's own. Press any button to close this.", 464, y + 50, 24, GREY, false, 0);
    }

    private void drawBanner(Canvas c) {
        boolean hasLogo = bannerChan != null && bannerChan.logo != null;
        text.setTextSize(64);
        text.setTypeface(Typeface.DEFAULT_BOLD);
        float numW = bannerNumber.isEmpty() ? 0 : text.measureText(bannerNumber) + 60;
        text.setTextSize(44);
        text.setTypeface(Typeface.DEFAULT);
        float nameW = text.measureText(bannerName);
        text.setTextSize(26);
        float subW = text.measureText(bannerSub);
        float inner = Math.max(Math.max((hasLogo ? 134 : 0) + numW + nameW, subW), 452), w = Math.min(1760, inner + 68);
        float h = bannerSignal != null ? 212 : 176, y = 990 - h;
        panel(c, 80, y, w, h);
        float x = 114;
        if (hasLogo) {
            logo(c, bannerChan.logo, 114, y + 26, 112, 84);
            x += 134;
        }
        if (!bannerNumber.isEmpty()) {
            say(c, bannerNumber, x, y + 80, 64, WHITE, true, 0);
            x += numW;
        }
        say(c, bannerName, x, y + 80, 44, WHITE, false, 80 + w - 34 - x);
        say(c, bannerSub, 114, y + 148, 26, GREY, false, w - 68);
        if (bannerSignal != null)
            say(c, bannerSignal, 114, y + 184, 26, bannerLevel == 0 ? GREEN : bannerLevel == 1 ? YELLOW : RED, false, 0);
    }
}
