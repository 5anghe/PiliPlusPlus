package android.net;

import java.net.URI;

/** URI operations used by Media3's local JVM tests. */
public final class Uri {
    public static final Uri EMPTY = parse("");
    private final URI value;

    private Uri(URI value) {
        this.value = value;
    }

    public static Uri parse(String value) {
        return new Uri(URI.create(value));
    }

    public String getScheme() {
        return value.getScheme();
    }

    public String getPath() {
        return value.getPath();
    }

    @Override
    public String toString() {
        return value.toString();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof Uri uri && toString().equals(uri.toString());
    }

    @Override
    public int hashCode() {
        return toString().hashCode();
    }
}
