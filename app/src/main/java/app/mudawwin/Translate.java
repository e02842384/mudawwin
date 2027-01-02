package app.mudawwin;
import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.common.model.DownloadConditions;
import com.google.mlkit.common.model.RemoteModelManager;
import com.google.mlkit.nl.translate.*;
import java.io.*;
import java.net.*;
import java.util.concurrent.TimeUnit;
import org.json.*;

/* Offline: ML Kit on-device models. Online: the public MyMemory API (only when the user asks). */
final class Translate {
  interface Progress { void at(int pct); boolean cancelled(); }

  private static String code(String tag) throws IOException {
    String c = TranslateLanguage.fromLanguageTag(tag);
    if (c == null) throw new IOException("language " + tag);
    return c;
  }
  static void getModel(String tag) throws Exception {
    Tasks.await(RemoteModelManager.getInstance().download(new TranslateRemoteModel.Builder(code(tag)).build(),
        new DownloadConditions.Builder().build()), 10, TimeUnit.MINUTES);
  }
  static void deleteModel(String tag) throws Exception {
    Tasks.await(RemoteModelManager.getInstance().deleteDownloadedModel(new TranslateRemoteModel.Builder(code(tag)).build()), 1, TimeUnit.MINUTES);
  }
  static JSONArray models() throws Exception {
    JSONArray a = new JSONArray();
    for (TranslateRemoteModel m : Tasks.await(RemoteModelManager.getInstance().getDownloadedModels(TranslateRemoteModel.class), 1, TimeUnit.MINUTES))
      a.put(m.getLanguage());
    return a;
  }
  static JSONArray offline(JSONArray lines, String from, String to, Progress p) throws Exception {
    Translator t = Translation.getClient(new TranslatorOptions.Builder().setSourceLanguage(code(from)).setTargetLanguage(code(to)).build());
    JSONArray out = new JSONArray();
    try {
      Tasks.await(t.downloadModelIfNeeded(new DownloadConditions.Builder().build()), 10, TimeUnit.MINUTES);
      for (int i = 0; i < lines.length() && !p.cancelled(); i++) {
        out.put(Tasks.await(t.translate(lines.getString(i)), 1, TimeUnit.MINUTES));
        p.at((i + 1) * 100 / lines.length());
      }
    } finally { t.close(); }
    return out;
  }
  static JSONArray online(JSONArray lines, String from, String to, Progress p) throws Exception {
    JSONArray out = new JSONArray();
    for (int i = 0; i < lines.length() && !p.cancelled(); i++) {
      String text = lines.getString(i);
      if (text.length() > 450) text = text.substring(0, 450);
      URL u = new URL("https://api.mymemory.translated.net/get?q=" + URLEncoder.encode(text, "UTF-8") + "&langpair=" + URLEncoder.encode(from + "|" + to, "UTF-8"));
      HttpURLConnection c = (HttpURLConnection) u.openConnection();
      c.setConnectTimeout(15000); c.setReadTimeout(20000);
      if (c.getResponseCode() == 429) throw new IOException("quota");
      if (c.getResponseCode() != 200) throw new IOException("HTTP " + c.getResponseCode());
      ByteArrayOutputStream b = new ByteArrayOutputStream();
      try (InputStream in = c.getInputStream()) { byte[] buf = new byte[8192]; int n; while ((n = in.read(buf)) > 0) b.write(buf, 0, n); }
      JSONObject r = new JSONObject(b.toString("UTF-8"));
      if (r.optBoolean("quotaFinished") || r.optInt("responseStatus", 200) != 200) throw new IOException("quota");
      out.put(r.getJSONObject("responseData").getString("translatedText").replace("&#39;", "'").replace("&quot;", "\"").replace("&amp;", "&"));
      p.at((i + 1) * 100 / lines.length());
    }
    return out;
  }
}
