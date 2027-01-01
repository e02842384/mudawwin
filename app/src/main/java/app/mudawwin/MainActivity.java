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

  /* Resumable: the partial file stays on pause or network loss and continues with an HTTP Range. */
  private void download(String p) {
    File tmp = partial(p), part = new File(getFilesDir(), p + ".part");
    String q = JSONObject.quote(p); boolean ok = false;
    try {
      if (!stop.containsKey(p)) {
        long got = tmp.length();
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(BASE + p + ".tzf.gz").openConnection();
        c.setConnectTimeout(20000); c.setReadTimeout(30000);
        c.setRequestProperty("Accept-Encoding", "identity");
        if (got > 0) c.setRequestProperty("Range", "bytes=" + got + "-");
        int code = c.getResponseCode();
        if (code == 200) got = 0; else if (code != 206 && code != 416) throw new Oops("HTTP " + code);
        if (code != 416) { // 416: everything is already here
          long total = got + c.getContentLength(); int last = -1, n; byte[] b = new byte[65536];
          try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(tmp, got > 0)) {
            while (!stop.containsKey(p) && (n = in.read(b)) > 0) {
              out.write(b, 0, n); got += n;
              int pct = total > 0 ? (int) (got * 100 / total) : 0;
              if (pct != last) js("onDownload", q + "," + (last = pct));
            }
          }
          if (!stop.containsKey(p) && got < total) throw new Oops("cut");
        }
        if (!stop.containsKey(p)) {
          try (InputStream in = new java.util.zip.GZIPInputStream(new FileInputStream(tmp)); OutputStream out = new FileOutputStream(part)) { copy(in, out); }
          catch (IOException e) { tmp.delete(); throw e; }
          if (!part.renameTo(pack(p))) throw new Oops("rename");
          tmp.delete(); ok = true;
        }
      }
    } catch (Exception e) { error(T("التحميل وقف، اتأكد من النت والمساحة ودوس استكمال", "Download stopped. Check internet and storage, then resume")); }
    finally {
      part.delete(); active.remove(p);
      if ("cancel".equals(stop.remove(p))) tmp.delete();
      if (!ok && tmp.exists()) js("onPaused", q + "," + (tmp.length() >> 20)); else js("onDownloaded", q);
    }
  }

  /* Decode any audio/video track to 16 kHz mono and feed the recognizer. */
  private void transcribe(Uri uri, JSONObject sel) {
    MediaExtractor ex = new MediaExtractor(); MediaCodec codec = null; long file = 0; OutputStream raw = null;
    try {
      raw = new BufferedOutputStream(new FileOutputStream(original()));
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
                Engine.filePush(file, chunk, n); pushed += n; keepAudio(raw, chunk, n); n = 0; drain(file);
                int pct = duration > 0 ? (int) Math.min(99, pushed * 100_000_000L / 16000 / duration) : 0;
                if (pct != lastPct) js("onProgress", String.valueOf(lastPct = pct));
              }
            }
          }
          codec.releaseOutputBuffer(o, false);
          outEnd = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
        }
      }
      if (!cancel) { if (file == 0) file = open(sel, chunk, n); Engine.filePush(file, chunk, n); keepAudio(raw, chunk, n); Engine.fileFinish(file); drain(file); js("onProgress", "100"); }
    } catch (Throwable e) { android.util.Log.e("MUDAWWIN", "transcribe", e); error(friendly(e)); }
    finally {
      if (file != 0) Engine.fileFree(file);
      try { if (raw != null) raw.close(); } catch (IOException ignored) { }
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
  private File original() { return new File(getFilesDir(), "audio.f32"); }
  private File dubbed() { return new File(getFilesDir(), "dub.wav"); }
  private File voiceDir() { File d = new File(getFilesDir(), "voices"); d.mkdirs(); return d; }
  private static void keepAudio(OutputStream o, float[] a, int n) throws IOException {
    ByteBuffer b = ByteBuffer.allocate(n * 4).order(ByteOrder.LITTLE_ENDIAN);
    b.asFloatBuffer().put(a, 0, n); o.write(b.array());
  }
  private static final String VOICES = "https://github.com/e02842384/mudawwin/releases/download/voices-v1/";
  private volatile boolean stopVoices, loadingVoices;
  private boolean hasVoices() { for (String f : Dub.FILES) if (!new File(voiceDir(), f).exists()) return false; return true; }
  /* Resumable, file by file; stopping keeps what already arrived. */
  private void downloadVoices() {
    final long total = 145_000_000L;
    try {
      long got = 0; int last = -1;
      for (String name : Dub.FILES) {
        File done = new File(voiceDir(), name), part = new File(voiceDir(), name + ".part");
        if (done.exists()) { got += done.length(); continue; }
        long have = part.length();
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(VOICES + name).openConnection();
        c.setConnectTimeout(20000); c.setReadTimeout(30000); c.setRequestProperty("Accept-Encoding", "identity");
        if (have > 0) c.setRequestProperty("Range", "bytes=" + have + "-");
        int code = c.getResponseCode();
        if (code == 200) have = 0; else if (code != 206 && code != 416) throw new IOException("HTTP " + code);
        got += have;
        if (code != 416) {
          long want = have + c.getContentLength(); byte[] b = new byte[65536]; int n;
          try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(part, have > 0)) {
            while (!stopVoices && (n = in.read(b)) > 0) {
              out.write(b, 0, n); got += n;
              int pct = (int) Math.min(99, got * 100 / total);
              if (pct != last) js("onVoices", String.valueOf(last = pct));
            }
          }
          if (stopVoices) break;
          if (part.length() < want) throw new IOException("cut");
        }
        if (!part.renameTo(done)) throw new IOException("rename");
      }
    } catch (Exception e) { error(T("تحميل الأصوات وقف، دوس استكمال", "Voice download stopped, tap resume")); }
    finally { loadingVoices = false; js("onVoices", "-1"); }
  }
  private Dub.Progress progress(String fn) {
    return new Dub.Progress() {
      public void at(int pct) { js(fn, String.valueOf(pct)); }
      public boolean cancelled() { return cancel; }
    };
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

  private void export(boolean dub) {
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
    boolean useDub = dub && dubbed().exists();
    EditedMediaItem item = new EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(video()))).setRemoveAudio(useDub)
        .setEffects(new Effects(ImmutableList.of(), ImmutableList.of((Effect) new OverlayEffect(ImmutableList.copyOf(layers))))).build();
    transformer = new Transformer.Builder(this).setVideoMimeType(MimeTypes.VIDEO_H264).addListener(new Transformer.Listener() {
      @Override public void onCompleted(Composition c, ExportResult r) {
        transformer = null; done("exported");
        startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("video/mp4").putExtra(Intent.EXTRA_TITLE, "mudawwin-" + System.currentTimeMillis() + ".mp4"), 4);
      }
      @Override public void onError(Composition c, ExportResult r, ExportException e) { transformer = null; error(T("فشل التصدير: ", "Export failed: ") + e.getErrorCodeName()); done(); }
    }).build();
    if (!useDub) transformer.start(item, result().getPath());
    else transformer.start(new Composition.Builder(ImmutableList.of(
        new EditedMediaItemSequence(ImmutableList.of(item)),
        new EditedMediaItemSequence(ImmutableList.of(new EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(dubbed()))).build())))).build(), result().getPath());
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
    @JavascriptInterface public void exportVideo(boolean dub) { runOnUiThread(() -> export(dub)); }
    @JavascriptInterface public boolean hasVoices() { return MainActivity.this.hasVoices(); }
    @JavascriptInterface public void getVoices() {
      stopVoices = false;
      if (!loadingVoices) { loadingVoices = true; net.execute(() -> downloadVoices()); }
    }
    @JavascriptInterface public void pauseVoices() { stopVoices = true; }
    @JavascriptInterface public void removeVoices() {
      stopVoices = true;
      net.execute(() -> { File[] all = voiceDir().listFiles(); if (all != null) for (File f : all) f.delete(); js("onVoices", "-1"); });
    }
    @JavascriptInterface public void removeTranslators() { Dub.deleteTranslators(); }
    @JavascriptInterface public String pitches(String times) {
      try {
        org.json.JSONArray in = new org.json.JSONArray(times), out = new org.json.JSONArray();
        for (int i = 0; i < in.length(); i++) out.put(Dub.pitch(original(), in.getJSONArray(i).getDouble(0), in.getJSONArray(i).getDouble(1)));
        return out.toString();
      } catch (Exception e) { return "[]"; }
    }
    @JavascriptInterface public void translate(String lines, String from, String to) {
      runOnUiThread(() -> { if (busy) return; begin(); engine.execute(() -> {
        try { js("onTranslated", Dub.translate(new org.json.JSONArray(lines), from, to, progress("onTranslating")).toString()); done(cancel ? "stopped" : "translated"); }
        catch (Throwable e) { android.util.Log.e("MUDAWWIN", "translate", e); error(T("الترجمة فشلت. أول مرة محتاجة نت لتحميل موديل اللغة", "Translation failed. The first time needs internet for the language model")); done(); }
      }); });
    }
    @JavascriptInterface public void dub(String lines, String lang, double duration, double keep) {
      runOnUiThread(() -> { if (busy) return; begin(); engine.execute(() -> {
        try {
          if (model != 0) { Engine.free(model); model = 0; loaded = ""; } // free memory for the voices
          dubbed().delete();
          Dub.render(voiceDir(), new org.json.JSONArray(lines), lang, duration, original(), keep, dubbed(), progress("onDubbing"));
          if (cancel) { dubbed().delete(); done("stopped"); return; }
          js("onDubbed", JSONObject.quote(Uri.fromFile(dubbed()) + "?" + System.currentTimeMillis())); done("dubbed");
        } catch (Throwable e) { android.util.Log.e("MUDAWWIN", "dub", e); dubbed().delete(); error(T("الدبلجة فشلت، ممكن الذاكرة مش كفاية", "Dubbing failed, memory may be too low")); done(); }
      }); });
    }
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
      else { partial(p).delete(); js("onDownloaded", JSONObject.quote(p)); }
    }
    @JavascriptInterface public String partials() {
      StringBuilder b = new StringBuilder(); String[] all = getFilesDir().list();
      if (all != null) for (String f : all) if (f.endsWith(".gz.part"))
        b.append(f, 0, f.length() - 8).append(':').append(new File(getFilesDir(), f).length() >> 20).append(',');
      return b.toString();
    }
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
