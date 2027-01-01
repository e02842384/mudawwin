package app.mudawwin;
import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.common.model.DownloadConditions;
import com.google.mlkit.common.model.RemoteModelManager;
import com.google.mlkit.nl.translate.*;
import com.k2fsa.sherpa.onnx.*;
import java.io.*;
import java.nio.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.json.*;

/* On-device dubbing: translation (ML Kit), voices (Supertonic 3 through sherpa-onnx),
   speaker pitch from the original audio, and the mix into one WAV track. */
final class Dub {
  interface Progress { void at(int pct); boolean cancelled(); }
  static final String[] FILES = {"duration_predictor.int8.onnx", "text_encoder.int8.onnx", "vector_estimator.int8.onnx",
      "vocoder.int8.onnx", "tts.json", "unicode_indexer.bin", "voice.bin", "LICENSE"};

  static JSONArray translate(JSONArray lines, String from, String to, Progress p) throws Exception {
    List<String> tags = new ArrayList<>();
    JSONArray out = new JSONArray();
    String src = TranslateLanguage.fromLanguageTag(from), dst = TranslateLanguage.fromLanguageTag(to);
    if (src == null || dst == null) throw new IOException("language");
    Translator t = Translation.getClient(new TranslatorOptions.Builder().setSourceLanguage(src).setTargetLanguage(dst).build());
    try {
      Tasks.await(t.downloadModelIfNeeded(new DownloadConditions.Builder().build()), 5, TimeUnit.MINUTES);
      for (int i = 0; i < lines.length() && !p.cancelled(); i++) {
        out.put(Tasks.await(t.translate(lines.getString(i)), 1, TimeUnit.MINUTES));
        p.at((i + 1) * 100 / lines.length());
      }
    } finally { t.close(); }
    return out;
  }
  static void deleteTranslators() {
    RemoteModelManager m = RemoteModelManager.getInstance();
    m.getDownloadedModels(TranslateRemoteModel.class).addOnSuccessListener(all -> { for (TranslateRemoteModel r : all) m.deleteDownloadedModel(r); });
  }

  /* Median pitch in Hz of a stretch of the 16 kHz float recording; 0 if nothing voiced. */
  static int pitch(File pcm, double start, double end) {
    try (RandomAccessFile f = new RandomAccessFile(pcm, "r")) {
      long a = Math.min(f.length() / 4, (long) (start * 16000)), b = Math.min(f.length() / 4, (long) (Math.min(end, start + 12) * 16000));
      byte[] raw = new byte[(int) Math.max(0, b - a) * 4];
      f.seek(a * 4); f.readFully(raw);
      FloatBuffer fb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
      float[] x = new float[fb.remaining()]; fb.get(x);
      List<Integer> found = new ArrayList<>();
      for (int i = 0; i + 880 <= x.length; i += 640) {
        double e = 0; for (int j = 0; j < 640; j++) e += x[i + j] * x[i + j];
        if (e / 640 < 0.0004) continue;
        double[] c = new double[229]; double best = 0;
        for (int lag = 40; lag <= 228; lag++) {
          double s = 0, q = 0; for (int j = 0; j < 640; j++) { s += x[i + j] * x[i + j + lag]; q += x[i + j + lag] * x[i + j + lag]; }
          c[lag] = s / Math.sqrt(e * q + 1e-9); best = Math.max(best, c[lag]);
        }
        if (best < 0.5) continue;
        int lag = 40; while (lag < 228 && c[lag] < 0.85 * best) lag++; // first strong peak, not an octave below
        while (lag < 228 && c[lag + 1] > c[lag]) lag++;
        found.add(16000 / lag);
      }
      if (found.isEmpty()) return 0;
      Collections.sort(found); return found.get(found.size() / 2);
    } catch (IOException e) { return 0; }
  }

  static OfflineTts voices(File dir) {
    String d = dir.getPath() + "/";
    OfflineTtsSupertonicModelConfig s = new OfflineTtsSupertonicModelConfig();
    s.setDurationPredictor(d + FILES[0]); s.setTextEncoder(d + FILES[1]); s.setVectorEstimator(d + FILES[2]); s.setVocoder(d + FILES[3]);
    s.setTtsJson(d + FILES[4]); s.setUnicodeIndexer(d + FILES[5]); s.setVoiceStyle(d + FILES[6]);
    OfflineTtsModelConfig m = new OfflineTtsModelConfig(); m.setSupertonic(s); m.setNumThreads(2);
    OfflineTtsConfig c = new OfflineTtsConfig(); c.setModel(m);
    return new OfflineTts(null, c);
  }
  static GeneratedAudio say(OfflineTts tts, String text, String lang, int sid, float speed) {
    GenerationConfig g = new GenerationConfig();
    g.setSid(sid); g.setSpeed(speed); g.setNumSteps(5);
    g.setExtra(Collections.singletonMap("lang", lang));
    return tts.generateWithConfig(text, g);
  }

  /* lines: [{s,e,t,v}] -> one 16-bit mono WAV as long as the video. */
  static void render(File voiceDir, JSONArray lines, String lang, double duration, File original, double keep, File wav, Progress p) throws Exception {
    OfflineTts tts = voices(voiceDir);
    try {
      int rate = tts.sampleRate();
      float[] mix = new float[(int) (duration * rate)];
      for (int i = 0; i < lines.length() && !p.cancelled(); i++) {
        JSONObject q = lines.getJSONObject(i);
        double s = q.getDouble("s"), next = i + 1 < lines.length() ? lines.getJSONObject(i + 1).getDouble("s") : duration;
        double slot = Math.max(0.3, next - s);
        float[] a = say(tts, q.getString("t"), lang, q.getInt("v"), 1f).getSamples();
        double len = a.length / (double) rate;
        if (len > slot * 1.05) a = say(tts, q.getString("t"), lang, q.getInt("v"), (float) Math.min(1.6, len / slot)).getSamples();
        int from = (int) (s * rate), max = (int) (slot * rate), n = Math.min(Math.min(a.length, max), mix.length - from);
        for (int j = 0; j < n; j++) mix[from + j] += a[j] * Math.min(1f, (n - j) / (rate * 0.03f));
        p.at((i + 1) * 100 / lines.length());
      }
      if (keep > 0 && original.exists()) try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(original)))) {
        float prev = 0, cur = 0; long at = -1;
        for (int i = 0; i < mix.length; i++) {
          double pos = i * 16000.0 / rate;
          while (at < (long) pos) { prev = cur; cur = Float.intBitsToFloat(Integer.reverseBytes(in.readInt())); at++; }
          mix[i] += (float) keep * cur;
        }
      } catch (EOFException ignored) { }
      try (OutputStream o = new BufferedOutputStream(new FileOutputStream(wav))) {
        ByteBuffer h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        h.put("RIFF".getBytes()).putInt(36 + mix.length * 2).put("WAVEfmt ".getBytes()).putInt(16).putShort((short) 1).putShort((short) 1)
            .putInt(rate).putInt(rate * 2).putShort((short) 2).putShort((short) 16).put("data".getBytes()).putInt(mix.length * 2);
        o.write(h.array());
        for (float v : mix) { int s = (int) (Math.max(-1f, Math.min(1f, v)) * 32767); o.write(s); o.write(s >> 8); }
      }
    } finally { tts.release(); }
  }
}
