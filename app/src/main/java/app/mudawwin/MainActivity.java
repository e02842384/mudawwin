package app.mudawwin;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.provider.Settings;
import android.util.Base64;
import java.security.*;
import java.security.spec.X509EncodedKeySpec;
import java.text.SimpleDateFormat;
import java.util.*;
import androidx.media3.common.Effect;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.effect.*;
import androidx.media3.transformer.*;
import com.google.common.collect.ImmutableList;
import android.app.Activity;
import android.content.*;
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
  private volatile boolean cancel, busy;
  private static final class Cue { long s, e; Bitmap img; float x, y; }
  private final List<Cue> cues = Collections.synchronizedList(new ArrayList<>());
  private Transformer transformer;
  private static final String PUBKEY = "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAxWKqHFbsNmUppiU7lO0VanFhx/vZ9qmqLPbQ9vQGqk+hRLKIVcV048pPmTr6W8byQp5kTHmAP8btNxU44G4owacumMu+rVB2esYxeL1Jm6MvECDbtPdXbzqgwpTsOIiVD7AJ6fmxyaPE3B1QmOghZ30e4RsDJa2NsiwhxDdzdANPT5SxBNYpPKImdF8ja6cYgz0f1IQM4xr0NvBJ6C9vjP0A2fBJ4dBg3CyMvBqD1u9/IOlZxcP4oVWrHhaL3sFezfbfj8B5YjOFsCmkMMPCl4c+XFj70CB3MEv37BKJhC6tl8jkTrZCroH7CzaghmZmCLckB470Z+7vuz/GtePYfwIDAQAB";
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
    web.getSettings().setAllowFileAccess(true);
    web.getSettings().setAllowFileAccessFromFileURLs(true);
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
  private void done() { done(null); }
  private void done(String msg) {
    busy = false; js("onDone", msg == null ? null : JSONObject.quote(msg));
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

  @Override protected void onSaveInstanceState(Bundle b) { super.onSaveInstanceState(b); b.putString("sel", pendingLang); b.putString("text", pendingText); }
  @Override public void onBackPressed() { web.evaluateJavascript("back()", r -> { if (!"true".equals(r)) finish(); }); }
  @Override protected void onDestroy() { cancel = true; if (transformer != null) transformer.cancel(); engine.shutdown(); net.shutdownNow(); super.onDestroy(); }

  private File video() { return new File(getFilesDir(), "video.mp4"); }
  private File result() { return new File(getCacheDir(), "captioned.mp4"); }
  private static void copy(InputStream in, OutputStream out) throws IOException {
    byte[] b = new byte[65536]; int n; while ((n = in.read(b)) > 0) out.write(b, 0, n);
  }
  @Override protected void onActivityResult(int code, int res, Intent data) {
    if (res != RESULT_OK || data == null) return;
    Uri uri = data.getData();
    if (code == 1) {
      begin(); String sel = pendingLang;
      engine.execute(() -> {
        try (InputStream in = getContentResolver().openInputStream(uri); OutputStream out = new FileOutputStream(video())) { copy(in, out); }
        catch (Exception e) { error("تعذر فتح الفيديو، اتأكد من المساحة"); done(); return; }
        js("onVideo", JSONObject.quote(Uri.fromFile(video()) + "?" + System.currentTimeMillis()));
        transcribe(Uri.fromFile(video()), parse(sel));
      });
    } else if (code == 4) {
      begin();
      engine.execute(() -> {
        try (InputStream in = new FileInputStream(result()); OutputStream out = getContentResolver().openOutputStream(uri, "wt")) { copy(in, out); done("تم حفظ الفيديو ✓"); }
        catch (Exception e) { error("تعذر حفظ الفيديو"); done(); }
      });
    } else try (OutputStream o = getContentResolver().openOutputStream(uri, "wt")) {
      o.write(pendingText.getBytes(StandardCharsets.UTF_8));
      Toast.makeText(this, "تم الحفظ ✓", Toast.LENGTH_SHORT).show();
    } catch (Exception e) { error("تعذر الحفظ"); }
  }
  private JSONObject parse(String t) { try { return new JSONObject(t); } catch (Exception e) { return new JSONObject(); } }

  /* ---- subscription: codes signed by the owner's private key, checked offline ---- */
  private SharedPreferences prefs() { return getSharedPreferences("p", MODE_PRIVATE); }
  private String deviceId() { return String.valueOf(Settings.Secure.getString(getContentResolver(), Settings.Secure.ANDROID_ID)); }
  private int today() {
    int now = Integer.parseInt(new SimpleDateFormat("yyyyMMdd", Locale.US).format(new Date()));
    int seen = Math.max(now, prefs().getInt("seen", 0)); // turning the clock back doesn't help
    prefs().edit().putInt("seen", seen).apply(); return seen;
  }
  private int until(String code) {
    try {
      String[] p = code.split("\\.");
      byte[] body = Base64.decode(p[0], Base64.URL_SAFE);
      Signature v = Signature.getInstance("SHA256withRSA");
      v.initVerify(KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(Base64.decode(PUBKEY, Base64.DEFAULT))));
      v.update(body);
      String[] f = new String(body, StandardCharsets.UTF_8).split("\\|");
      if (!v.verify(Base64.decode(p[1], Base64.URL_SAFE)) || !f[0].equals(deviceId())) return 0;
      int d = Integer.parseInt(f[1]); return d >= today() ? d : 0;
    } catch (Exception e) { return 0; }
  }
  private boolean allowed() { return until(prefs().getString("code", "")) > 0 || prefs().getInt("used", 0) < 3; }

  private void export() {
    if (busy || !allowed() || !video().exists()) return;
    begin(); result().delete();
    Bitmap none = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
    List<Cue> list = new ArrayList<>(cues);
    BitmapOverlay overlay = new BitmapOverlay() {
      private Cue at(long us) { for (Cue c : list) if (us >= c.s && us < c.e) return c; return null; }
      @Override public Bitmap getBitmap(long us) { Cue c = at(us); return c == null ? none : c.img; }
      @Override public OverlaySettings getOverlaySettings(long us) {
        Cue c = at(us);
        return new OverlaySettings.Builder().setBackgroundFrameAnchor(c == null ? 0 : c.x, c == null ? 0 : c.y).build();
      }
    };
    EditedMediaItem item = new EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(video())))
        .setEffects(new Effects(ImmutableList.of(), ImmutableList.of((Effect) new OverlayEffect(ImmutableList.of((TextureOverlay) overlay))))).build();
    transformer = new Transformer.Builder(this).setVideoMimeType(MimeTypes.VIDEO_H264).addListener(new Transformer.Listener() {
      @Override public void onCompleted(Composition c, ExportResult r) {
        transformer = null; prefs().edit().putInt("used", prefs().getInt("used", 0) + 1).apply(); done("اختار مكان الحفظ");
        startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("video/mp4").putExtra(Intent.EXTRA_TITLE, "mudawwin-" + System.currentTimeMillis() + ".mp4"), 4);
      }
      @Override public void onError(Composition c, ExportResult r, ExportException e) { transformer = null; error("فشل التصدير: " + e.getErrorCodeName()); done(); }
    }).build();
    transformer.start(item, result().getPath());
    ProgressHolder h = new ProgressHolder();
    web.postDelayed(new Runnable() { public void run() {
      if (transformer == null) return;
      if (transformer.getProgress(h) == Transformer.PROGRESS_STATE_AVAILABLE) js("onExport", String.valueOf(h.progress));
      web.postDelayed(this, 500);
    } }, 500);
  }

  private class Bridge {
    @JavascriptInterface public void pick(String lang) { runOnUiThread(() -> {
      if (busy) return;
      pendingLang = lang;
      Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
          .putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"video/*"});
      startActivityForResult(i, 1);
    }); }
    @JavascriptInterface public void cancel() {
      cancel = true;
      runOnUiThread(() -> { if (transformer != null) { transformer.cancel(); transformer = null; done("اتلغى التصدير"); } });
    }
    @JavascriptInterface public String status() {
      int d = until(prefs().getString("code", ""));
      return "{\"id\":" + JSONObject.quote(deviceId()) + ",\"free\":" + Math.max(0, 3 - prefs().getInt("used", 0)) + ",\"until\":" + d + "}";
    }
    @JavascriptInterface public boolean activate(String code) {
      if (until(code) == 0) return false;
      prefs().edit().putString("code", code).apply(); return true;
    }
    @JavascriptInterface public boolean canExport() { return allowed(); }
    @JavascriptInterface public void clearCues() { cues.clear(); }
    @JavascriptInterface public void addCue(double start, double end, String png, double x, double y) {
      byte[] b = Base64.decode(png.substring(png.indexOf(',') + 1), Base64.DEFAULT);
      Cue c = new Cue(); c.s = (long) (start * 1e6); c.e = (long) (end * 1e6); c.x = (float) x; c.y = (float) y;
      c.img = BitmapFactory.decodeByteArray(b, 0, b.length); cues.add(c);
    }
    @JavascriptInterface public void exportVideo() { runOnUiThread(() -> export()); }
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
