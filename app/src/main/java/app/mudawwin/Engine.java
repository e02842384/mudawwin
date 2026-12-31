package app.mudawwin;
final class Engine {
  static { System.loadLibrary("mudawwin"); }
  static native long lidLoad(String lid, String vad);
  static native String detect(long lid, float[] pcm, int n, String candidates);
  static native long load(String asr, String vad, String para);
  static native void free(long m);
  static native long fileNew(long m, String lang);
  static native void filePush(long f, float[] pcm, int n);
  static native void fileFinish(long f);
  static native byte[] fileNext(long f);
  static native void fileFree(long f);
  static native long sessNew(long m, String lang);
  static native byte[] sessPush(long s, float[] pcm, int n);
  static native byte[] sessFinish(long s);
  static native void sessFree(long s);
}
