package app.mudawwin;
import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.util.Log;
import android.webkit.WebView;
import androidx.test.core.app.ActivityScenario;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.*;
import java.lang.reflect.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import static org.junit.Assert.*;

/* Real flow on a device: download models, pick a video, caption it, export it. */
public class FlowTest {
  private ActivityScenario<MainActivity> sc;
  private Object get(String name) throws Exception {
    AtomicReference<Object> r = new AtomicReference<>();
    sc.onActivity(a -> { try { Field f = MainActivity.class.getDeclaredField(name); f.setAccessible(true); r.set(f.get(a)); } catch (Exception e) { throw new RuntimeException(e); } });
    return r.get();
  }
  private String js(String code) throws Exception {
    WebView w = (WebView) get("web"); CompletableFuture<String> f = new CompletableFuture<>();
    w.post(() -> w.evaluateJavascript(code, f::complete));
    return f.get(30, TimeUnit.SECONDS);
  }
  private void until(String cond, int seconds) throws Exception {
    for (int i = 0; i < seconds * 2; i++) { if ("true".equals(js(cond))) return; Thread.sleep(500); }
    fail("timeout " + cond + " status=" + js("$('status').textContent"));
  }
  private void run(String asset, String sel, boolean speech) throws Exception {
    sc = ActivityScenario.launch(MainActivity.class);
    until("typeof onVideo=='function'", 60);
    File in = new File(InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir(), asset);
    try (InputStream i = InstrumentationRegistry.getInstrumentation().getContext().getAssets().open(asset); OutputStream o = new FileOutputStream(in)) {
      byte[] b = new byte[65536]; int n; while ((n = i.read(b)) > 0) o.write(b, 0, n);
    }
    sc.onActivity(a -> { try {
      Field f = MainActivity.class.getDeclaredField("pendingLang"); f.setAccessible(true); f.set(a, sel);
      Method m = MainActivity.class.getDeclaredMethod("onActivityResult", int.class, int.class, Intent.class); m.setAccessible(true);
      m.invoke(a, 1, Activity.RESULT_OK, new Intent().setData(Uri.fromFile(in)));
    } catch (Exception e) { throw new RuntimeException(e); } });
    until("st=='ready'||st=='empty'||st=='error'", 300);
    String status = js("$('status').textContent");
    Log.i("MUDAWWIN", asset + " status=" + status + " cues=" + js("cues.map(c=>c.t).join(' | ')"));
    if (speech) {
      assertEquals(asset + " " + status, "true", js("cues.length>0"));
      until("cv.width>0", 30);
      js("cueAdd();undoEdit();tab('cues');$('ed').value=$('ed').value;edited();S.karaoke=true;S.mark='@test';changed()");
      assertEquals("true", js("parse(srt()).length==cues.length"));
      js("exportVideo()");
      until("st=='exported'||st=='error'", 600);
      assertEquals(asset + " " + js("$('status').textContent"), "true", js("st=='exported'"));
      assertTrue(new File(in.getParentFile(), "captioned.mp4").length() > 10000);
      sc.onActivity(a -> a.finishActivity(4));
    } else assertEquals(status, "true", js("cues.length==0"));
    sc.close();
  }
  private void dubbing() throws Exception {
    run("en.mp4", "{\"lang\":\"en\",\"pack\":\"en-ru-uk\"}", true);
    sc = ActivityScenario.launch(MainActivity.class);
    until("typeof reopen=='function'", 60);
    js("reopen();tab('dub');Native.getVoices()");
    until("Native.hasVoices()", 600);
    until("cv.width>0&&v.duration>0", 60);
    js("$('src').value='en';$('dst').value='ar';doTranslate()");
    until("st=='translated'||st=='error'", 600);
    Log.i("MUDAWWIN", "translated=" + js("cues.map(c=>c.t).join(' | ')") + " voices=" + js("cues.map(c=>c.v).join()") + " status=" + js("$('status').textContent"));
    assertEquals("true", js("st=='translated'"));
    js("makeDub()");
    until("st=='dubbed'||st=='error'", 900);
    assertEquals(js("$('status').textContent"), "true", js("st=='dubbed'"));
    js("exportVideo()");
    until("st=='exported'||st=='error'", 600);
    assertEquals(js("$('status').textContent"), "true", js("st=='exported'"));
    sc.onActivity(a -> a.finishActivity(4));
    sc.close();
  }
  @Test public void videos() throws Exception {
    sc = ActivityScenario.launch(MainActivity.class);
    for (String p : new String[]{"ar", "en-ru-uk"}) {
      until("typeof onPaused=='function'", 60);
      js("Native.download('" + p + "');Native.pause('" + p + "')"); Thread.sleep(2000); // pause, then resume
      js("Native.download('" + p + "')");
      File f = new File(InstrumentationRegistry.getInstrumentation().getTargetContext().getFilesDir(), p + ".tzf");
      for (int i = 0; i < 600 && !f.exists(); i++) Thread.sleep(500);
      assertTrue("download " + p, f.exists());
    }
    sc.close();
    String auto = "{\"lang\":\"auto\",\"cands\":{\"ar\":\"ar\",\"en\":\"en-ru-uk\"}}";
    run("en.mp4", auto, true);
    run("ar.mp4", "{\"lang\":\"ar-EG\",\"pack\":\"ar\"}", true);
    run("web.webm", "{\"lang\":\"en\",\"pack\":\"en-ru-uk\"}", true);
    run("silent.mp4", auto, false);
    dubbing();
  }
}
