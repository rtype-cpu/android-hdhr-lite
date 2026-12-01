package au.home.hdhr;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.SurfaceView;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;

import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.exoplayer.DecoderReuseEvaluation;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.analytics.AnalyticsListener;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;
import androidx.media3.extractor.DefaultExtractorsFactory;
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Live TV from an HDHomeRun on an Android TV.
 *
 * The picture is the system's player (ExoPlayer with the TV's hardware decoders) on a surface; everything
 * over it (channel list, guide, settings, banner) is drawn by Ui, a single view on top. Data fetches the
 * channel list, the guide and the logos.
 *
 * Extras for tests: "box" the HDHomeRun's address, "channel" a channel number to go to, "tunnel"
 * true/false for tunneled playback (the TV keeps sound and picture in step itself; remembered), "url" a
 * stream address to play in place of every channel (a recording served from the PC). What happens is
 * written to the log under the tag HDHR.
 */
public class PlayerActivity extends Activity implements Ui.Host {
    static final String TAG = "HDHR";
    private final Handler main = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;
    private SurfaceView surface;
    private Ui ui;
    private Data data;
    private ExoPlayer player;
    private DefaultTrackSelector selector;
    private String box, testUrl;                    // the HDHomeRun's address: given for a test, or found
    private String testBoxes;                       // for a test: the HDHomeRuns to take as found, with commas between
    private boolean demo;                           // invented channels and no player: for the read-me's pictures
    private final List<String> boxes = new ArrayList<>();           // every HDHomeRun found
    private final java.util.Map<String, String> boxNames = new java.util.HashMap<>();
    final Reception reception = new Reception();
    private boolean tunnel;
    private int cur = -1, prev = -1, failures;
    private long asked, frames, framesAtLast, dropped, lastStatus;
    private boolean showing;                        // the channel asked for has given a picture (or, for radio, sound)
    private final List<Tracks.Group> soundTracks = new ArrayList<>();
    private boolean subtitles;
    // the broadcast's picture rate, worked out from the spacing of the pictures as they are shown
    private final long[] gaps = new long[24];
    private int gapCount;
    private long lastPictureUs = -1;
    private float rateAsked;
    private int playCount;                          // goes up with every channel start, so that a late subtitle of the last one is dropped

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        prefs = getPreferences(MODE_PRIVATE);
        tunnel = prefs.getBoolean("tunnel", false);
        subtitles = prefs.getBoolean("subtitles", false);
        readExtras(getIntent());
        data = new Data(this, box != null ? box : prefs.getString("box", ""), () -> ui.invalidate());
        data.reception = reception;
        data.guideUse = prefs.getBoolean("guide-service", true);
        FrameLayout root = new FrameLayout(this);
        surface = new SurfaceView(this);
        root.addView(surface, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));
        ui = new Ui(this, data, this, prefs);
        root.addView(ui, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
        screenRate(prefs.getFloat("screen-rate", 50f));
        build();
        findThenLoad(getIntent().getStringExtra("channel"));
    }

    /** The HDHomeRun is looked for on the network each time the app starts (it takes a fraction of a
     *  second); the address it had last time is the fallback when nothing answers. */
    private void findThenLoad(final String wanted) {
        if (demo) {
            data.demo();
            cur = 1;
            ui.invalidate();
            return;
        }
        if (box != null) {
            loadChannels(wanted);
            return;
        }
        ui.setMessage("Looking for the HDHomeRun...");
        new Thread(() -> {
            final List<String> found = testBoxes != null ? java.util.Arrays.asList(testBoxes.split(",")) : Find.tuners();
            // what each one calls itself, for settings where there is more than one to choose from
            final java.util.Map<String, String> names = new java.util.HashMap<>();
            if (found.size() > 1)
                for (String b : found)
                    try {
                        org.json.JSONObject o = new org.json.JSONObject(new String(Data.fetch("http://" + b + "/discover.json", 2000), "UTF-8"));
                        names.put(b, (o.optString("FriendlyName", "HDHomeRun") + " " + o.optString("DeviceID")).trim());
                    } catch (Exception ignored) {
                        // it stays "HDHomeRun"
                    }
            main.post(() -> {
                if (player == null)
                    return;
                String remembered = prefs.getString("box", "");
                boxes.clear();
                boxes.addAll(found);
                boxNames.putAll(names);
                if (!found.isEmpty()) {
                    data.box = found.contains(remembered) ? remembered : found.get(0);
                    prefs.edit().putString("box", data.box).apply();
                } else if (!remembered.isEmpty())
                    data.box = remembered;
                else {
                    ui.setMessage("No HDHomeRun was found on the network. Is it switched on and connected?");
                    main.postDelayed(() -> {
                        if (player != null)
                            findThenLoad(wanted);
                    }, 8000);
                    return;
                }
                loadChannels(wanted);
            });
        }, "find").start();
    }

    private void loadChannels(final String wanted) {
        ui.setMessage("Looking for the HDHomeRun...");
        data.loadChannels(() -> {
            Log.i(TAG, "channels: " + data.channels.size() + " from " + data.box);
            ui.setMessage("");
            if (data.channels.isEmpty()) {
                ui.setMessage("The HDHomeRun has no channels. Run a channel scan on it first.");
                return;
            }
            Data.Channel c = data.byNumber(wanted != null ? wanted : prefs.getString("last-channel", ""));
            tune(c == null ? 0 : data.channels.indexOf(c), true);
            data.loadGuide();
        }, () -> {
            ui.setMessage("The HDHomeRun is not answering. Is it switched on and connected?");
            main.postDelayed(() -> {
                if (player != null && data.channels.isEmpty())
                    findThenLoad(wanted);
            }, 5000);
        });
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        boolean was = tunnel;
        readExtras(intent);
        if (was != tunnel)
            build();
        Data.Channel c = data.byNumber(intent.getStringExtra("channel"));
        if (c != null)
            tune(data.channels.indexOf(c), true);
        else if (was != tunnel && cur >= 0)
            tune(cur, true);
    }

    private void readExtras(Intent in) {
        if (in.hasExtra("box"))
            box = in.getStringExtra("box");
        if (in.hasExtra("boxes"))
            testBoxes = in.getStringExtra("boxes");
        demo = in.getBooleanExtra("demo", false);
        final String picture = in.getStringExtra("backdrop");
        if (picture != null)                        // a still picture drawn over the broadcast, under the menus
            new Thread(() -> {
                try {
                    byte[] b = Data.fetch(picture, 5000);
                    final android.graphics.Bitmap bm = android.graphics.BitmapFactory.decodeByteArray(b, 0, b.length);
                    main.post(() -> {
                        if (ui != null)
                            ui.setPicture(bm);
                    });
                } catch (Exception e) {
                    Log.i(TAG, "backdrop: not loaded (" + e + ")");
                }
            }, "backdrop").start();
        if (in.hasExtra("url"))
            testUrl = in.getStringExtra("url");
        if (in.hasExtra("tunnel")) {
            tunnel = in.getBooleanExtra("tunnel", false);
            prefs.edit().putBoolean("tunnel", tunnel).apply();
        }
    }

    /** The screen is asked for the mode that matches the broadcast: 50 a second where broadcasts are 25
     *  or 50 pictures a second, 60 where they are 30 or 60. It starts with what the last channel needed
     *  (50 the first time) and changes if the pictures turn out to be spaced otherwise. */
    private void screenRate(float want) {
        if (want == rateAsked)
            return;
        rateAsked = want;
        prefs.edit().putFloat("screen-rate", want).apply();
        Display d = getWindowManager().getDefaultDisplay();
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        for (Display.Mode m : d.getSupportedModes())
            if (Math.abs(m.getRefreshRate() - want) < 0.5f && m.getPhysicalWidth() == d.getMode().getPhysicalWidth()) {
                lp.preferredDisplayModeId = m.getModeId();
                Log.i(TAG, "screen: asking for mode " + m.getModeId() + ", " + m.getPhysicalWidth() + "x" + m.getPhysicalHeight() + " at " + m.getRefreshRate());
            }
        getWindow().setAttributes(lp);
    }

    // ---- what the interface asks for (Ui.Host) ----

    @Override
    public int current() {
        return cur;
    }

    @Override
    public void tune(int index, boolean quick) {
        if (data.channels.isEmpty())
            return;
        int n = data.channels.size();
        index = (index % n + n) % n;
        if (index != cur) {
            prev = cur;
            cur = index;
        }
        failures = 0;
        ui.showBanner(data.channels.get(cur), false, 4000);
        main.removeCallbacks(playNow);
        main.postDelayed(playNow, quick ? 0 : 450);   // a quick run of presses only plays the last one
        data.loadGuide(data.channels.get(cur));
    }

    @Override
    public void previous() {
        if (prev >= 0 && prev != cur)
            tune(prev, true);
    }

    @Override
    public void step(int by) {
        tune(cur + by, false);
    }

    @Override
    public void leave() {
        finish();
    }

    private boolean shapeApplies(Data.Channel c) {
        return c != null && !c.radio && !c.hd;
    }

    @Override
    public String shapeText() {
        Data.Channel c = cur >= 0 ? data.channels.get(cur) : null;
        if (!shapeApplies(c))
            return "Full screen";
        return "43".equals(prefs.getString("shape-" + c.number, "")) ? "4:3 with bars (your choice)" : "Full screen";
    }

    /** The shape of the picture on this channel. Broadcast SD is either wide or 4:3, and a 4:3 programme
     *  shown full width is stretched. Remembered for each channel. */
    @Override
    public void toggleShape() {
        Data.Channel c = cur >= 0 ? data.channels.get(cur) : null;
        if (!shapeApplies(c))
            return;
        boolean now43 = "43".equals(prefs.getString("shape-" + c.number, ""));
        prefs.edit().putString("shape-" + c.number, now43 ? "" : "43").apply();
        applyShape(c);
    }

    private void applyShape(Data.Channel c) {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) surface.getLayoutParams();
        int h = ((ViewGroup) surface.getParent()).getHeight();
        boolean narrow = shapeApplies(c) && "43".equals(prefs.getString("shape-" + c.number, "")) && h > 0;
        int want = narrow ? h * 4 / 3 : ViewGroup.LayoutParams.MATCH_PARENT;
        if (lp.width != want) {
            lp.width = want;
            surface.setLayoutParams(lp);
        }
    }

    @Override
    public String trackText() {
        int n = soundTracks.size(), on = 0;
        if (demo)
            return "1 of 2: en";
        if (n == 0)
            return "Not known yet";
        for (int i = 0; i < n; i++)
            if (soundTracks.get(i).isSelected())
                on = i;
        Format f = soundTracks.get(on).getTrackFormat(0);
        String lang = f.language == null ? "" : f.language, what = (f.roleFlags & C.ROLE_FLAG_DESCRIBES_VIDEO) != 0 ? ", audio description" : "";
        return n == 1 ? "The only one" + (lang.isEmpty() ? "" : " (" + lang + ")") : (on + 1) + " of " + n + (lang.isEmpty() ? "" : ": " + lang) + what;
    }

    @Override
    public void nextTrack() {
        int n = soundTracks.size(), on = 0;
        if (n < 2 || cur < 0)
            return;
        for (int i = 0; i < n; i++)
            if (soundTracks.get(i).isSelected())
                on = i;
        int next = (on + 1) % n;
        prefs.edit().putInt("sound-" + data.channels.get(cur).number, next).apply();
        selector.setParameters(selector.buildUponParameters().setOverrideForType(new TrackSelectionOverride(soundTracks.get(next).getMediaTrackGroup(), 0)));
    }

    @Override
    public String boxText() {
        String name = boxNames.get(data.box);
        int n = boxes.size(), at = boxes.indexOf(data.box);
        if (n < 2 || at < 0)
            return "found at " + data.box;
        return (at + 1) + " of " + n + ": " + (name == null ? data.box : name) + "  (OK for the next)";
    }

    /** With more than one HDHomeRun in the home: the next one, and its channels. It is remembered. */
    @Override
    public void nextBox() {
        int n = boxes.size();
        if (n < 2 || player == null)
            return;
        data.box = boxes.get((boxes.indexOf(data.box) + 1) % n);
        prefs.edit().putString("box", data.box).apply();
        Log.i(TAG, "HDHomeRun changed to " + data.box);
        main.removeCallbacks(playNow);
        main.removeCallbacks(nothingCame);
        player.stop();
        data.forgetGuide();
        data.channels.clear();
        cur = prev = -1;
        ui.setRadio(null);
        loadChannels(null);
    }

    @Override
    public String subtitlesText() {
        return subtitles ? "On" : "Off";
    }

    @Override
    public void toggleSubtitles() {
        subtitles = !subtitles;
        prefs.edit().putBoolean("subtitles", subtitles).apply();
        watchSubtitles();
    }

    /** Subtitles are read from the stream as it arrives, which is a second or two before its pictures
     *  are shown (the player keeps that much in hand). Each one carries the stream's time stamp, and so
     *  does the newest picture read: the subtitle is put on screen when the player reaches its moment,
     *  that is, after what is in hand has played, less however far the subtitle's time is behind the
     *  newest picture's. */
    private void watchSubtitles() {
        final int mine = ++playCount;
        ui.setSubtitle(null);
        if (!subtitles) {
            reception.teletext = null;
            return;
        }
        reception.teletext = new Teletext((pts, runs) -> {
            final long picture = reception.pictureTime;
            main.post(() -> {
                if (mine != playCount || player == null)
                    return;
                long inHand = player.getTotalBufferedDuration();
                long behind = pts >= 0 && picture >= 0 ? (picture - pts) / 90 : 0;
                long wait = Math.max(0, Math.min(10000, inHand - behind));
                Log.i(TAG, "subtitle: " + runs.size() + " runs" + (runs.isEmpty() ? " (clear)" : ", \"" + runs.get(0).text + "\"") + ", " + inHand + " ms in hand, "
                        + behind + " ms behind the newest picture, shown in " + wait + " ms");
                main.postDelayed(() -> {
                    if (mine == playCount && subtitles)
                        ui.setSubtitle(runs);
                }, wait);
            });
        });
    }

    // ---- the player ----

    private final Runnable playNow = this::play;

    private void play() {
        if (cur < 0 || player == null || demo)
            return;
        Data.Channel c = data.channels.get(cur);
        main.removeCallbacks(playNow);
        main.removeCallbacks(nothingCame);
        showing = false;
        gapCount = 0;
        lastPictureUs = -1;
        soundTracks.clear();
        watchSubtitles();
        ui.setRadio(c.radio ? c.number + "   " + c.name : null);
        applyShape(c);
        prefs.edit().putString("last-channel", c.number).apply();
        asked = SystemClock.elapsedRealtime();
        String url = testUrl != null ? testUrl : c.url;
        Log.i(TAG, "asking for channel " + c.number + " " + c.name + ": " + url);
        selector.setParameters(selector.buildUponParameters().clearOverridesOfType(C.TRACK_TYPE_AUDIO));
        DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory().setConnectTimeoutMs(4000).setReadTimeoutMs(8000);
        DefaultExtractorsFactory extractors = new DefaultExtractorsFactory()
                .setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES | DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS);
        player.setMediaSource(new ProgressiveMediaSource.Factory(reception.watching(http), extractors).createMediaSource(MediaItem.fromUri(url)));
        player.prepare();
        player.setPlayWhenReady(true);
        main.postDelayed(nothingCame, 10000);
    }

    /** ten seconds after asking, still nothing to show: said on screen, and tried again */
    private final Runnable nothingCame = () -> {
        if (!showing && cur >= 0)
            failed("No signal on channel " + data.channels.get(cur).number + "  " + data.channels.get(cur).name);
    };

    private void failed(String why) {
        failures++;
        Log.i(TAG, "channel not playing (" + failures + "): " + why);
        ui.setMessage(why);
        main.removeCallbacks(nothingCame);
        main.removeCallbacks(playNow);
        // it keeps trying for as long as the channel is selected: quickly at first, then every fifteen seconds
        main.postDelayed(playNow, failures < 3 ? 1500 : 15000);
    }

    private void nowShowing() {
        if (showing)
            return;
        showing = true;
        failures = 0;
        main.removeCallbacks(nothingCame);
        ui.setMessage("");
    }

    /** Called for each picture shown, with its time in the stream. After 24 of them on a channel the
     *  usual gap says what the broadcast is: 40 or 20 ms is 25 or 50 a second, 33 or 17 ms is 30 or 60. */
    private void pictureSpacing(long us) {
        long last = lastPictureUs;
        lastPictureUs = us;
        if (last < 0 || gapCount >= gaps.length)
            return;
        gaps[gapCount++] = us - last;
        if (gapCount < gaps.length)
            return;
        long[] sorted = gaps.clone();
        java.util.Arrays.sort(sorted);
        final long usual = sorted[sorted.length / 2];
        if (usual < 10000 || usual > 50000)
            return;                                 // not a steady run of pictures: nothing is concluded
        final double rate = 1e6 / usual;
        final float want = Math.abs(rate - 25) < 1 || Math.abs(rate - 50) < 2 ? 50f : 60f;
        main.post(() -> {
            if (player == null)
                return;
            Log.i(TAG, "pictures: usually " + usual / 1000.0 + " ms apart (" + String.format("%.2f", rate) + " a second), screen wanted at " + want);
            screenRate(want);
        });
    }

    private void build() {
        if (player != null)
            player.release();
        selector = new DefaultTrackSelector(this);
        selector.setParameters(selector.buildUponParameters().setTunnelingEnabled(tunnel));
        // a live stream: start as soon as a little is in hand, and keep little in hand
        DefaultLoadControl load = new DefaultLoadControl.Builder().setBufferDurationsMs(1000, 4000, 200, 400).build();
        DefaultRenderersFactory renderers = new DefaultRenderersFactory(this)
                .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF).setEnableDecoderFallback(true);
        player = new ExoPlayer.Builder(this, renderers).setTrackSelector(selector).setLoadControl(load).build();
        player.setVideoSurfaceView(surface);
        player.setVideoFrameMetadataListener((presentationTimeUs, releaseTimeNs, format, mediaFormat) -> {
            frames++;
            pictureSpacing(presentationTimeUs);
        });
        player.addListener(new Player.Listener() {
            @Override
            public void onTracksChanged(Tracks tracks) {
                boolean hasVideo = false;
                soundTracks.clear();
                for (Tracks.Group g : tracks.getGroups()) {
                    if (g.getType() == C.TRACK_TYPE_VIDEO)
                        hasVideo = true;
                    if (g.getType() == C.TRACK_TYPE_AUDIO)
                        soundTracks.add(g);
                }
                // a sound track chosen earlier for this channel, if the channel still has it
                int want = cur >= 0 ? prefs.getInt("sound-" + data.channels.get(cur).number, 0) : 0;
                if (want > 0 && want < soundTracks.size() && !soundTracks.get(want).isSelected())
                    selector.setParameters(selector.buildUponParameters().setOverrideForType(new TrackSelectionOverride(soundTracks.get(want).getMediaTrackGroup(), 0)));
                if (!hasVideo && !soundTracks.isEmpty())
                    nowShowing();                   // radio: there is no first picture to wait for
                ui.invalidate();
            }
        });
        player.addAnalyticsListener(new AnalyticsListener() {
            @Override
            public void onVideoDecoderInitialized(EventTime t, String name, long at, long took) {
                Log.i(TAG, "video decoder: " + name + " (ready in " + took + " ms, " + since() + " ms after the channel was asked for)");
            }

            @Override
            public void onAudioDecoderInitialized(EventTime t, String name, long at, long took) {
                Log.i(TAG, "sound decoder: " + name);
            }

            @Override
            public void onVideoInputFormatChanged(EventTime t, Format f, DecoderReuseEvaluation r) {
                Log.i(TAG, "video: " + f.sampleMimeType + " " + f.width + "x" + f.height + " at " + f.frameRate + ", codecs " + f.codecs);
            }

            @Override
            public void onAudioInputFormatChanged(EventTime t, Format f, DecoderReuseEvaluation r) {
                Log.i(TAG, "sound: " + f.sampleMimeType + " " + f.channelCount + " channels at " + f.sampleRate + ", language " + f.language);
            }

            @Override
            public void onVideoSizeChanged(EventTime t, VideoSize s) {
                if (s.width > 0)
                    Log.i(TAG, "picture size: " + s.width + "x" + s.height + ", pixel shape " + s.pixelWidthHeightRatio);
            }

            @Override
            public void onRenderedFirstFrame(EventTime t, Object output, long renderTimeMs) {
                Log.i(TAG, "first picture " + since() + " ms after the channel was asked for");
                nowShowing();
            }

            @Override
            public void onDroppedVideoFrames(EventTime t, int count, long elapsedMs) {
                dropped += count;
                Log.i(TAG, "pictures dropped: " + count + " in " + elapsedMs + " ms (" + dropped + " so far)");
            }

            @Override
            public void onAudioUnderrun(EventTime t, int bufferSize, long bufferSizeMs, long elapsedSinceLastFeedMs) {
                Log.i(TAG, "sound ran dry (" + elapsedSinceLastFeedMs + " ms since it was last fed)");
            }

            @Override
            public void onPlayerError(EventTime t, PlaybackException e) {
                String name = cur >= 0 ? data.channels.get(cur).number + "  " + data.channels.get(cur).name : "";
                String why = "No signal on channel " + name;
                Throwable c = e.getCause();
                if (c instanceof HttpDataSource.InvalidResponseCodeException) {
                    Map<String, List<String>> h = ((HttpDataSource.InvalidResponseCodeException) c).headerFields;
                    for (Map.Entry<String, List<String>> en : h.entrySet())
                        if ("X-HDHomeRun-Error".equalsIgnoreCase(en.getKey()) && !en.getValue().isEmpty()) {
                            String said = en.getValue().get(0);
                            why = said.contains("805") ? "All the HDHomeRun's tuners are in use" : said.contains("811") ? "Channel " + name + " is not broadcasting at the moment." : why;
                        }
                } else if (e.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED || e.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT)
                    why = "The HDHomeRun is not answering. Is it switched on and connected?";
                else if (showing)
                    why = "Lost the picture on this channel. Trying again...";
                Log.e(TAG, "player error: " + e.getErrorCodeName() + ": " + e.getMessage() + (c != null ? " / " + c : ""));
                failed(why);
            }

            @Override
            public void onPlaybackStateChanged(EventTime t, int state) {
                Log.i(TAG, "player state " + (state == 1 ? "idle" : state == 2 ? "buffering" : state == 3 ? "playing" : "ended") + " at " + since() + " ms");
                if (state == Player.STATE_ENDED && cur >= 0)
                    failed("Lost the picture on this channel. Trying again...");   // a live stream does not end by itself
            }
        });
        Log.i(TAG, "player built, tunneled playback " + (tunnel ? "asked for" : "not asked for"));
        main.removeCallbacks(status);
        main.postDelayed(status, 5000);
    }

    private long since() {
        return SystemClock.elapsedRealtime() - asked;
    }

    private final Runnable status = new Runnable() {
        @Override
        public void run() {
            long now = SystemClock.elapsedRealtime();
            if (player != null && lastStatus > 0 && showing)
                Log.i(TAG, "status: " + String.format("%.2f", (frames - framesAtLast) * 1000.0 / (now - lastStatus)) + " pictures a second handed to the screen, "
                        + dropped + " dropped so far, " + (player.getBufferedPosition() - player.getCurrentPosition()) + " ms in hand, "
                        + reception.lastMinute() + " pieces of the broadcast lost in the last minute (" + reception.total() + " on this channel)");
            framesAtLast = frames;
            lastStatus = now;
            main.postDelayed(this, 5000);
        }
    };

    // ---- the remote's buttons ----

    private static int uiKey(int code) {
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_UP: return Ui.UP;
            case KeyEvent.KEYCODE_DPAD_DOWN: return Ui.DOWN;
            case KeyEvent.KEYCODE_DPAD_LEFT: return Ui.LEFT;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return Ui.RIGHT;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER: return Ui.OK;
            case KeyEvent.KEYCODE_BACK: return Ui.BACK;
            case KeyEvent.KEYCODE_CHANNEL_UP: return Ui.CH_UP;
            case KeyEvent.KEYCODE_CHANNEL_DOWN: return Ui.CH_DOWN;
            case KeyEvent.KEYCODE_PROG_BLUE:
            case KeyEvent.KEYCODE_INFO: return Ui.INFO;
            case KeyEvent.KEYCODE_PROG_GREEN: return Ui.FILTER;
            case KeyEvent.KEYCODE_MENU: return Ui.RIGHT;
            default:
                if (code >= KeyEvent.KEYCODE_0 && code <= KeyEvent.KEYCODE_9)
                    return Ui.DIGIT0 + code - KeyEvent.KEYCODE_0;
                return 0;
        }
    }

    private boolean okHeld, okOnRelease;

    /** OK has two meanings where holding it does something: there, a press only counts when the button is
     *  let go without having been held. Everywhere else, and for every other button, it acts as it goes down. */
    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int k = uiKey(e.getKeyCode());
        if (k == 0)
            return super.dispatchKeyEvent(e);       // volume, power and the rest are the TV's own
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        if (k == Ui.OK) {
            if (down && e.getRepeatCount() == 0) {
                okHeld = false;
                okOnRelease = ui.holdMatters();
                if (!okOnRelease)
                    send(Ui.OK, e);
            } else if (down && okOnRelease && !okHeld && ((e.getFlags() & KeyEvent.FLAG_LONG_PRESS) != 0 || e.getRepeatCount() >= 8)) {
                okHeld = true;
                send(Ui.HOLD_OK, e);
            } else if (!down && okOnRelease && !okHeld)
                send(Ui.OK, e);
            return true;
        }
        if (down)
            send(k, e);
        return true;
    }

    private void send(int k, KeyEvent e) {
        ui.keyAt = e.getEventTime();
        ui.key(k);
    }

    @Override
    protected void onStop() {
        super.onStop();
        main.removeCallbacksAndMessages(null);
        if (player != null) {
            player.release();                       // the tuner is given back when the app is left
            player = null;
        }
        finish();
    }
}
