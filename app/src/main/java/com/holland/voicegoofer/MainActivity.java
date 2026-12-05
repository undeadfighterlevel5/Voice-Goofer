package com.holland.voicegoofer;

import android.Manifest;
import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import androidx.webkit.WebViewAssetLoader;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public class MainActivity extends Activity {
    private static final int REQ_PERMS = 1, REQ_PICK = 2;
    private static final int REC_RATE = 22050;
    private static final int MAX_SECONDS = 120;

    private WebView web;
    private File audioDir;

    private volatile boolean recording = false;
    private AudioRecord rec;
    private Thread recThread;
    private ByteArrayOutputStream recBytes;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        audioDir = new File(getCacheDir(), "audio");
        audioDir.mkdirs();

        web = new WebView(this);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);

        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .addPathHandler("/audio/", new WebViewAssetLoader.InternalStoragePathHandler(this, audioDir))
                .build();

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                return loader.shouldInterceptRequest(r.getUrl());
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(final PermissionRequest req) {
                runOnUiThread(() -> req.deny());
            }
        });

        web.addJavascriptInterface(new Bridge(), "AndroidAudio");
        web.addJavascriptInterface(new Saver(), "AndroidSaver");

        askPermissions();
        web.loadUrl("https://appassets.androidplatform.net/assets/index.html");
    }

    private void askPermissions() {
        if (Build.VERSION.SDK_INT < 29) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_PERMS);
        } else {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_PERMS);
        }
    }

    private boolean hasMic() {
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    /* ---------- WAV helpers ---------- */
    private String writeWav(byte[] pcm, int rate) throws Exception {
        File[] old = audioDir.listFiles();
        if (old != null) for (File f : old) f.delete();
        String name = "snd_" + System.currentTimeMillis() + ".wav";
        File f = new File(audioDir, name);
        try (FileOutputStream os = new FileOutputStream(f)) {
            os.write(wavHeader(pcm.length, rate));
            os.write(pcm);
        }
        return "https://appassets.androidplatform.net/audio/" + name;
    }

    private static byte[] wavHeader(int dataLen, int rate) {
        ByteBuffer h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        h.put(new byte[]{'R', 'I', 'F', 'F'}).putInt(36 + dataLen).put(new byte[]{'W', 'A', 'V', 'E'});
        h.put(new byte[]{'f', 'm', 't', ' '}).putInt(16).putShort((short) 1).putShort((short) 1);
        h.putInt(rate).putInt(rate * 2).putShort((short) 2).putShort((short) 16);
        h.put(new byte[]{'d', 'a', 't', 'a'}).putInt(dataLen);
        return h.array();
    }

    private void sendToJs(final String url) {
        runOnUiThread(() -> web.evaluateJavascript(
                "window.nativeAudioReady && window.nativeAudioReady(" + JSONObject.quote(url) + ")", null));
    }

    /* ---------- Decode any audio file to mono 16-bit WAV ---------- */
    private String decodeToWav(Uri uri) {
        MediaExtractor ex = new MediaExtractor();
        MediaCodec codec = null;
        try {
            ex.setDataSource(this, uri, null);
            int track = -1;
            MediaFormat fmt = null;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String m = f.getString(MediaFormat.KEY_MIME);
                if (m != null && m.startsWith("audio/")) { track = i; fmt = f; break; }
            }
            if (track < 0) return "";
            ex.selectTrack(track);
            int rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
            int ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);

            codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME));
            codec.configure(fmt, null, null, 0);
            codec.start();

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inDone = false, outDone = false;
            int idle = 0;
            while (!outDone) {
                if (!inDone) {
                    int ii = codec.dequeueInputBuffer(10000);
                    if (ii >= 0) {
                        ByteBuffer ib = codec.getInputBuffer(ii);
                        int n = ex.readSampleData(ib, 0);
                        if (n < 0) {
                            codec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inDone = true;
                        } else {
                            codec.queueInputBuffer(ii, 0, n, ex.getSampleTime(), 0);
                            ex.advance();
                        }
                    }
                }
                int oi = codec.dequeueOutputBuffer(info, 10000);
                if (oi >= 0) {
                    idle = 0;
                    ByteBuffer ob = codec.getOutputBuffer(oi);
                    if (ob != null && info.size > 0) {
                        ob.position(info.offset);
                        ob.limit(info.offset + info.size);
                        byte[] chunk = new byte[info.size];
                        ob.get(chunk);
                        mixToMono(chunk, ch, out);
                    }
                    codec.releaseOutputBuffer(oi, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outDone = true;
                    if (out.size() >= rate * 2 * MAX_SECONDS) outDone = true;
                } else if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = codec.getOutputFormat();
                    rate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                } else if (inDone && ++idle > 300) {
                    outDone = true; // safety: decoder stalled
                }
            }
            byte[] pcm = out.toByteArray();
            if (pcm.length < 200) return "";
            return writeWav(pcm, rate);
        } catch (Exception e) {
            return "";
        } finally {
            try { if (codec != null) { codec.stop(); codec.release(); } } catch (Exception ignored) {}
            try { ex.release(); } catch (Exception ignored) {}
        }
    }

    private static void mixToMono(byte[] chunk, int ch, ByteArrayOutputStream out) {
        if (ch <= 1) { out.write(chunk, 0, chunk.length - (chunk.length % 2)); return; }
        int frame = ch * 2;
        int frames = chunk.length / frame;
        byte[] mono = new byte[frames * 2];
        for (int f = 0; f < frames; f++) {
            int sum = 0;
            for (int c = 0; c < ch; c++) {
                int i = f * frame + c * 2;
                sum += (short) ((chunk[i] & 0xff) | (chunk[i + 1] << 8));
            }
            int v = sum / ch;
            mono[f * 2] = (byte) (v & 0xff);
            mono[f * 2 + 1] = (byte) ((v >> 8) & 0xff);
        }
        out.write(mono, 0, mono.length);
    }

    /* ---------- File picker (tries several ways, for stripped-down devices) ---------- */
    private void launchPicker() {
        Intent[] tries = new Intent[]{
                new Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("audio/*"),
                new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("audio/*"),
                new Intent(Intent.ACTION_PICK, MediaStore.Audio.Media.EXTERNAL_CONTENT_URI),
                new Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        };
        for (Intent i : tries) {
            try {
                startActivityForResult(i, REQ_PICK);
                return;
            } catch (Exception ignored) {}
        }
        sendToJs("nopicker");
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        if (code != REQ_PICK) return;
        if (result != RESULT_OK || data == null || data.getData() == null) { sendToJs("cancel"); return; }
        final Uri uri = data.getData();
        new Thread(() -> sendToJs(decodeToWav(uri))).start();
    }

    @Override
    public void onBackPressed() { finish(); }

    private void stopRec() {
        recording = false;
        try { if (recThread != null) recThread.join(2000); } catch (InterruptedException ignored) {}
        if (rec != null) {
            try { rec.stop(); } catch (Exception ignored) {}
            rec.release();
            rec = null;
        }
    }

    /* ---------- JS bridge ---------- */
    class Bridge {
        @JavascriptInterface
        public String startRecording() {
            if (!hasMic()) { runOnUiThread(MainActivity.this::askPermissions); return "noperm"; }
            try {
                int min = AudioRecord.getMinBufferSize(REC_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
                if (min <= 0) min = 4096;
                rec = new AudioRecord(MediaRecorder.AudioSource.MIC, REC_RATE,
                        AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(min, REC_RATE));
                if (rec.getState() != AudioRecord.STATE_INITIALIZED) { rec.release(); rec = null; return "error"; }
                final AudioRecord r = rec;
                final ByteArrayOutputStream out = new ByteArrayOutputStream();
                recBytes = out;
                recording = true;
                r.startRecording();
                recThread = new Thread(() -> {
                    byte[] buf = new byte[4096];
                    while (recording) {
                        int n = r.read(buf, 0, buf.length);
                        if (n > 0) out.write(buf, 0, n);
                        if (out.size() >= REC_RATE * 2 * MAX_SECONDS) recording = false;
                    }
                });
                recThread.start();
                return "ok";
            } catch (Exception e) {
                return "error";
            }
        }

        @JavascriptInterface
        public String stopRecording() {
            stopRec();
            try {
                byte[] pcm = recBytes == null ? new byte[0] : recBytes.toByteArray();
                recBytes = null;
                if (pcm.length < REC_RATE / 2) return ""; // under ~0.25s
                return writeWav(pcm, REC_RATE);
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public void pickFile() { runOnUiThread(MainActivity.this::launchPicker); }
    }

    class Saver {
        @JavascriptInterface
        public String save(String name, String b64) {
            try {
                byte[] bytes = Base64.decode(b64, Base64.DEFAULT);
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues v = new ContentValues();
                    v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                    v.put(MediaStore.MediaColumns.MIME_TYPE, "audio/wav");
                    v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/Voice Goofer");
                    Uri uri = getContentResolver().insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, v);
                    if (uri == null) return "error";
                    try (OutputStream os = getContentResolver().openOutputStream(uri)) { os.write(bytes); }
                } else {
                    File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "Voice Goofer");
                    dir.mkdirs();
                    File f = new File(dir, name);
                    try (FileOutputStream os = new FileOutputStream(f)) { os.write(bytes); }
                    MediaScannerConnection.scanFile(MainActivity.this, new String[]{f.getAbsolutePath()}, null, null);
                }
                return "ok";
            } catch (Exception e) {
                return "error";
            }
        }
    }
}
