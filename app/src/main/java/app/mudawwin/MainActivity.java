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
  private long lid;
  private final ExecutorService net = Executors.newSingleThreadExecutor();
  private static final String BASE = "https://raw.githubusercontent.com/dkaraush/tinyasr/c2e03f26442ab2e4b9e14c3919a85eede2f86d84/models/";

  @Override protected void onCreate(Bundle b) {
    super.onCreate(b);
    for (String old : new String[]{"ar", "en-ru-uk"}) new File(getFilesDir(), old).delete();
    web = new WebView(this);
    web.getSettings().setJavaScriptEnabled(true);
    web.getSettings().setDomStorageEnabled(true);
    if (b != null) { pendingLang = b.getString("sel"); pendingText = b.getString("text"); }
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
  private File pack(String p) { return new File(getFilesDir(), p + ".tzf"); }
  private void ensure(String p) throws Exception {
    if (p.equals(loaded)) return;
    if (!pack(p).exists()) throw new IOException("حمّل موديل اللغة الأول");
    if (model != 0) Engine.free(model);
    loaded = "";
    model = Engine.load(pack(p).getPath(), asset("silero_vad"), asset("tinypar"));
    if (model == 0) { pack(p).delete(); throw new IOException("الموديل تالف، حمّله تاني"); }
    loaded = p;
  }
  /* sel: {"lang":"auto","cands":{"ar":"ar","en":"en-ru-uk"}} or {"lang":"ar-EG","pack":"ar"}.
     Returns the language to use and loads its model; null if auto has not heard speech yet. */
  private String resolve(JSONObject sel, float[] pcm, int n, boolean last) throws Exception {
    String lang = sel.getString("lang");
    if (!lang.equals("auto")) { ensure(sel.getString("pack")); return lang; }
    JSONObject cands = sel.getJSONObject("cands");
    java.util.List<String> codes = new java.util.ArrayList<>();
    cands.keys().forEachRemaining(codes::add);
    String found = codes.size() == 1 ? codes.get(0) : null;
    if (found == null) {
      if (lid == 0) lid = Engine.lidLoad(asset("tinylid"), asset("silero_vad"));
      found = Engine.detect(lid, pcm, n, String.join(",", codes));
      if (found == null) { if (!last) return null; found = codes.get(0); }
      js("onDetected", JSONObject.quote(found));
    }
    ensure(cands.getString(found));
    return found;
  }

  private void download(String p) {
    File tmp = new File(getCacheDir(), p + ".gz"), part = new File(getFilesDir(), p + ".part");
    String q = JSONObject.quote(p);
    try {
      java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(BASE + p + ".tzf.gz").openConnection();
      c.setConnectTimeout(20000); c.setReadTimeout(30000);
      if (c.getResponseCode() != 200) throw new IOException("HTTP " + c.getResponseCode());
      long total = c.getContentLength(), got = 0; int last = -1; byte[] b = new byte[65536]; int n;
      try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(tmp)) {
        while ((n = in.read(b)) > 0) {
          out.write(b, 0, n); got += n;
          int pct = total > 0 ? (int) (got * 100 / total) : 0;
          if (pct != last) js("onDownload", q + "," + (last = pct));
        }
      }
      try (InputStream in = new java.util.zip.GZIPInputStream(new FileInputStream(tmp));
           OutputStream out = new FileOutputStream(part)) {
        while ((n = in.read(b)) > 0) out.write(b, 0, n);
      }
      if (!part.renameTo(pack(p))) throw new IOException("rename");
    } catch (Exception e) { error("فشل التحميل، اتأكد من النت والمساحة"); }
    finally { tmp.delete(); part.delete(); js("onDownloaded", q); }
  }

  /* Decode any audio/video track to 16 kHz mono and feed the recognizer. */
  private void transcribe(Uri uri, JSONObject sel) {
    MediaExtractor ex = new MediaExtractor(); MediaCodec codec = null; long file = 0;
    try {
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
      int rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE), ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
      boolean isFloat = false, inEnd = false, outEnd = false;
      float[] chunk = new float[sel.getString("lang").equals("auto") ? 960000 : 16000]; int n = 0, lastPct = -1; long pushed = 0;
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
                if (file == 0) file = Engine.fileNew(model, resolve(sel, chunk, n, true));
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
      if (!cancel) { if (file == 0) file = Engine.fileNew(model, resolve(sel, chunk, n, true)); Engine.filePush(file, chunk, n); Engine.fileFinish(file); drain(file); js("onProgress", "100"); }
    } catch (Exception e) { error("فشل التحويل: " + e.getMessage()); }
    finally {
      if (file != 0) Engine.fileFree(file);
      if (codec != null) codec.release();
      ex.release(); done();
    }
  }
  private void drain(long file) { byte[] r; while ((r = Engine.fileNext(file)) != null) json("onWords", r); }

  private void live(JSONObject sel) {
    AudioRecord rec = null; long s = 0;
    try {
      boolean auto = sel.getString("lang").equals("auto");
      if (!auto) s = Engine.sessNew(model(sel), sel.getString("lang"));
      int min = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
      rec = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000, AudioFormat.CHANNEL_IN_MONO,
          AudioFormat.ENCODING_PCM_16BIT, Math.max(min, 16000 * 2 * 30)); // 30 s: nothing lost on slow phones
      rec.startRecording();
      js("onListening", null);
      short[] in = new short[3200]; float[] f = new float[3200], head = new float[480000];
      int held = 0, next = 48000; // auto: try to detect every 3 s of audio
      while (recording) {
        int n = rec.read(in, 0, in.length);
        if (n <= 0) throw new IOException("الميكروفون غير متاح");
        for (int i = 0; i < n; i++) f[i] = in[i] / 32768f;
        if (s != 0) { json("onEvents", Engine.sessPush(s, f, n)); continue; }
        int take = Math.min(n, head.length - held);
        System.arraycopy(f, 0, head, held, take); held += take;
        if (held >= next) {
          next += 48000;
          String lang = resolve(sel, head, held, held >= head.length);
          if (lang != null) { s = Engine.sessNew(model, lang); json("onEvents", Engine.sessPush(s, head, held)); }
        }
      }
      if (s == 0 && held > 0) { s = Engine.sessNew(model, resolve(sel, head, held, true)); json("onEvents", Engine.sessPush(s, head, held)); }
      if (s != 0) json("onEvents", Engine.sessFinish(s));
    } catch (Exception e) { error(e.getMessage()); }
    finally {
      recording = false;
      if (rec != null) rec.release();
      if (s != 0) Engine.sessFree(s);
      done();
    }
  }
  private long model(JSONObject sel) throws Exception { ensure(sel.getString("pack")); return model; }
  private void startLive(String sel) { recording = true; begin(); engine.execute(() -> live(parse(sel))); }
  private JSONObject parse(String s) { try { return new JSONObject(s); } catch (Exception e) { return new JSONObject(); } }

  @Override public void onRequestPermissionsResult(int code, String[] p, int[] r) {
    if (r.length > 0 && r[0] == PackageManager.PERMISSION_GRANTED) startLive(pendingLang);
    else error("لازم تسمح باستخدام الميكروفون");
  }
  @Override protected void onSaveInstanceState(Bundle b) { super.onSaveInstanceState(b); b.putString("sel", pendingLang); b.putString("text", pendingText); }
  @Override public void onBackPressed() { web.evaluateJavascript("back()", r -> { if (!"true".equals(r)) finish(); }); }
  @Override protected void onStop() { super.onStop(); recording = false; }
  @Override protected void onDestroy() { cancel = true; recording = false; engine.shutdown(); net.shutdownNow(); super.onDestroy(); }

  @Override protected void onActivityResult(int code, int result, Intent data) {
    if (result != RESULT_OK || data == null) return;
    Uri uri = data.getData();
    if (code == 1) { begin(); String lang = pendingLang; engine.execute(() -> transcribe(uri, parse(lang))); }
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
    @JavascriptInterface public String installed() {
      StringBuilder b = new StringBuilder();
      String[] all = getFilesDir().list();
      if (all != null) for (String f : all) if (f.endsWith(".tzf")) b.append(f, 0, f.length() - 4).append(',');
      return b.toString();
    }
    @JavascriptInterface public void download(String p) { net.execute(() -> MainActivity.this.download(p)); }
    @JavascriptInterface public void remove(String p) { engine.execute(() -> {
      pack(p).delete(); if (p.equals(loaded)) loaded = ""; js("onDownloaded", JSONObject.quote(p));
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
