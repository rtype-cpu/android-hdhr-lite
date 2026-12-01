package au.home.hdhr;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * What the app knows from outside itself: the HDHomeRun's channels and tuner figures, and Silicondust's
 * guide (what is on, and a logo for most channels). Everything is fetched off the main thread; a change
 * is announced on the main thread through `changed`.
 *
 * Made so that nothing looks broken without the guide service: with it unreachable or switched off, what
 * is on is read from the broadcast itself (see `air`), and the channels simply have no logos.
 */
class Data {
    static class Prog {
        long start, end;                            // seconds since 1970
        String title = "", episode = "", text = "";
    }

    static class Channel {
        String number = "", name = "", url = "", codec = "";
        boolean hd, radio;
        long frequency;                             // where it is broadcast, and which of that frequency's services it is
        int program;
        String logoUrl;
        Bitmap logo;                                // only set once the picture has really been loaded
        List<Prog> guide = new ArrayList<>();

        String kind() {
            if (radio)
                return "Radio";
            return (hd ? "HD" : "SD") + (codec.isEmpty() ? "" : "  " + codec.replace("MPEG2", "MPEG-2").replace("H264", "H.264"));
        }
    }

    static final String GUIDE_API = "https://api.hdhomerun.com/api/guide";
    final List<Channel> channels = new ArrayList<>();
    final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService work = Executors.newFixedThreadPool(3);
    private final Context context;
    private final Runnable changed;
    String box;
    Reception reception;                            // the count of what is lost on the way, if the player is being watched
    boolean guideUse = true, anyLogo;
    boolean demo;                                   // invented channels and programmes, nothing asked of anyone
    boolean fromAir;                                // what is known about programmes came from the broadcast
    private long guideAt, guideFailedAt;
    private boolean guideBusy;
    // the broadcast's own guide: one frequency is read at a time, on a tuner nobody is using
    private final ExecutorService airWork = Executors.newSingleThreadExecutor();
    private final Map<Long, Eit> airRead = new HashMap<>();     // only touched on the airWork thread
    private final Map<Long, Long> airWhen = new HashMap<>(), airDeep = new HashMap<>();
    private final List<Long> airQueue = new ArrayList<>();
    private boolean airBusy;
    private long airNotBefore;
    private int airAge;                             // goes up when what was read is thrown away

    Data(Context context, String box, Runnable changed) {
        this.context = context;
        this.box = box;
        this.changed = changed;
    }

    static byte[] fetch(String address, int timeoutMs) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(address).openConnection();
        c.setConnectTimeout(timeoutMs);
        c.setReadTimeout(timeoutMs * 2);
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[32768];
            int n;
            while ((n = in.read(b)) > 0)
                out.write(b, 0, n);
            return out.toByteArray();
        } finally {
            c.disconnect();
        }
    }

    /** The HDHomeRun's channel list: television channels, and radio ones (sound only). */
    void loadChannels(final Runnable done, final Runnable failed) {
        work.execute(() -> {
            try {
                JSONArray a;
                try {                               // with where each channel is broadcast, which the broadcast's guide needs
                    a = new JSONArray(new String(fetch("http://" + box + "/lineup.json?tuning", 4000), "UTF-8"));
                } catch (Exception e) {
                    a = new JSONArray(new String(fetch("http://" + box + "/lineup.json", 4000), "UTF-8"));
                }
                final List<Channel> got = new ArrayList<>();
                for (int i = 0; i < a.length(); i++) {
                    JSONObject o = a.getJSONObject(i);
                    Channel c = new Channel();
                    c.number = o.optString("GuideNumber");
                    c.name = o.optString("GuideName");
                    c.url = o.optString("URL");
                    c.codec = o.optString("VideoCodec");
                    c.hd = o.optInt("HD", 0) == 1;
                    c.frequency = o.optLong("Frequency");
                    c.program = o.optInt("ProgramNumber");
                    c.radio = c.codec.isEmpty() && !o.optString("AudioCodec").isEmpty();
                    if (c.url.isEmpty() || (c.codec.isEmpty() && !c.radio))
                        continue;                   // an entry with nothing to play
                    got.add(c);
                }
                main.post(() -> {
                    channels.clear();
                    channels.addAll(got);
                    done.run();
                });
            } catch (Exception e) {
                Log.e(PlayerActivity.TAG, "channels: could not be read from " + box + ": " + e);
                main.post(failed);
            }
        });
    }

    /** Invented channels and programmes, so that pictures of the app can be made that show no
     *  broadcaster's name, logo or programme. Started with the test option "demo". */
    void demo() {
        demo = true;
        box = "192.168.0.10";
        String[] names = { "Bayside", "City News", "Harbour TV", "Kids Club", "Sport Central", "Classic Films", "Nature World", "The Kitchen",
                "Music Box", "Science Now", "Travel Tales", "Drama Room", "Coast Radio", "Radio Classics" };
        String[] titles = { "Morning Report", "The Long Garden", "Harbour Life", "Puzzle Hour", "Match of the Week", "The Silver Screen",
                "Wild Rivers", "Baking Day", "Top Twenty", "How Things Work", "Island Roads", "The Lighthouse", "Afternoon Concert",
                "Evening Report", "Quiz Night", "Small Boats", "City Stories", "Late Film" };
        channels.clear();
        long start = System.currentTimeMillis() / 1000 / 1800 * 1800;
        for (int i = 0; i < names.length; i++) {
            Channel c = new Channel();
            c.number = String.valueOf(i + 1);
            c.name = names[i];
            c.radio = i >= 12;
            c.hd = !c.radio && i % 3 != 0;
            c.codec = c.radio ? "" : c.hd ? "H264" : "MPEG2";
            long t = start;
            for (int k = 0; k < 14; k++) {
                Prog p = new Prog();
                p.start = t;
                t += (k + i) % 3 == 0 ? 3600 : 1800;
                p.end = t;
                p.title = titles[(i * 5 + k) % titles.length];
                p.text = "An invented programme: this channel and everything on it are made up, to show the app without showing anyone's broadcast.";
                c.guide.add(p);
            }
            channels.add(c);
        }
    }

    Channel byNumber(String number) {
        for (Channel c : channels)
            if (c.number.equals(number))
                return c;
        return null;
    }

    /** What is on a channel at this moment (index 0) and after it (index 1); either may be null. */
    Prog[] nowNext(Channel c) {
        long t = System.currentTimeMillis() / 1000;
        Prog[] r = new Prog[2];
        if (c == null)
            return r;
        for (int i = 0; i < c.guide.size(); i++) {
            Prog p = c.guide.get(i);
            if (p.start <= t && p.end > t) {
                r[0] = p;
                if (i + 1 < c.guide.size())
                    r[1] = c.guide.get(i + 1);
                break;
            }
        }
        return r;
    }

    void forgetGuide() {
        guideAt = guideFailedAt = 0;
        anyLogo = fromAir = false;
        airWhen.clear();
        airDeep.clear();
        airQueue.clear();
        airNotBefore = 0;
        final int age = ++airAge;
        airWork.execute(() -> {
            if (age == airAge)
                airRead.clear();
        });
        for (Channel c : channels) {
            c.guide = new ArrayList<>();
            c.logo = null;
        }
    }

    /** Silicondust's guide for every channel it knows: asked when a list opens, kept for half an hour;
     *  after a failure not asked again for ten minutes. */
    void loadGuide() {
        loadGuide(null);
    }

    /** `first` is the channel the viewer is looking at: with the broadcast's guide, its frequency is read first. */
    void loadGuide(Channel first) {
        long now = System.currentTimeMillis();
        if (demo)
            return;
        if (!guideUse || guideFailedAt > guideAt)
            air(first);
        if (!guideUse || guideBusy || channels.isEmpty() || (guideAt != 0 && now - guideAt < 30 * 60000L) || (guideFailedAt != 0 && now - guideFailedAt < 10 * 60000L))
            return;
        guideBusy = true;
        work.execute(() -> {
            try {
                String auth = new JSONObject(new String(fetch("http://" + box + "/discover.json", 4000), "UTF-8")).optString("DeviceAuth");
                if (auth.isEmpty())
                    throw new Exception("the HDHomeRun gave no key for the guide");
                JSONArray a = new JSONArray(new String(fetch(GUIDE_API + "?DeviceAuth=" + auth + "&Duration=12", 8000), "UTF-8"));
                final Map<String, List<Prog>> by = new HashMap<>();
                final Map<String, String> logos = new HashMap<>();
                for (int i = 0; i < a.length(); i++) {
                    JSONObject o = a.getJSONObject(i);
                    JSONArray g = o.optJSONArray("Guide");
                    List<Prog> rows = new ArrayList<>();
                    for (int k = 0; g != null && k < g.length(); k++) {
                        JSONObject e = g.getJSONObject(k);
                        Prog p = new Prog();
                        p.start = e.optLong("StartTime");
                        p.end = e.optLong("EndTime");
                        p.title = e.optString("Title");
                        String ep = e.optString("EpisodeNumber"), et = e.optString("EpisodeTitle");
                        p.episode = (ep + " " + et).trim();
                        p.text = e.optString("Synopsis");
                        rows.add(p);
                    }
                    by.put(o.optString("GuideNumber"), rows);
                    if (!o.optString("ImageURL").isEmpty())
                        logos.put(o.optString("GuideNumber"), o.optString("ImageURL"));
                }
                main.post(() -> {
                    guideBusy = false;
                    if (!guideUse)
                        return;                     // switched off while it was being fetched
                    fromAir = false;
                    airQueue.clear();
                    for (Channel c : channels) {
                        if (by.containsKey(c.number))
                            c.guide = by.get(c.number);
                        c.logoUrl = logos.get(c.number);
                    }
                    guideAt = System.currentTimeMillis();
                    guideFailedAt = 0;
                    changed.run();
                    loadLogos();
                });
            } catch (Exception e) {
                Log.i(PlayerActivity.TAG, "guide: not available (" + e + ")");
                main.post(() -> {
                    guideFailedAt = System.currentTimeMillis();
                    guideBusy = false;
                    air(null);                      // nothing from the service: the broadcast's own guide instead
                });
            }
        });
    }

    // ---- the broadcast's own guide ----
    //
    // Every frequency carries what is on now and next for its own channels, and a schedule for the days
    // ahead. A channel's own stream from the HDHomeRun does not include it, so a frequency is received
    // whole for a few seconds on a tuner nobody is using: three seconds is enough for now and next (it
    // comes round within two), eighteen for the schedule (measured here: all of it within 17 s). The
    // frequencies are read one after another, the viewer's own first, and again after twenty minutes.
    // If every tuner is busy it is left for two minutes.

    static final int AIR_QUICK = 3, AIR_DEEP = 18;

    /** Reads the broadcast's guide for every frequency not read lately; `first` is read before the rest. */
    void air(Channel first) {
        long now = System.currentTimeMillis();
        if (channels.isEmpty() || now < airNotBefore)
            return;
        List<Long> want = new ArrayList<>();
        if (first != null && first.frequency != 0)
            want.add(first.frequency);
        for (Channel c : channels)
            if (c.frequency != 0 && !want.contains(c.frequency))
                want.add(c.frequency);
        for (Long f : want) {
            Long when = airWhen.get(f);
            if ((when != null && now - when < 20 * 60000L) || airQueue.contains(-f))
                continue;
            boolean front = first != null && f == first.frequency;
            if (front)
                airQueue.remove(f);
            if (front)
                airQueue.add(0, f);
            else if (!airQueue.contains(f))
                airQueue.add(f);
        }
        airNext();
    }

    /** The schedule for the hours ahead on one channel's frequency: asked for when its guide is opened. */
    void airSchedule(Channel c) {
        long now = System.currentTimeMillis();
        if (c == null || c.frequency == 0 || !(fromAir || !guideUse) || now < airNotBefore)
            return;
        Long when = airDeep.get(c.frequency);
        if (when != null && now - when < 20 * 60000L)
            return;
        airDeep.put(c.frequency, now);
        airQueue.remove((Long) c.frequency);
        airQueue.add(0, -c.frequency);              // below zero: the long read
        airNext();
    }

    private void airNext() {
        if (airBusy || airQueue.isEmpty())
            return;
        final long entry = airQueue.remove(0), frequency = Math.abs(entry);
        final int seconds = entry < 0 ? AIR_DEEP : AIR_QUICK, age = airAge;
        String base = null;
        for (Channel c : channels)
            if (c.url.contains("/auto/"))
                base = c.url.substring(0, c.url.indexOf("/auto/"));
        if (base == null)
            return;
        final String address = base + "/auto/ch" + frequency + "?duration=" + seconds;
        airBusy = true;
        airWhen.put(frequency, System.currentTimeMillis());
        airWork.execute(() -> {
            Eit eit = airRead.get(frequency);
            if (eit == null)
                airRead.put(frequency, eit = new Eit());
            int before = eit.sections;
            boolean busy = false;
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(address).openConnection();
                c.setConnectTimeout(3000);
                c.setReadTimeout(4000);
                if (c.getResponseCode() != 200) {
                    busy = true;                    // 503: every tuner is in use (or this frequency gives nothing)
                    throw new Exception("answer " + c.getResponseCode() + ", " + c.getHeaderField("X-HDHomeRun-Error"));
                }
                InputStream in = c.getInputStream();
                byte[] b = new byte[188 * 512];
                int have = 0, n;
                long until = System.currentTimeMillis() + (seconds + 2) * 1000L;
                while (System.currentTimeMillis() < until && (n = in.read(b, have, b.length - have)) > 0) {
                    have += n;
                    int at = 0;
                    while (at + 188 <= have) {
                        if (b[at] != 0x47) {
                            at++;                   // out of step: look for the next packet start
                            continue;
                        }
                        eit.feed(b, at);
                        at += 188;
                    }
                    System.arraycopy(b, at, b, 0, have - at);
                    have -= at;
                }
            } catch (Exception e) {
                Log.i(PlayerActivity.TAG, "broadcast guide: " + frequency + " not read (" + e + ")");
            } finally {
                if (c != null)
                    c.disconnect();
            }
            final Map<Integer, List<Prog>> got = new HashMap<>();
            if (eit.sections > before)
                for (Channel ch : new ArrayList<>(channels))
                    if (ch.frequency == frequency)
                        got.put(ch.program, eit.programmes(ch.program));
            Log.i(PlayerActivity.TAG, "broadcast guide: " + frequency + " read for " + seconds + " s, " + (eit.sections - before) + " sections");
            final boolean wasBusy = busy;
            main.post(() -> {
                airBusy = false;
                if (age != airAge)
                    return;
                if (wasBusy) {                      // not now: forget what was queued and ask again in two minutes
                    airWhen.remove(frequency);
                    airDeep.remove(frequency);
                    airQueue.clear();
                    airNotBefore = System.currentTimeMillis() + 2 * 60000L;
                    return;
                }
                if (guideUse && guideAt > guideFailedAt)
                    return;                       // the service answered meanwhile: its guide stays
                boolean any = false;
                for (Channel ch : channels) {
                    List<Prog> rows = ch.frequency == frequency ? got.get(ch.program) : null;
                    if (rows != null && !rows.isEmpty()) {
                        ch.guide = rows;
                        any = true;
                    }
                }
                if (any) {
                    fromAir = true;
                    changed.run();
                }
                airNext();
            });
        });
    }

    /** Logos are kept on the device for a week, so the list has them at once the next time. A logo is
     *  only ever shown after its picture has really been loaded. */
    private void loadLogos() {
        final File dir = new File(context.getCacheDir(), "logos");
        dir.mkdirs();
        for (final Channel c : new ArrayList<>(channels)) {
            if (c.logoUrl == null || c.logo != null)
                continue;
            final String url = c.logoUrl;
            work.execute(() -> {
                try {
                    File f = new File(dir, Integer.toHexString(url.hashCode()) + ".png");
                    byte[] data;
                    if (f.exists() && System.currentTimeMillis() - f.lastModified() < 7 * 86400000L) {
                        data = new byte[(int) f.length()];
                        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                            int at = 0, n;
                            while (at < data.length && (n = in.read(data, at, data.length - at)) > 0)
                                at += n;
                        }
                    } else {
                        data = fetch(url, 6000);
                        try (FileOutputStream out = new FileOutputStream(f)) {
                            out.write(data);
                        }
                    }
                    Bitmap full = BitmapFactory.decodeByteArray(data, 0, data.length);
                    if (full == null)
                        return;
                    // kept at twice the size it is drawn in the list, which is also enough for the larger headings
                    final Bitmap small = Bitmap.createScaledBitmap(full, 192, 192 * full.getHeight() / Math.max(1, full.getWidth()), true);
                    main.post(() -> {
                        c.logo = small;
                        anyLogo = true;
                        changed.run();
                    });
                } catch (Exception ignored) {
                    // no logo for this channel: its row simply has none
                }
            });
        }
    }

    interface SignalResult {
        void got(String word, int level);           // level 0 good, 1 interference, 2 bad; word null if nothing is known
    }

    /** How the channel is being received, in a word, from the HDHomeRun's own figures for its tuner. */
    void signal(final Channel c, final SignalResult result) {
        if (demo) {
            result.got("Signal: Good", 0);
            return;
        }
        work.execute(() -> {
            String word = null;
            int level = 0;
            try {
                JSONArray a = new JSONArray(new String(fetch("http://" + box + "/status.json", 3000), "UTF-8"));
                for (int i = 0; i < a.length(); i++) {
                    JSONObject t = a.getJSONObject(i);
                    if (!c.number.equals(t.optString("VctNumber")) || !t.has("SignalQualityPercent"))
                        continue;
                    int q = Math.min(t.optInt("SignalQualityPercent"), t.optInt("SymbolQualityPercent")), ss = t.optInt("SignalStrengthPercent");
                    level = q < 60 || ss < 40 ? 2 : q < 80 ? 1 : 0;
                    word = "";
                }
            } catch (Exception ignored) {
                // no figures from the HDHomeRun: the count of what is lost decides alone
            }
            // Good: nothing lost in the last minute and the figures are high. Interference detected: pieces
            // are being lost, or the quality figures are middling, while the signal is strong. Bad: the
            // HDHomeRun's own figures are low, or a lot is being lost.
            int lost = reception == null ? -1 : reception.lastMinute();
            if (lost >= 20)
                level = 2;
            else if (lost > 0)
                level = Math.max(level, 1);
            if (word != null || lost >= 0)
                word = level == 2 ? "Signal: Bad" : level == 1 ? "Signal: Interference detected" : "Signal: Good";
            final String w = word;
            final int l = level;
            main.post(() -> result.got(w, l));
        });
    }
}
