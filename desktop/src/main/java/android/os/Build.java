package android.os;

/** Minimal JVM stub so desktop reuses com.hongguo.api unchanged. */
public final class Build {
    private Build() {}

    public static final String MODEL = "24090RA29C";
    public static final String BRAND = "Redmi";
    public static final String MANUFACTURER = "Xiaomi";

    public static final class VERSION {
        private VERSION() {}
        // Returning 0 makes AppSource prefer H.264 by default on Windows desktops without HEVC extensions.
        public static final int SDK_INT = 0;
    }

    public static final class VERSION_CODES {
        private VERSION_CODES() {}
        public static final int Q = 29;
    }
}
