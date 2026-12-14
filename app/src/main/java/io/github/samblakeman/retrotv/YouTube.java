package io.github.samblakeman.retrotv;

import org.schabi.newpipe.extractor.Image;
import org.schabi.newpipe.extractor.InfoItem;
import org.schabi.newpipe.extractor.ListExtractor;
import org.schabi.newpipe.extractor.MediaFormat;
import org.schabi.newpipe.extractor.NewPipe;
import org.schabi.newpipe.extractor.Page;
import org.schabi.newpipe.extractor.ServiceList;
import org.schabi.newpipe.extractor.downloader.Downloader;
import org.schabi.newpipe.extractor.downloader.Request;
import org.schabi.newpipe.extractor.downloader.Response;
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException;
import org.schabi.newpipe.extractor.linkhandler.SearchQueryHandler;
import org.schabi.newpipe.extractor.localization.ContentCountry;
import org.schabi.newpipe.extractor.localization.Localization;
import org.schabi.newpipe.extractor.search.SearchInfo;
import org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeSearchQueryHandlerFactory;
import org.schabi.newpipe.extractor.stream.AudioStream;
import org.schabi.newpipe.extractor.stream.AudioTrackType;
import org.schabi.newpipe.extractor.stream.DeliveryMethod;
import org.schabi.newpipe.extractor.stream.Description;
import org.schabi.newpipe.extractor.stream.Stream;
import org.schabi.newpipe.extractor.stream.StreamInfo;
import org.schabi.newpipe.extractor.stream.StreamInfoItem;
import org.schabi.newpipe.extractor.stream.StreamType;
import org.schabi.newpipe.extractor.stream.SubtitlesStream;
import org.schabi.newpipe.extractor.stream.VideoStream;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/** YouTube search and stream resolution backed by NewPipeExtractor. Call from a background thread. */
final class YouTube {
    static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0";
    private static final int MAX_VIDEO_HEIGHT = 1080;
    private static final Pattern VID_ID = Pattern.compile("(?:[?&]v=|/shorts/|/live/|/embed/|youtu\\.be/)([A-Za-z0-9_-]{11})");

    private static volatile boolean initialized;

    private YouTube() { }

    static void ensureInit() {
        if (initialized) return;
        synchronized (YouTube.class) {
            if (initialized) return;
            Locale loc = Locale.getDefault();
            String lang = loc.getLanguage().isEmpty() ? "en" : loc.getLanguage();
            String country = loc.getCountry().isEmpty() ? "GB" : loc.getCountry();
            NewPipe.init(new HttpDownloader(), new Localization(lang, country), new ContentCountry(country));
            initialized = true;
        }
    }

    // ---------------------------------------------------------------- models

    static final class Video {
        final String id, url, title, uploader, thumb, dateText;
        final long durationSec, views;
        final boolean live;

        Video(String id, String url, String title, String uploader, String thumb,
              long durationSec, long views, String dateText, boolean live) {
            this.id = id;
            this.url = url;
            this.title = title;
            this.uploader = uploader;
            this.thumb = thumb;
            this.durationSec = durationSec;
            this.views = views;
            this.dateText = dateText;
            this.live = live;
        }

        String durationLabel() {
            if (live) return "LIVE";
            return durationSec > 0 ? Vod.clock(durationSec * 1000L) : "";
        }

        String viewsLabel() {
            return formatViews(views);
        }

        Vod.Playable toPlayable() {
            return Vod.Playable.youtube(id, url, title, uploader, thumb, live);
        }
    }

    static final class SearchResult {
        final String query;
        final List<Video> videos;
        final Page nextPage;

        SearchResult(String query, List<Video> videos, Page nextPage) {
            this.query = query;
            this.videos = videos;
            this.nextPage = nextPage;
        }
    }

    static final class Subtitle {
        final String url, mime, lang, label;
        final boolean auto;

        Subtitle(String url, String mime, String lang, String label, boolean auto) {
            this.url = url;
            this.mime = mime;
            this.lang = lang;
            this.label = label;
            this.auto = auto;
        }
    }

    static final class Resolved {
        final String id, url, title, uploader, description, thumb, uploadDate;
        final long durationSec, views;
        final boolean live;
        final String videoUrl, audioUrl, hlsUrl, dashUrl, quality;
        final List<Subtitle> subtitles;
        final List<Video> related;

        Resolved(String id, String url, String title, String uploader, String description, String thumb,
                 String uploadDate, long durationSec, long views, boolean live,
                 String videoUrl, String audioUrl, String hlsUrl, String dashUrl, String quality,
                 List<Subtitle> subtitles, List<Video> related) {
            this.id = id;
            this.url = url;
            this.title = title;
            this.uploader = uploader;
            this.description = description;
            this.thumb = thumb;
            this.uploadDate = uploadDate;
            this.durationSec = durationSec;
            this.views = views;
            this.live = live;
            this.videoUrl = videoUrl;
            this.audioUrl = audioUrl;
            this.hlsUrl = hlsUrl;
            this.dashUrl = dashUrl;
            this.quality = quality;
            this.subtitles = subtitles;
            this.related = related;
        }
    }

    // ---------------------------------------------------------------- search

    static SearchResult search(String query) throws Exception {
        ensureInit();
        SearchQueryHandler qh = queryHandler(query);
        SearchInfo info = SearchInfo.getInfo(ServiceList.YouTube, qh);
        return new SearchResult(query, toVideos(info.getRelatedItems()), info.hasNextPage() ? info.getNextPage() : null);
    }

    static SearchResult searchMore(String query, Page nextPage) throws Exception {
        ensureInit();
        SearchQueryHandler qh = queryHandler(query);
        ListExtractor.InfoItemsPage<InfoItem> page = SearchInfo.getMoreItems(ServiceList.YouTube, qh, nextPage);
        return new SearchResult(query, toVideos(page.getItems()), page.hasNextPage() ? page.getNextPage() : null);
    }

    private static SearchQueryHandler queryHandler(String query) throws Exception {
        return YoutubeSearchQueryHandlerFactory.getInstance().fromQuery(
                query.trim(),
                Collections.singletonList(YoutubeSearchQueryHandlerFactory.VIDEOS),
                ""
        );
    }

    private static List<Video> toVideos(List<InfoItem> items) {
        List<Video> out = new ArrayList<>();
        if (items == null) return out;
        for (InfoItem it : items) {
            if (!(it instanceof StreamInfoItem)) continue;
            StreamInfoItem s = (StreamInfoItem) it;
            String url = s.getUrl();
            String name = s.getName();
            if (url == null || url.isEmpty() || name == null || name.isEmpty()) continue;
            StreamType st = s.getStreamType();
            boolean live = st == StreamType.LIVE_STREAM || st == StreamType.AUDIO_LIVE_STREAM;
            out.add(new Video(
                    videoId(url),
                    url,
                    name.trim(),
                    nonNull(s.getUploaderName()).trim(),
                    bestThumb(s.getThumbnails()),
                    s.getDuration(),
                    s.getViewCount(),
                    nonNull(s.getTextualUploadDate()).trim(),
                    live
            ));
        }
        return out;
    }

    // ---------------------------------------------------------------- resolve

    static Resolved resolve(String url) throws Exception {
        ensureInit();
        StreamInfo info = StreamInfo.getInfo(ServiceList.YouTube, url);
        StreamType st = info.getStreamType();
        boolean live = st == StreamType.LIVE_STREAM || st == StreamType.AUDIO_LIVE_STREAM;

        String hls = emptyToNull(info.getHlsUrl());
        String dash = emptyToNull(info.getDashMpdUrl());
        String videoUrl = null;
        String audioUrl = null;
        String quality = "";

        if (live) {
            quality = "LIVE";
        } else {
            VideoStream vOnly = pickVideo(info.getVideoOnlyStreams());
            AudioStream aOnly = pickAudio(info.getAudioStreams());
            if (vOnly != null && aOnly != null) {
                videoUrl = vOnly.getContent();
                audioUrl = aOnly.getContent();
                quality = nonNull(vOnly.getResolution());
            } else {
                VideoStream muxed = pickVideo(info.getVideoStreams());
                if (muxed != null) {
                    videoUrl = muxed.getContent();
                    quality = nonNull(muxed.getResolution());
                } else if (hls != null) {
                    quality = "HLS";
                } else if (dash != null) {
                    quality = "DASH";
                }
            }
        }

        if (!live && videoUrl == null && hls == null && dash == null) {
            throw new IOException("No playable stream found for this video");
        }
        if (live && hls == null && dash == null) {
            throw new IOException("No live stream URL available");
        }

        String descText = "";
        Description d = info.getDescription();
        if (d != null && d.content() != null && !d.content().isEmpty()) {
            descText = stripHtml(d.content());
        }

        List<Subtitle> subs = collectSubtitles(info.getSubtitles());
        List<Video> related = toVideos(info.getRelatedItems());

        return new Resolved(
                videoId(info.getUrl() != null ? info.getUrl() : url),
                info.getUrl() != null ? info.getUrl() : url,
                nonNull(info.getName()).trim(),
                nonNull(info.getUploaderName()).trim(),
                descText,
                bestThumb(info.getThumbnails()),
                nonNull(info.getTextualUploadDate()).trim(),
                info.getDuration(),
                info.getViewCount(),
                live,
                videoUrl,
                audioUrl,
                hls,
                dash,
                quality,
                subs,
                related
        );
    }

    private static VideoStream pickVideo(List<VideoStream> list) {
        if (list == null || list.isEmpty()) return null;
        List<VideoStream> cands = new ArrayList<>();
        for (VideoStream v : list) {
            if (v != null && v.isUrl() && v.getDeliveryMethod() == DeliveryMethod.PROGRESSIVE_HTTP
                    && v.getContent() != null && !v.getContent().isEmpty()) {
                cands.add(v);
            }
        }
        if (cands.isEmpty()) return null;
        cands.sort(Comparator
                .comparingInt((VideoStream v) -> {
                    int h = heightOf(v);
                    // Prefer highest resolution <= 1080p; if all > 1080p, prefer lowest > 1080p
                    if (h <= 0) return -1;
                    return h <= MAX_VIDEO_HEIGHT ? h : (MAX_VIDEO_HEIGHT - h);
                })
                .thenComparingInt(YouTube::videoCodecRank)
                .thenComparingInt(VideoStream::getBitrate)
                .reversed());
        return cands.get(0);
    }

    private static int heightOf(VideoStream v) {
        int h = v.getHeight();
        if (h > 0) return h;
        String res = v.getResolution();
        if (res != null) {
            Matcher m = Pattern.compile("(\\d{3,4})p").matcher(res);
            if (m.find()) {
                try { return Integer.parseInt(m.group(1)); } catch (Exception ignored) { }
            }
        }
        return 0;
    }

    /** H.264 hardware-decodes smoothly on every Android device; VP9 next; AV1 last. */
    private static int videoCodecRank(VideoStream v) {
        String c = nonNull(v.getCodec()).toLowerCase(Locale.ROOT);
        if (c.startsWith("avc") || c.contains("h264")) return 3;
        if (c.startsWith("vp9") || c.startsWith("vp09")) return 2;
        if (c.startsWith("av01") || c.contains("av1")) return 0;
        MediaFormat f = v.getFormat();
        if (f == MediaFormat.MPEG_4) return 3;
        if (f == MediaFormat.WEBM) return 2;
        return 1;
    }

    private static AudioStream pickAudio(List<AudioStream> list) {
        if (list == null || list.isEmpty()) return null;
        List<AudioStream> cands = new ArrayList<>();
        for (AudioStream a : list) {
            if (a != null && a.isUrl() && a.getDeliveryMethod() == DeliveryMethod.PROGRESSIVE_HTTP
                    && a.getContent() != null && !a.getContent().isEmpty()) {
                cands.add(a);
            }
        }
        if (cands.isEmpty()) return null;
        cands.sort(Comparator
                .comparingInt(YouTube::audioTrackRank)
                .thenComparingInt(YouTube::audioCodecRank)
                .thenComparingInt(AudioStream::getAverageBitrate)
                .reversed());
        return cands.get(0);
    }

    private static int audioTrackRank(AudioStream a) {
        AudioTrackType t = a.getAudioTrackType();
        if (t == null || t == AudioTrackType.ORIGINAL) return 2;
        if (t == AudioTrackType.SECONDARY) return 1;
        return 0; // avoid DUBBED / DESCRIPTIVE if original is available
    }

    private static int audioCodecRank(AudioStream a) {
        MediaFormat f = a.getFormat();
        if (f == MediaFormat.M4A) return 2;
        if (f == MediaFormat.WEBMA_OPUS || f == MediaFormat.OPUS || f == MediaFormat.WEBMA) return 1;
        return 0;
    }

    private static List<Subtitle> collectSubtitles(List<SubtitlesStream> raw) {
        List<Subtitle> out = new ArrayList<>();
        if (raw == null || raw.isEmpty()) return out;
        List<SubtitlesStream> sorted = new ArrayList<>(raw);
        // Manual captions before auto-generated; prefer VTT/TTML
        sorted.sort((a, b) -> Boolean.compare(a.isAutoGenerated(), b.isAutoGenerated()));
        Map<String, Subtitle> seen = new LinkedHashMap<>();
        for (SubtitlesStream s : sorted) {
            if (s == null || !s.isUrl() || s.getContent() == null || s.getContent().isEmpty()) continue;
            String mime = subtitleMime(s.getFormat());
            if (mime == null) continue;
            String lang = nonNull(s.getLanguageTag());
            String key = lang.toLowerCase(Locale.ROOT) + ":" + s.isAutoGenerated();
            if (seen.containsKey(key)) continue;
            String label = nonNull(s.getDisplayLanguageName());
            if (label.isEmpty()) label = lang;
            if (s.isAutoGenerated() && !label.toLowerCase(Locale.ROOT).contains("auto")) {
                label = label + " (auto)";
            }
            seen.put(key, new Subtitle(s.getContent(), mime, lang, label, s.isAutoGenerated()));
            if (seen.size() >= 12) break;
        }
        out.addAll(seen.values());
        return out;
    }

    private static String subtitleMime(MediaFormat f) {
        if (f == null) return null;
        if (f == MediaFormat.VTT) return "text/vtt";
        if (f == MediaFormat.TTML) return "application/ttml+xml";
        if (f == MediaFormat.SRT) return "application/x-subrip";
        return null;
    }

    // ---------------------------------------------------------------- helpers

    static String videoId(String url) {
        if (url == null) return "";
        Matcher m = VID_ID.matcher(url);
        if (m.find()) return m.group(1);
        return Integer.toHexString(url.hashCode());
    }

    private static String bestThumb(List<Image> imgs) {
        if (imgs == null || imgs.isEmpty()) return "";
        Image best = null;
        for (Image im : imgs) {
            if (im == null || im.getUrl() == null || im.getUrl().isEmpty()) continue;
            if (best == null) { best = im; continue; }
            int bw = best.getWidth(), iw = im.getWidth();
            // Pick a crisp medium/high thumbnail (~480-720px wide) without pulling huge 1280px bitmaps unnecessarily
            if (iw > bw && iw <= 800) best = im;
            else if (bw <= 0 && iw > 0) best = im;
        }
        return best == null ? "" : best.getUrl();
    }

    static String formatViews(long v) {
        if (v < 0) return "";
        if (v >= 1_000_000_000L) return String.format(Locale.ROOT, "%.1fB views", v / 1_000_000_000.0);
        if (v >= 1_000_000L) return String.format(Locale.ROOT, "%.1fM views", v / 1_000_000.0);
        if (v >= 1_000L) return String.format(Locale.ROOT, "%.1fK views", v / 1_000.0);
        return v + " views";
    }

    private static String nonNull(String s) { return s == null ? "" : s; }
    private static String emptyToNull(String s) { return s == null || s.trim().isEmpty() ? null : s.trim(); }

    private static String stripHtml(String s) {
        if (s.indexOf('<') < 0 && s.indexOf('&') < 0) return s.trim();
        String out = s.replaceAll("(?i)<br\\s*/?>", "\n")
                .replaceAll("(?i)</p>\\s*<p[^>]*>", "\n\n")
                .replaceAll("<[^>]+>", "");
        out = out.replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'")
                .replace("&nbsp;", " ");
        return out.trim();
    }

    // ---------------------------------------------------------------- HTTP downloader

    private static final class HttpDownloader extends Downloader {
        @Override
        public Response execute(Request req) throws IOException, ReCaptchaException {
            String method = req.httpMethod();
            String url = req.url();
            Map<String, List<String>> headers = req.headers();
            byte[] body = req.dataToSend();

            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setRequestMethod(method);
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            c.setInstanceFollowRedirects(true);

            boolean hasUa = false;
            boolean hasLang = false;
            if (headers != null) {
                for (Map.Entry<String, List<String>> e : headers.entrySet()) {
                    String k = e.getKey();
                    if (k == null || e.getValue() == null) continue;
                    if (k.equalsIgnoreCase("User-Agent")) hasUa = true;
                    if (k.equalsIgnoreCase("Accept-Language")) hasLang = true;
                    for (String v : e.getValue()) {
                        if (v != null) c.addRequestProperty(k, v);
                    }
                }
            }
            if (!hasUa) c.setRequestProperty("User-Agent", UA);
            if (!hasLang) c.setRequestProperty("Accept-Language", "en-GB,en;q=0.9");

            try {
                if (body != null || "POST".equalsIgnoreCase(method) || "PUT".equalsIgnoreCase(method)) {
                    byte[] send = body != null ? body : new byte[0];
                    c.setDoOutput(true);
                    c.setFixedLengthStreamingMode(send.length);
                    try (OutputStream out = c.getOutputStream()) {
                        if (send.length > 0) out.write(send);
                    }
                }

                int code = c.getResponseCode();
                if (code == 429) {
                    throw new ReCaptchaException("reCaptcha Challenge requested", url);
                }
                String msg = c.getResponseMessage();
                String latestUrl = c.getURL() != null ? c.getURL().toString() : url;

                Map<String, List<String>> respHeaders = new LinkedHashMap<>();
                Map<String, List<String>> raw = c.getHeaderFields();
                if (raw != null) {
                    for (Map.Entry<String, List<String>> e : raw.entrySet()) {
                        if (e.getKey() != null && e.getValue() != null) {
                            respHeaders.put(e.getKey(), e.getValue());
                        }
                    }
                }

                String respBody = "";
                if (!"HEAD".equalsIgnoreCase(method)) {
                    InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
                    if (in != null) {
                        String enc = c.getContentEncoding();
                        if (enc != null && enc.toLowerCase(Locale.ROOT).contains("gzip")) {
                            in = new GZIPInputStream(in);
                        }
                        try (InputStream stream = in) {
                            ByteArrayOutputStream bo = new ByteArrayOutputStream();
                            byte[] buf = new byte[16384];
                            int n;
                            while ((n = stream.read(buf)) > 0) bo.write(buf, 0, n);
                            respBody = bo.toString(StandardCharsets.UTF_8.name());
                        }
                    }
                }

                return new Response(code, msg == null ? "" : msg, respHeaders, respBody, latestUrl);
            } finally {
                c.disconnect();
            }
        }
    }
}
