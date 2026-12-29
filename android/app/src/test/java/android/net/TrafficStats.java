package android.net;

/** The host JVM has no Android socket accounting. */
public final class TrafficStats {
    public static void setThreadStatsTag(int tag) {}
    public static void clearThreadStatsTag() {}
}
