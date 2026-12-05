package com.local.camoverlay;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ImageView;
import android.widget.VideoView;

import java.io.IOException;

/**
 * One camera cell that renders its stream the best way for the given URL, so the PiP and the
 * full-screen overlays behave identically without duplicating the dispatch logic:
 *
 *   - WebView             -> go2rtc WebRTC / MSE player page (real-time, low latency)
 *   - VideoView           -> native HLS (.m3u8) or RTSP
 *   - ImageView+CamStream -> polled JPEG / MJPEG frames (the legacy default)
 *
 * Call {@link #create} to build the cell, add {@link #view} to your layout, then drive it with
 * {@link #start()} / {@link #stop()} / {@link #destroy()} from the host's lifecycle. The host
 * window must be hardware-accelerated (FLAG_HARDWARE_ACCELERATED) or the WebView path renders
 * a black surface.
 */
public class StreamCell {

    public final View view;
    private CamStream cam;
    private VideoView video;
    private UnfocusedVideo unfocusedVideo;
    private WebView web;

    private StreamCell(View view) { this.view = view; }

    /** Build the right view for {@code url}. {@code sizeHintPx} is the JPEG decode target width. */
    public static StreamCell create(Context ctx, String url, int sizeHintPx) {
        if (isWebPlayer(url)) {
            WebView wv = new WebView(ctx);
            wv.setBackgroundColor(Color.BLACK);
            WebSettings s = wv.getSettings();
            s.setJavaScriptEnabled(true);
            s.setDomStorageEnabled(true);
            s.setMediaPlaybackRequiresUserGesture(false);   // autoplay the camera
            s.setLoadWithOverviewMode(true);
            s.setUseWideViewPort(true);
            // Make the go2rtc <video> fill the cell edge-to-edge (no letterbox), matching
            // the MJPEG CENTER_CROP behaviour.
            wv.setWebViewClient(new WebViewClient() {
                @Override public void onPageFinished(WebView v, String u) {
                    v.evaluateJavascript(
                            "(function(){var c='html,body{margin:0;padding:0;background:#000;"
                          + "height:100%;overflow:hidden}video{width:100%!important;height:100%"
                          + "!important;object-fit:cover!important}';var st=document.createElement"
                          + "('style');st.appendChild(document.createTextNode(c));"
                          + "document.head.appendChild(st);})();", null);
                }
            });
            wv.loadUrl(url);
            StreamCell c = new StreamCell(wv);
            c.web = wv;
            return c;
        }
        if (isNativeVideo(url)) {
            return createNativeVideo(ctx, url, true, null);
        }
        // default: polled JPEG / MJPEG decoded into an ImageView (fills the cell, no letterbox)
        ImageView iv = new ImageView(ctx);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        iv.setBackgroundColor(Color.BLACK);
        if (url == null || url.isEmpty()) return new StreamCell(iv);
        final ImageView target = iv;
        StreamCell c = new StreamCell(iv);
        c.cam = new CamStream(url, sizeHintPx, new CamStream.FrameListener() {
            public void onFrame(Bitmap bmp) { target.setImageBitmap(bmp); }
        });
        return c;
    }

    interface VideoEvents {
        void firstFrame();
        void mediaError();
    }

    /** Dedicated native entry point for validated notice HLS and legacy native streams. */
    static StreamCell createNativeVideo(Context ctx, String url, boolean loop, VideoEvents events) {
        if (events != null && Build.VERSION.SDK_INT < 26) {
            UnfocusedVideo view = new UnfocusedVideo(ctx, url, events);
            StreamCell cell = new StreamCell(view);
            cell.unfocusedVideo = view;
            return cell;
        }
        VideoView view = new VideoView(ctx);
        StreamCell cell = new StreamCell(view);
        cell.video = view;
        view.setOnPreparedListener(mp -> {
            if (cell.video != view) return;
            try { mp.setVideoScalingMode(MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT); }
            catch (RuntimeException unsupported) { }
            mp.setLooping(loop);
            mp.start();
        });
        if (events != null) {
            // setAudioFocusRequest was added in API 26. The older SDK path above owns
            // its MediaPlayer directly and likewise makes no audio focus requests.
            view.setAudioFocusRequest(AudioManager.AUDIOFOCUS_NONE);
            view.setOnInfoListener((mp, what, extra) -> {
                if (cell.video == view && what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                    events.firstFrame();
                }
                return false;
            });
            view.setOnErrorListener((mp, what, extra) -> {
                if (cell.video == view) events.mediaError();
                return true;
            });
        }
        view.setVideoURI(Uri.parse(url));
        return cell;
    }

    public void start() {
        if (cam != null) cam.start();
        if (unfocusedVideo != null) unfocusedVideo.start();
        if (video != null) { try { video.start(); } catch (Throwable ignored) {} }
        if (web != null) { try { web.onResume(); } catch (Throwable ignored) {} }
    }

    public void stop() {
        if (cam != null) cam.stop();
        if (unfocusedVideo != null) unfocusedVideo.pause();
        if (video != null) { try { video.pause(); } catch (Throwable ignored) {} }
        if (web != null) { try { web.onPause(); } catch (Throwable ignored) {} }
    }

    public void destroy() {
        if (cam != null) { cam.stop(); cam = null; }
        if (unfocusedVideo != null) {
            unfocusedVideo.stopPlayback();
            unfocusedVideo = null;
        }
        if (video != null) {
            VideoView old = video;
            video = null;
            try { old.stopPlayback(); } catch (RuntimeException ignored) { }
        }
        if (web != null) {
            try {
                web.stopLoading();
                web.loadUrl("about:blank");
                web.destroy();
            } catch (Throwable ignored) {}
            web = null;
        }
    }

    /** Native notice video on releases where VideoView requests audio focus unconditionally. */
    private static final class UnfocusedVideo extends SurfaceView implements SurfaceHolder.Callback {
        private final String url;
        private final VideoEvents events;
        private MediaPlayer player;
        private boolean playWhenReady;
        private boolean prepared;

        UnfocusedVideo(Context context, String url, VideoEvents events) {
            super(context);
            this.url = url;
            this.events = events;
            getHolder().addCallback(this);
        }

        @Override public void surfaceCreated(SurfaceHolder holder) {
            MediaPlayer media = new MediaPlayer();
            player = media;
            try {
                media.setOnPreparedListener(mp -> {
                    if (mp != player) return;
                    prepared = true;
                    if (playWhenReady) start();
                });
                media.setOnInfoListener((mp, what, extra) -> {
                    if (mp == player && what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                        events.firstFrame();
                    }
                    return false;
                });
                media.setOnErrorListener((mp, what, extra) -> {
                    if (mp == player) events.mediaError();
                    return true;
                });
                media.setAudioStreamType(AudioManager.STREAM_MUSIC);
                media.setDisplay(holder);
                media.setDataSource(getContext(), Uri.parse(url));
                media.prepareAsync();
            } catch (IOException | RuntimeException unavailable) {
                releasePlayer();
                events.mediaError();
            }
        }

        @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) { }
        @Override public void surfaceDestroyed(SurfaceHolder holder) { releasePlayer(); }

        void start() {
            playWhenReady = true;
            if (!prepared) return;
            try { player.start(); } catch (RuntimeException unavailable) { events.mediaError(); }
        }

        void pause() {
            playWhenReady = false;
            if (!prepared) return;
            try { player.pause(); } catch (RuntimeException unavailable) { events.mediaError(); }
        }

        void stopPlayback() {
            playWhenReady = false;
            getHolder().removeCallback(this);
            releasePlayer();
        }

        private void releasePlayer() {
            MediaPlayer old = player;
            player = null;
            prepared = false;
            if (old != null) old.release();
        }
    }

    /** go2rtc WebRTC / MSE player pages — rendered in a WebView. */
    public static boolean isWebPlayer(String url) {
        if (url == null) return false;
        String low = url.toLowerCase();
        return low.contains("/stream.html")
                || low.contains("/webrtc.html")
                || low.contains("mode=webrtc")
                || low.contains("webrtc");
    }

    /** Streams a native MediaPlayer can play directly — HLS or RTSP. */
    public static boolean isNativeVideo(String url) {
        if (url == null) return false;
        String low = url.toLowerCase();
        return low.startsWith("rtsp://")
                || low.endsWith(".m3u8")
                || low.contains("stream.m3u8");
    }
}
