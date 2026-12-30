package app.mudawwin;
import android.Manifest;
import android.app.Activity;
import android.content.*;
import android.content.pm.PackageManager;
import android.media.*;
import android.net.Uri;
import android.os.*;
import android.view.WindowManager;
import android.webkit.*;
import android.widget.Toast;
import java.io.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import org.json.JSONObject;

public class MainActivity extends Activity {
  private WebView web;
  private final ExecutorService engine = Executors.newSingleThreadExecutor();
  private long model; private String loaded = "";
  private volatile boolean recording, cancel, busy;
  private String pendingText, pendingLang;

  @Override protected void onCreate(Bundle b) {
    super.onCreate(b);
    web = new WebView(this);
    web.getSettings().setJavaScriptEnabled(true);
    web.addJavascriptInterface(new Bridge(), "Native");
    web.loadUrl("file:///android_asset/index.html");
    setContentView(web);
  }

  private void js(String fn, String arg) {
    runOnUiThread(() -> web.evaluateJavascript(fn + "(" + (arg == null ? "" : arg) + ")", null));
  }
  private void json(String fn, byte[] r) { if (r != null) js(fn, new String(r, StandardCharsets.UTF_8)); }
  private void error(String m) { js("onError", JSONObject.quote(m)); }
  private void done() {
    busy = false; js("onDone", null);
    runOnUiThread(() -> getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON));
  }
  private void begin() {
    busy = true; cancel = false; js("onBusy", null);
    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
  }

  private String asset(String name) throws IOException {
    File f = new File(getFilesDir(), name);
    if (f.exists()) return f.getPath();
    File tmp = new File(getFilesDir(), name + ".tmp");
    try (InputStream in = new java.util.zip.GZIPInputStream(getAssets().open(name + ".bin"));
         OutputStream out = new FileOutputStream(tmp)) {
      byte[] buf = new byte[65536]; int n;
      while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    }
    if (!tmp.renameTo(f)) throw new IOException("تعذر تجهيز النموذج");
    return f.getPath();
  }
  private void ensure(String lang) throws Exception {
    String pack = lang.startsWith("ar") ? "ar" : "en-ru-uk";
    if (pack.equals(loaded)) return;
    if (model != 0) Engine.free(model);
    loaded = "";
    model = Engine.load(asset(pack), asset("silero_vad"), asset("tinypar"));
    if (model == 0) throw new IOException("تعذر تحميل النموذج");
    loaded = pack;
  }

  /* Decode any audio/video track to 16 kHz mono and feed the recognizer. */
  private void transcribe(Uri uri, String lang) {
    MediaExtractor ex = new MediaExtractor(); MediaCodec codec = null; long file = 0;
    try {
      ensure(lang);
      ex.setDataSource(this, uri, null);
      MediaFormat fmt = null;
      for (int i = 0; i < ex.getTrackCount(); i++) {
        MediaFormat t = ex.getTrackFormat(i);
        if (t.getString(MediaFormat.KEY_MIME).startsWith("audio/")) { ex.selectTrack(i); fmt = t; break; }
      }
      if (fmt == null) throw new IOException("الملف مفيهوش صوت");
      long duration = fmt.containsKey(MediaFormat.KEY_DURATION) ? fmt.getLong(MediaFormat.KEY_DURATION) : 0;
      codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME));
      codec.configure(fmt, null, null, 0); codec.start();
      file = Engine.fileNew(model, lang);
      if (file == 0) throw new IOException("اللغة غير مدعومة");
      int rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE), ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
      boolean isFloat = false, inEnd = false, outEnd = false;
      float[] chunk = new float[16000]; int n = 0, lastPct = -1; long pushed = 0;
      double step = rate / 16000.0, pos = 0, sum = 0; int count = 0;
      MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
      while (!outEnd && !cancel) {
        if (!inEnd) {
          int i = codec.dequeueInputBuffer(5000);
          if (i >= 0) {
            int size = ex.readSampleData(codec.getInputBuffer(i), 0);
            if (size < 0) { codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inEnd = true; }
            else { codec.queueInputBuffer(i, 0, size, ex.getSampleTime(), 0); ex.advance(); }
          }
        }
        int o = codec.dequeueOutputBuffer(info, 5000);
        if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
          MediaFormat f = codec.getOutputFormat();
          rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE); ch = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
          isFloat = f.containsKey(MediaFormat.KEY_PCM_ENCODING) && f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT;
          step = rate / 16000.0;
        } else if (o >= 0) {
          ByteBuffer out = codec.getOutputBuffer(o).order(ByteOrder.nativeOrder());
          out.position(info.offset); out.limit(info.offset + info.size);
          int width = isFloat ? 4 : 2;
          while (out.remaining() >= width * ch) {
            float v = 0;
            for (int c = 0; c < ch; c++) v += isFloat ? out.getFloat() : out.getShort() / 32768f;
            sum += v / ch; count++; pos += 1;
            while (pos >= step) {
              float s = count > 0 ? (float) (sum / count) : v / ch;
              chunk[n++] = s; pos -= step;
              if (pos < step) { sum = 0; count = 0; }
              if (n == chunk.length) {
                Engine.filePush(file, chunk, n); pushed += n; n = 0; drain(file);
                int pct = duration > 0 ? (int) Math.min(99, pushed * 100_000_000L / 16000 / duration) : 0;
                if (pct != lastPct) js("onProgress", String.valueOf(lastPct = pct));
              }
            }
          }
          codec.releaseOutputBuffer(o, false);
          outEnd = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
        }
      }
      if (!cancel) { Engine.filePush(file, chunk, n); Engine.fileFinish(file); drain(file); js("onProgress", "100"); }
    } catch (Exception e) { error("فشل التحويل: " + e.getMessage()); }
    finally {
      if (file != 0) Engine.fileFree(file);
      if (codec != null) codec.release();
      ex.release(); done();
    }
  }
  private void drain(long file) { byte[] r; while ((r = Engine.fileNext(file)) != null) json("onWords", r); }

  private void live(String lang) {
    AudioRecord rec = null; long s = 0;
    try {
      ensure(lang);
      s = Engine.sessNew(model, lang);
      if (s == 0) throw new IOException("اللغة غير مدعومة");
      int min = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
      rec = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000, AudioFormat.CHANNEL_IN_MONO,
          AudioFormat.ENCODING_PCM_16BIT, Math.max(min, 16000 * 2 * 30)); // 30 s: nothing lost on slow phones
      rec.startRecording();
      js("onListening", null);
      short[] in = new short[3200]; float[] f = new float[3200];
      while (recording) {
        int n = rec.read(in, 0, in.length);
        if (n <= 0) throw new IOException("الميكروفون غير متاح");
        for (int i = 0; i < n; i++) f[i] = in[i] / 32768f;
        json("onEvents", Engine.sessPush(s, f, n));
      }
      json("onEvents", Engine.sessFinish(s));
    } catch (Exception e) { error(e.getMessage()); }
    finally {
      recording = false;
      if (rec != null) rec.release();
      if (s != 0) Engine.sessFree(s);
      done();
    }
  }
  private void startLive(String lang) { recording = true; begin(); engine.execute(() -> live(lang)); }

  @Override public void onRequestPermissionsResult(int code, String[] p, int[] r) {
    if (r.length > 0 && r[0] == PackageManager.PERMISSION_GRANTED) startLive(pendingLang);
    else error("لازم تسمح باستخدام الميكروفون");
  }
  @Override protected void onStop() { super.onStop(); recording = false; }
  @Override protected void onDestroy() { cancel = true; recording = false; engine.shutdown(); super.onDestroy(); }

  @Override protected void onActivityResult(int code, int result, Intent data) {
    if (result != RESULT_OK || data == null) return;
    Uri uri = data.getData();
    if (code == 1) { begin(); String lang = pendingLang; engine.execute(() -> transcribe(uri, lang)); }
    else try (OutputStream o = getContentResolver().openOutputStream(uri, "wt")) {
      o.write(pendingText.getBytes(StandardCharsets.UTF_8));
      Toast.makeText(this, "تم الحفظ ✓", Toast.LENGTH_SHORT).show();
    } catch (Exception e) { error("تعذر الحفظ"); }
  }

  private class Bridge {
    @JavascriptInterface public void pick(String lang) { runOnUiThread(() -> {
      if (busy) return;
      pendingLang = lang;
      Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
          .putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"audio/*", "video/*", "application/ogg"});
      startActivityForResult(i, 1);
    }); }
    @JavascriptInterface public void mic(String lang) { runOnUiThread(() -> {
      if (recording) { recording = false; return; }
      if (busy) return;
      pendingLang = lang;
      if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startLive(lang);
      else requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 3);
    }); }
    @JavascriptInterface public void cancel() { cancel = true; }
    @JavascriptInterface public void copy(String t) { runOnUiThread(() -> {
      getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("مدوّن", t));
      Toast.makeText(MainActivity.this, "تم النسخ ✓", Toast.LENGTH_SHORT).show();
    }); }
    @JavascriptInterface public void save(String name, String t) { runOnUiThread(() -> {
      pendingText = t;
      startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
          .setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE, name), 2);
    }); }
    @JavascriptInterface public void share(String t) { runOnUiThread(() ->
      startActivity(Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, t), "مشاركة"))); }
  }
}
