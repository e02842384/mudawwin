package app.mudawwin;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Base64;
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
  private static final class Cue { long s, e; byte[] png; float x, y; } // PNG stays compressed until shown
  private volatile Bitmap mark; private volatile float markX, markY;
  private boolean en;
  private String T(String ar, String english) { return en ? english : ar; }
  private static final class Oops extends IOException { Oops(String m) { super(m); } }
  private final List<Cue> cues = Collections.synchronizedList(new ArrayList<>());
  private Transformer transformer;
  private String pendingText, pendingLang;
  private long lid;
  private final ExecutorService net = Executors.newSingleThreadExecutor();

  @Override protected void onCreate(Bundle b) {
    super.onCreate(b);
    for (String old : new String[]{"ar", "en-ru-uk"}) new File(getFilesDir(), old).delete();
    File[] old = new File(getFilesDir(), "voices").listFiles(); if (old != null) for (File f : old) f.delete();
    web = new WebView(this);
    web.getSettings().setJavaScriptEnabled(true);
    web.getSettings().setDomStorageEnabled(true);
    web.getSettings().setAllowFileAccess(true);
    web.getSettings().setAllowFileAccessFromFileURLs(true);
    if (b != null) { pendingLang = b.getString("sel"); pendingText = b.getString("text"); }
    web.addJavascriptInterface(new Bridge(), "Native");
    web.loadUrl("file:///android_asset/index.html");
    en = getPreferences(MODE_PRIVATE).getBoolean("en", false);
    android.widget.FrameLayout root = new android.widget.FrameLayout(this);
    root.addView(web);
    root.setOnApplyWindowInsetsListener((view, in) -> { // Android 15+ draws edge to edge
      view.setPadding(in.getSystemWindowInsetLeft(), in.getSystemWindowInsetTop(), in.getSystemWindowInsetRight(), in.getSystemWindowInsetBottom());
      return in.consumeSystemWindowInsets();
    });
    setContentView(root);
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
    if (!tmp.renameTo(f)) throw new Oops(T("تعذر تجهيز النموذج", "Could not prepare the model"));
    return f.getPath();
  }
  private File pack(String p) { return new File(getFilesDir(), p + ".tzf"); }
  private void ensure(String p) throws Exception {
    if (p.equals(loaded)) return;
    if (!pack(p).exists()) throw new Oops(T("حمّل موديل اللغة الأول", "Download the language model first"));
    if (model != 0) Engine.free(model);
    loaded = "";
    model = Engine.load(pack(p).getPath(), asset("silero_vad"), asset("tinypar"));
    if (model == 0) { pack(p).delete(); throw new Oops(T("الموديل تالف، حمّله تاني", "The model is damaged, download it again")); }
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

  private final java.util.Set<String> active = java.util.concurrent.ConcurrentHashMap.newKeySet();
  private final java.util.Map<String, String> stop = new java.util.concurrent.ConcurrentHashMap<>();
  private File partial(String p) { return new File(getFilesDir(), p + ".gz.part"); }

  /* Ten independent sources. A file is accepted only if its decompressed SHA-256 equals the original,
     so a changed or hostile mirror is rejected and the next one is tried. */
  static String[] MIRRORS = {
    "https://raw.githubusercontent.com/e02842384/mudawwin-models/main/models/",
    "https://raw.githubusercontent.com/dkaraush/tinyasr/c2e03f26442ab2e4b9e14c3919a85eede2f86d84/models/",
    "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/",
    "https://huggingface.co/1038lab/TinyASR/resolve/main/models/",
    "https://huggingface.co/avanevis/tinyasr/resolve/main/models/",
    "https://huggingface.co/thoratsr7/TinyASR/resolve/main/models/",
    "https://huggingface.co/nokkela-ai/TinyASR/resolve/main/models/",
    "https://huggingface.co/gessobaran7000/TinyASR/resolve/main/models/",
    "https://raw.githubusercontent.com/jjkp1ltx/tinyasr/main/models/",
    "https://raw.githubusercontent.com/kapunakap/tinyasr/main/models/",
  };
  private File partial(String p, int m) { return new File(getFilesDir(), p + ".m" + m + ".gz.part"); }
  private void dropPartials(String p) { for (int m = 0; m < MIRRORS.length; m++) partial(p, m).delete(); }

  /* false: this source failed or was stopped */
  private boolean fetch(String p, int m, String sha) throws Exception {
    File tmp = partial(p, m), part = new File(getFilesDir(), p + ".part");
    String q = JSONObject.quote(p);
    long got = tmp.length();
    java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(MIRRORS[m] + p + ".tzf.gz").openConnection();
    c.setConnectTimeout(15000); c.setReadTimeout(30000);
    c.setRequestProperty("Accept-Encoding", "identity");
    if (got > 0) c.setRequestProperty("Range", "bytes=" + got + "-");
    int code = c.getResponseCode();
    if (code == 200) got = 0; else if (code != 206 && code != 416) throw new IOException("HTTP " + code);
    if (code != 416) {
      long total = got + c.getContentLength(); int last = -1, n; byte[] b = new byte[65536];
      try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(tmp, got > 0)) {
        while (!stop.containsKey(p) && (n = in.read(b)) > 0) {
          out.write(b, 0, n); got += n;
          if (got > 80_000_000L) throw new IOException("too large");
          int pct = total > 0 ? (int) (got * 100 / total) : 0;
          if (pct != last) js("onDownload", q + "," + (last = pct));
        }
      }
      if (stop.containsKey(p)) return false;
      if (got < total) throw new EOFException("cut");
    }
    java.security.MessageDigest d = java.security.MessageDigest.getInstance("SHA-256");
    try (InputStream in = new java.util.zip.GZIPInputStream(new FileInputStream(tmp));
         OutputStream out = new java.security.DigestOutputStream(new FileOutputStream(part), d)) { copy(in, out); }
    catch (IOException e) { tmp.delete(); throw e; }
    StringBuilder hex = new StringBuilder(); for (byte x : d.digest()) hex.append(String.format(java.util.Locale.US, "%02x", x));
    if (!hex.toString().equals(sha)) { tmp.delete(); throw new IOException("checksum mismatch"); }
    if (!part.renameTo(pack(p))) throw new IOException("rename");
    return true;
  }
  private void download(String p) {
    boolean ok = false; String q = JSONObject.quote(p);
    try {
      String sha = new JSONObject(asset_text("models.json")).getString(p);
      List<Integer> order = new ArrayList<>();
      for (int m = 0; m < MIRRORS.length; m++) if (partial(p, m).exists()) order.add(m); // resume first
      for (int m = 0; m < MIRRORS.length; m++) if (!order.contains(m)) order.add(m);
      int unreachable = 0;
      for (int m : order) {
        if (stop.containsKey(p)) break;
        try { if (ok = fetch(p, m, sha)) break; }
        catch (java.net.UnknownHostException | java.net.ConnectException e) { unreachable++; }
        catch (Exception e) { android.util.Log.w("MUDAWWIN", "source " + m + ": " + e); }
      }
      if (!ok && !stop.containsKey(p)) error(unreachable == order.size()
          ? T("مفيش اتصال بالإنترنت", "No internet connection")
          : T("الموديل غير متاح حالياً من أي مصدر، جرّب بعدين", "This model is not available from any source right now, try later"));
    } catch (Exception e) { error(T("فشل التحميل، اتأكد من المساحة", "Download failed, check free storage")); }
    finally {
      new File(getFilesDir(), p + ".part").delete(); active.remove(p);
      if (ok || "cancel".equals(stop.remove(p))) dropPartials(p);
      long kept = 0; for (int m = 0; m < MIRRORS.length; m++) kept += partial(p, m).length();
      if (!ok && kept > 0) js("onPaused", q + "," + (kept >> 20)); else js("onDownloaded", q);
    }
  }
  private String asset_text(String name) throws IOException {
    try (InputStream in = getAssets().open(name)) { ByteArrayOutputStream o = new ByteArrayOutputStream(); copy(in, o); return o.toString("UTF-8"); }
  }
  private Translate.Progress progress() {
    return new Translate.Progress() {
      public void at(int pct) { js("onTranslating", String.valueOf(pct)); }
      public boolean cancelled() { return cancel; }
    };
  }
  private void translate(String lines, String from, String to, boolean online) {
    if (busy) return;
    begin();
    engine.execute(() -> {
      try {
        org.json.JSONArray in = new org.json.JSONArray(lines);
        org.json.JSONArray out = online ? Translate.online(in, from, to, progress()) : Translate.offline(in, from, to, progress());
        if (cancel) { done("stopped"); return; }
        js("onTranslated", out.toString()); done("translated");
      } catch (Throwable e) {
        android.util.Log.e("MUDAWWIN", "translate " + online, e);
        error("quota".equals(e.getMessage()) ? T("خلص الحد اليومي للترجمة أونلاين، استخدم الأوفلاين", "Daily online limit reached, use offline translation")
            : T("الترجمة فشلت، اتأكد من النت (الأوفلاين محتاجه أول مرة بس)", "Translation failed, check internet (offline needs it the first time only)"));
        done();
      }
    });
  }
  private void mt(String lang, int op) { // 0 list, 1 download, 2 delete
    net.execute(() -> {
      try { if (op == 1) Translate.getModel(lang); if (op == 2) Translate.deleteModel(lang); }
      catch (Throwable e) { android.util.Log.e("MUDAWWIN", "model " + lang, e); error(T("تعذر تحميل موديل الترجمة", "Could not get the translation model")); }
      try { js("onMt", Translate.models().toString()); } catch (Throwable e) { js("onMt", "[]"); }
    });
  }
  private File fontDir() { File d = new File(getFilesDir(), "fonts"); d.mkdirs(); return d; }

  /* A font the user picked: TrueType/OpenType only, up to 20 MB, kept privately on the phone. */
  private void importFont(Uri uri) {
    String name = "font";
    try (android.database.Cursor c = getContentResolver().query(uri, new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
      if (c != null && c.moveToFirst() && c.getString(0) != null) name = c.getString(0).replaceAll("\\.(?i)(ttf|otf)$", "").replaceAll("[^\\p{L}\\p{N} _-]", "");
    } catch (Exception ignored) { }
    File f = new File(fontDir(), "u" + System.currentTimeMillis() + "~" + name + ".ttf");
    try (InputStream in = getContentResolver().openInputStream(uri); OutputStream out = new FileOutputStream(f)) {
      byte[] b = new byte[65536]; int n; long size = 0;
      while ((n = in.read(b)) > 0) { if ((size += n) > 20_000_000L) throw new IOException("big"); out.write(b, 0, n); }
    } catch (Exception e) { f.delete(); error(T("تعذر إضافة الخط", "Could not add the font")); return; }
    try (DataInputStream in = new DataInputStream(new FileInputStream(f))) {
      int magic = in.readInt();
      if (magic != 0x00010000 && magic != 0x4F54544F && magic != 0x74727565) throw new IOException("type");
    } catch (Exception e) { f.delete(); error(T("ده مش ملف خط TTF أو OTF", "Not a TTF or OTF font file")); return; }
    js("onFonts", null);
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
      if (fmt == null) throw new Oops(T("الملف مفيهوش صوت", "This video has no audio"));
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
                if (file == 0) file = open(sel, chunk, n);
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
      if (!cancel) { if (file == 0) file = open(sel, chunk, n); Engine.filePush(file, chunk, n); Engine.fileFinish(file); drain(file); js("onProgress", "100"); }
    } catch (Throwable e) { android.util.Log.e("MUDAWWIN", "transcribe", e); error(friendly(e)); }
    finally {
      if (file != 0) Engine.fileFree(file);
      if (codec != null) codec.release();
      ex.release(); done();
    }
  }
  private String friendly(Throwable e) {
    if (e instanceof Oops) return e.getMessage();
    if (e instanceof OutOfMemoryError) return T("الذاكرة مش كفاية، اقفل التطبيقات التانية", "Not enough memory, close other apps");
    if (e instanceof IllegalStateException) return T("صيغة الصوت دي مش مدعومة على جهازك", "This audio format is not supported on your device");
    return T("مقدرناش نقرا صوت الفيديو ده", "Could not read this video's audio") + " (" + e.getClass().getSimpleName() + ")";
  }
  private long open(JSONObject sel, float[] pcm, int n) throws Exception {
    String lang = resolve(sel, pcm, n, true); // loads the model: must run before `model` is read
    return Engine.fileNew(model, lang);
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
    if (code == 5) { importFont(uri); return; }
    if (code == 6) code = 1; // recorded with the camera: same path as a picked video
    if (code == 3) {
      try (InputStream in = getContentResolver().openInputStream(uri)) {
        ByteArrayOutputStream o = new ByteArrayOutputStream(); byte[] b = new byte[8192]; int n;
        while ((n = in.read(b)) > 0 && o.size() < 2000000) o.write(b, 0, n);
        js("onSrt", JSONObject.quote(new String(o.toByteArray(), StandardCharsets.UTF_8)));
      } catch (Exception e) { error(T("تعذر فتح الملف", "Could not open the file")); }
      return;
    }
    if (code == 1) {
      begin(); String sel = pendingLang;
      engine.execute(() -> {
        try (InputStream in = getContentResolver().openInputStream(uri); OutputStream out = new FileOutputStream(video())) { copy(in, out); }
        catch (Exception e) { error(T("تعذر فتح الفيديو، اتأكد من المساحة", "Could not open the video. Check free storage")); done(); return; }
        js("onVideo", JSONObject.quote(Uri.fromFile(video()) + "?" + System.currentTimeMillis()));
        transcribe(Uri.fromFile(video()), parse(sel));
      });
    } else if (code == 4) {
      begin();
      engine.execute(() -> {
        try (InputStream in = new FileInputStream(result()); OutputStream out = getContentResolver().openOutputStream(uri, "wt")) { copy(in, out); done("saved"); }
        catch (Exception e) { error(T("تعذر حفظ الفيديو", "Could not save the video")); done(); }
      });
    } else try (OutputStream o = getContentResolver().openOutputStream(uri, "wt")) {
      o.write(pendingText.getBytes(StandardCharsets.UTF_8));
      Toast.makeText(this, T("تم الحفظ ✓", "Saved ✓"), Toast.LENGTH_SHORT).show();
    } catch (Exception e) { error(T("تعذر الحفظ", "Could not save")); }
  }
  private JSONObject parse(String t) { try { return new JSONObject(t); } catch (Exception e) { return new JSONObject(); } }

  private void export() {
    if (busy || !video().exists()) return;
    begin(); result().delete();
    Bitmap none = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
    List<Cue> list = new ArrayList<>(cues);
    BitmapOverlay overlay = new BitmapOverlay() {
      private Cue at(long us) { for (Cue c : list) if (us >= c.s && us < c.e) return c; return null; }
      private Cue shown; private Bitmap img;
      @Override public Bitmap getBitmap(long us) {
        Cue c = at(us);
        if (c == null) return none;
        if (c != shown) { shown = c; img = BitmapFactory.decodeByteArray(c.png, 0, c.png.length); }
        return img;
      }
      @Override public OverlaySettings getOverlaySettings(long us) {
        Cue c = at(us);
        return new OverlaySettings.Builder().setBackgroundFrameAnchor(c == null ? 0 : c.x, c == null ? 0 : c.y).build();
      }
    };
    List<TextureOverlay> layers = new ArrayList<>();
    layers.add(overlay);
    if (mark != null) layers.add(BitmapOverlay.createStaticBitmapOverlay(mark, new OverlaySettings.Builder().setBackgroundFrameAnchor(markX, markY).build()));
    EditedMediaItem item = new EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(video())))
        .setEffects(new Effects(ImmutableList.of(), ImmutableList.of((Effect) new OverlayEffect(ImmutableList.copyOf(layers))))).build();
    transformer = new Transformer.Builder(this).setVideoMimeType(MimeTypes.VIDEO_H264).addListener(new Transformer.Listener() {
      @Override public void onCompleted(Composition c, ExportResult r) {
        transformer = null; done("exported");
        startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("video/mp4").putExtra(Intent.EXTRA_TITLE, "mudawwin-" + System.currentTimeMillis() + ".mp4"), 4);
      }
      @Override public void onError(Composition c, ExportResult r, ExportException e) { transformer = null; error(T("فشل التصدير: ", "Export failed: ") + e.getErrorCodeName()); done(); }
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
      runOnUiThread(() -> { if (transformer != null) { transformer.cancel(); transformer = null; done("stopped"); } });
    }
    @JavascriptInterface public void clearCues() { cues.clear(); }
    @JavascriptInterface public void addCue(double start, double end, String png, double x, double y) {
      byte[] b = Base64.decode(png.substring(png.indexOf(',') + 1), Base64.DEFAULT);
      Cue c = new Cue(); c.s = (long) (start * 1e6); c.e = (long) (end * 1e6); c.x = (float) x; c.y = (float) y;
      c.png = b; cues.add(c);
    }
    @JavascriptInterface public void setMark(String png, double x, double y) {
      if (png.isEmpty()) { mark = null; return; }
      byte[] b = Base64.decode(png.substring(png.indexOf(',') + 1), Base64.DEFAULT);
      mark = BitmapFactory.decodeByteArray(b, 0, b.length); markX = (float) x; markY = (float) y;
    }
    @JavascriptInterface public void setUi(String lang) { en = lang.equals("en"); getPreferences(MODE_PRIVATE).edit().putBoolean("en", en).apply(); }
    @JavascriptInterface public void importSrt() { runOnUiThread(() -> startActivityForResult(
        new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), 3)); }
    @JavascriptInterface public void exportVideo() { runOnUiThread(() -> export()); }
    @JavascriptInterface public String installed() {
      StringBuilder b = new StringBuilder();
      String[] all = getFilesDir().list();
      if (all != null) for (String f : all) if (f.endsWith(".tzf")) b.append(f, 0, f.length() - 4).append(',');
      return b.toString();
    }
    @JavascriptInterface public void download(String p) {
      stop.remove(p);
      if (active.add(p)) net.execute(() -> MainActivity.this.download(p));
    }
    @JavascriptInterface public void pause(String p) { if (active.contains(p)) stop.put(p, "pause"); }
    @JavascriptInterface public void cancelDownload(String p) {
      if (active.contains(p)) stop.put(p, "cancel");
      else { dropPartials(p); js("onDownloaded", JSONObject.quote(p)); }
    }
    @JavascriptInterface public String partials() {
      StringBuilder b = new StringBuilder(); String[] all = getFilesDir().list();
      if (all != null) for (String f : all) if (f.endsWith(".gz.part") && f.indexOf(".m") > 0)
        b.append(f, 0, f.lastIndexOf(".m")).append(':').append(new File(getFilesDir(), f).length() >> 20).append(',');
      return b.toString();
    }
    @JavascriptInterface public void trOffline(String lines, String from, String to) { runOnUiThread(() -> translate(lines, from, to, false)); }
    @JavascriptInterface public void trOnline(String lines, String from, String to) { runOnUiThread(() -> translate(lines, from, to, true)); }
    @JavascriptInterface public void mtList() { mt("", 0); }
    @JavascriptInterface public void mtGet(String lang) { mt(lang, 1); }
    @JavascriptInterface public void mtDelete(String lang) { mt(lang, 2); }
    @JavascriptInterface public void record(String lang) { runOnUiThread(() -> {
      if (busy) return;
      pendingLang = lang;
      try { startActivityForResult(new Intent(android.provider.MediaStore.ACTION_VIDEO_CAPTURE), 6); }
      catch (android.content.ActivityNotFoundException e) { error(T("مفيش تطبيق كاميرا", "No camera app found")); }
    }); }
    @JavascriptInterface public void addFont() { runOnUiThread(() -> startActivityForResult(
        new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), 5)); }
    @JavascriptInterface public String fonts() {
      org.json.JSONArray out = new org.json.JSONArray(); File[] all = fontDir().listFiles();
      if (all != null) for (File f : all) {
        String n = f.getName(); int t = n.indexOf('~');
        if (t > 0) out.put(new org.json.JSONArray().put(n.substring(0, t)).put(n.substring(t + 1, n.length() - 4)).put(Uri.fromFile(f).toString()));
      }
      return out.toString();
    }
    @JavascriptInterface public void removeFont(String id) {
      File[] all = fontDir().listFiles(); if (all != null) for (File f : all) if (f.getName().startsWith(id + "~")) f.delete();
    }
    @JavascriptInterface public String licenses() { try { return asset_text("licenses.txt"); } catch (IOException e) { return ""; } }
    @JavascriptInterface public String version() { return "6.0"; }
    @JavascriptInterface public void clearProject() { engine.execute(() -> { video().delete(); result().delete(); new File(getFilesDir(), "audio.f32").delete(); new File(getFilesDir(), "dub.wav").delete(); }); }
    @JavascriptInterface public String lastVideo() { return video().exists() ? Uri.fromFile(video()).toString() : ""; }
    @JavascriptInterface public void remove(String p) { engine.execute(() -> {
      pack(p).delete(); if (p.equals(loaded)) loaded = ""; js("onDownloaded", JSONObject.quote(p));
    }); }
    @JavascriptInterface public void copy(String t) { runOnUiThread(() -> {
      getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("مدوّن", t));
      Toast.makeText(MainActivity.this, T("تم النسخ ✓", "Copied ✓"), Toast.LENGTH_SHORT).show();
    }); }
    @JavascriptInterface public void save(String name, String t) { runOnUiThread(() -> {
      pendingText = t;
      startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
          .setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE, name), 2);
    }); }
    @JavascriptInterface public void share(String t) { runOnUiThread(() ->
      startActivity(Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, t), T("مشاركة", "Share")))); }
  }
}
