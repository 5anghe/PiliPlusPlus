package android.util;

/** Captures Media3 warnings on the test JVM. */
public final class Log {
    public static int w(String tag, String message) {
        System.err.println(tag + " " + message);
        return 0;
    }

    public static int w(String tag, String message, Throwable error) {
        w(tag, message);
        error.printStackTrace(System.err);
        return 0;
    }
}
