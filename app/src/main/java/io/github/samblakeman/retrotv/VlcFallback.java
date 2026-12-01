package io.github.samblakeman.retrotv;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.view.Surface;

import org.videolan.libvlc.LibVLC;
import org.videolan.libvlc.Media;
import org.videolan.libvlc.MediaPlayer;
import org.videolan.libvlc.interfaces.IMedia;
import org.videolan.libvlc.interfaces.IVLCVout;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Lazy-loaded LibVLC playback engine used as an automatic fallback for legacy local video
 * containers & codecs (XviD/DivX AVI, OpenDML AVI, MPEG-2, WMV, etc.) that Android's built-in
 * MediaCodec / Media3 AviExtractor struggle with. Renders straight onto BezelRenderer's Surface.
 */
final class VlcFallback {
    interface Host {
        void onVlcVideoSize(int width, int height, float ar);
        void onVlcPlaying(boolean playing);
        void onVlcBuffering(boolean buffering);
        void onVlcEnded();
        void onVlcError(String message);
        void onVlcDiag(String line);
    }

    private static final List<String> VLC_EXTS = Arrays.asList(
            "avi", "divx", "wmv", "vob", "mpg", "mpeg", "flv", "ogv");

    private final Context ctx;
    private final Host host;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private LibVLC libVlc;
    private MediaPlayer mp;
    private ParcelFileDescriptor pfd;
    private Surface surface;
    private String pendingUri;
    private long pendingStartMs;
    private boolean active;
    private boolean wantPlay;
    private boolean ended;
    private boolean gotVideoSize;
    private int winW = 1280, winH = 720;
    private int playGen;

    VlcFallback(Context ctx, Host host) {
        this.ctx = ctx.getApplicationContext();
        this.host = host;
    }

    /** True for legacy containers where LibVLC is far more reliable than Media3 + MediaCodec. */
    static boolean preferFor(Vod.Playable p) {
        if (p == null || !p.isLocal()) return false;
        String ext = extensionOf(p.localKey);
        if (ext.isEmpty()) ext = extensionOf(p.localUri);
        return VLC_EXTS.contains(ext);
    }

    private static String extensionOf(String s) {
        if (s == null || s.isEmpty()) return "";
        int pipe = s.indexOf('|');
        if (pipe > 0) s = s.substring(0, pipe);
        int q = s.indexOf('?');
        if (q > 0) s = s.substring(0, q);
        int dot = s.lastIndexOf('.');
        if (dot < 0 || dot + 1 >= s.length()) return "";
        return s.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private void ensureInit() {
        if (libVlc != null && mp != null) return;
        ArrayList<String> args = new ArrayList<>();
        args.add("--no-video-title-show");
        args.add("--no-stats");
        args.add("--avcodec-fast");
        libVlc = new LibVLC(ctx, args);
        mp = new MediaPlayer(libVlc);
        mp.setEventListener(event -> {
            final int gen = playGen;
            switch (event.type) {
                case MediaPlayer.Event.Playing:
                    ui.post(() -> {
                        if (!active || gen != playGen) return;
                        wantPlay = true;
                        host.onVlcBuffering(false);
                        host.onVlcPlaying(true);
                        checkVideoTrackFallback();
                        host.onVlcDiag("vlc playing" + (gotVideoSize ? "" : " (waiting for vout)"));
                    });
                    break;
                case MediaPlayer.Event.Vout: {
                    final int count = event.getVoutCount();
                    ui.post(() -> {
                        if (!active || gen != playGen) return;
                        host.onVlcDiag("vlc vout=" + count);
                        if (count > 0) checkVideoTrackFallback();
                    });
                    break;
                }
                case MediaPlayer.Event.Paused:
                    ui.post(() -> {
                        if (!active || gen != playGen) return;
                        wantPlay = false;
                        host.onVlcPlaying(false);
                    });
                    break;
                case MediaPlayer.Event.Buffering: {
                    final boolean buf = event.getBuffering() < 99.5f;
                    ui.post(() -> {
                        if (!active || gen != playGen) return;
                        host.onVlcBuffering(buf);
                    });
                    break;
                }
                case MediaPlayer.Event.EndReached:
                    ui.post(() -> {
                        if (!active || gen != playGen || ended) return;
                        ended = true;
                        wantPlay = false;
                        host.onVlcEnded();
                    });
                    break;
                case MediaPlayer.Event.EncounteredError:
                    ui.post(() -> {
                        if (!active || gen != playGen) return;
                        wantPlay = false;
                        host.onVlcError("VLC_DECODING_FAILED");
                    });
                    break;
            }
        });
    }

    private final IVLCVout.OnNewVideoLayoutListener layoutListener = this::onNewVideoLayout;

    private void checkVideoTrackFallback() {
        if (gotVideoSize || mp == null) return;
        IMedia.VideoTrack vt = mp.getCurrentVideoTrack();
        if (vt != null && vt.width > 0 && vt.height > 0) {
            gotVideoSize = true;
            winW = vt.width;
            winH = vt.height;
            try { mp.getVLCVout().setWindowSize(winW, winH); } catch (Exception ignored) { }
            float sar = (vt.sarNum > 0 && vt.sarDen > 0) ? (vt.sarNum / (float) vt.sarDen) : 1f;
            float ar = (vt.width * sar) / vt.height;
            host.onVlcVideoSize(vt.width, vt.height, ar);
        }
    }

    private void onNewVideoLayout(IVLCVout vout, int width, int height,
                                  int visibleWidth, int visibleHeight, int sarNum, int sarDen) {
        final int vw = visibleWidth > 0 ? visibleWidth : width;
        final int vh = visibleHeight > 0 ? visibleHeight : height;
        if (vw <= 0 || vh <= 0) return;
        winW = vw;
        winH = vh;
        vout.setWindowSize(vw, vh);
        float sar = (sarNum > 0 && sarDen > 0) ? (sarNum / (float) sarDen) : 1f;
        final float ar = (vw * sar) / vh;
        final int gen = playGen;
        ui.post(() -> {
            if (!active || gen != playGen) return;
            gotVideoSize = true;
            host.onVlcVideoSize(vw, vh, ar);
        });
    }

    boolean isActive() { return active; }

    void attachSurface(Surface s) {
        surface = s;
        if (!active || s == null) return;
        if (pendingUri != null) {
            String u = pendingUri;
            long ms = pendingStartMs;
            pendingUri = null;
            startNow(u, ms, s);
            return;
        }
        if (mp == null) return;
        IVLCVout vout = mp.getVLCVout();
        if (vout.areViewsAttached()) vout.detachViews();
        vout.setVideoSurface(s, null);
        vout.attachViews(layoutListener);
        vout.setWindowSize(winW, winH);
    }

    void play(String uriStr, long startMs, Surface s) {
        stop();
        surface = s;
        active = true;
        wantPlay = true;
        ended = false;
        gotVideoSize = false;
        winW = 1280;
        winH = 720;
        playGen++;
        if (s == null) {
            pendingUri = uriStr;
            pendingStartMs = startMs;
            return;
        }
        startNow(uriStr, startMs, s);
    }

    private void startNow(String uriStr, long startMs, Surface s) {
        try {
            ensureInit();
            IVLCVout vout = mp.getVLCVout();
            if (vout.areViewsAttached()) vout.detachViews();
            vout.setVideoSurface(s, null);
            vout.attachViews(layoutListener);
            vout.setWindowSize(winW, winH);

            Media media;
            if (uriStr.startsWith("content://") || uriStr.startsWith("file://")) {
                pfd = ctx.getContentResolver().openFileDescriptor(Uri.parse(uriStr), "r");
                if (pfd == null) throw new IllegalStateException("Cannot open file descriptor");
                media = new Media(libVlc, pfd.getFileDescriptor());
            } else {
                media = new Media(libVlc, Uri.parse(uriStr));
            }
            media.setHWDecoderEnabled(false, false);
            if (startMs > 1000) {
                media.addOption(String.format(Locale.ROOT, ":start-time=%.2f", startMs / 1000.0));
            }
            mp.setMedia(media);
            media.release();
            mp.play();
            host.onVlcDiag("vlc start from " + Vod.clock(startMs));
        } catch (Exception e) {
            active = false;
            wantPlay = false;
            closePfd();
            host.onVlcDiag("vlc open error " + e.getClass().getSimpleName() + ": " + e.getMessage());
            host.onVlcError(e.getClass().getSimpleName());
        }
    }

    void stop() {
        active = false;
        wantPlay = false;
        pendingUri = null;
        playGen++;
        if (mp != null) {
            try { mp.stop(); } catch (Exception ignored) { }
            try {
                IVLCVout vout = mp.getVLCVout();
                if (vout.areViewsAttached()) vout.detachViews();
            } catch (Exception ignored) { }
            try { mp.setMedia(null); } catch (Exception ignored) { }
        }
        closePfd();
    }

    void release() {
        stop();
        if (mp != null) {
            try { mp.release(); } catch (Exception ignored) { }
            mp = null;
        }
        if (libVlc != null) {
            try { libVlc.release(); } catch (Exception ignored) { }
            libVlc = null;
        }
    }

    private void closePfd() {
        if (pfd != null) {
            try { pfd.close(); } catch (Exception ignored) { }
            pfd = null;
        }
    }

    boolean isPlaying() {
        return active && mp != null && mp.isPlaying();
    }

    boolean getPlayWhenReady() {
        return active && wantPlay;
    }

    void setPlayWhenReady(boolean play) {
        if (!active || mp == null) return;
        wantPlay = play;
        if (play) mp.play();
        else mp.pause();
    }

    long positionMs() {
        if (!active || mp == null) return 0;
        long t = mp.getTime();
        return Math.max(0, t);
    }

    long durationMs() {
        if (!active || mp == null) return 0;
        long d = mp.getLength();
        return Math.max(0, d);
    }

    void seekTo(long ms) {
        if (!active || mp == null) return;
        mp.setTime(Math.max(0, ms));
    }

    String cycleAudioTrack() {
        if (!active || mp == null) return "ONE AUDIO TRACK";
        MediaPlayer.TrackDescription[] all = mp.getAudioTracks();
        if (all == null) return "ONE AUDIO TRACK";
        List<MediaPlayer.TrackDescription> tracks = new ArrayList<>();
        for (MediaPlayer.TrackDescription t : all) if (t.id >= 0) tracks.add(t);
        if (tracks.size() < 2) return "ONE AUDIO TRACK";
        int curId = mp.getAudioTrack();
        int curIdx = 0;
        for (int i = 0; i < tracks.size(); i++) if (tracks.get(i).id == curId) curIdx = i;
        MediaPlayer.TrackDescription next = tracks.get((curIdx + 1) % tracks.size());
        mp.setAudioTrack(next.id);
        return "AUDIO: " + (next.name == null || next.name.isEmpty() ? "track " + next.id : next.name);
    }

    String cycleSubTrack() {
        if (!active || mp == null) return "NO SUBTITLES";
        MediaPlayer.TrackDescription[] all = mp.getSpuTracks();
        if (all == null) return "NO SUBTITLES";
        List<MediaPlayer.TrackDescription> tracks = new ArrayList<>();
        for (MediaPlayer.TrackDescription t : all) if (t.id >= 0) tracks.add(t);
        if (tracks.isEmpty()) return "NO SUBTITLES";
        int curId = mp.getSpuTrack();
        int curIdx = tracks.size(); // default = OFF slot
        for (int i = 0; i < tracks.size(); i++) if (tracks.get(i).id == curId) curIdx = i;
        int nx = (curIdx + 1) % (tracks.size() + 1);
        if (nx == tracks.size()) {
            mp.setSpuTrack(-1);
            return "SUBTITLES OFF";
        }
        MediaPlayer.TrackDescription next = tracks.get(nx);
        mp.setSpuTrack(next.id);
        return "SUBS: " + (next.name == null || next.name.isEmpty() ? "track " + next.id : next.name);
    }
}
