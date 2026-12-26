package android.util;

/** Android's Log for JVM tests, where the real one throws: PdfBox logs through it. */
public final class Log {
  public static boolean isLoggable(String tag, int level) { return false; }
  public static int v(String tag, String msg) { return 0; }
  public static int v(String tag, String msg, Throwable t) { return 0; }
  public static int d(String tag, String msg) { return 0; }
  public static int d(String tag, String msg, Throwable t) { return 0; }
  public static int i(String tag, String msg) { return 0; }
  public static int i(String tag, String msg, Throwable t) { return 0; }
  public static int w(String tag, String msg) { return 0; }
  public static int w(String tag, Throwable t) { return 0; }
  public static int w(String tag, String msg, Throwable t) { return 0; }
  public static int e(String tag, String msg) { return 0; }
  public static int e(String tag, String msg, Throwable t) { return 0; }
}
