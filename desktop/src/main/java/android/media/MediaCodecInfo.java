package android.media;

/** Minimal JVM stub for desktop compilation of AppSource. */
public final class MediaCodecInfo {
    public boolean isEncoder() { return false; }
    public boolean isHardwareAccelerated() { return false; }
    public String[] getSupportedTypes() { return new String[0]; }
    public CodecCapabilities getCapabilitiesForType(String type) { return new CodecCapabilities(); }

    public static final class CodecCapabilities {
        public VideoCapabilities getVideoCapabilities() { return new VideoCapabilities(); }
    }

    public static final class VideoCapabilities {
        public boolean isSizeSupported(int width, int height) { return false; }
    }
}
