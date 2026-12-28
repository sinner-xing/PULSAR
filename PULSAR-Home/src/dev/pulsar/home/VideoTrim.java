package dev.pulsar.home;

/** Per-eye source margins in thousandths. Detection never samples a previously trimmed picture. */
final class VideoTrim {
    static final int[] NONE = {0,0,0,0};
    volatile boolean automatic;
    volatile int[] manual;
    volatile int[] detected = NONE;

    String label() { return manual != null ? "手动" : automatic ? "自动" : "关"; }
    boolean active() { return automatic || manual != null; }
    int[] edges(int mode) {
        if (VrEngineNative.projectionOf(mode) != VrEngineNative.PROJ_FLAT) return NONE;
        int[] chosen = manual;
        return chosen != null ? chosen : automatic ? detected : NONE;
    }
    static boolean valid(int[] m) {
        return m.length == 4 && m[0]>=0 && m[1]>=0 && m[2]>=0 && m[3]>=0
                && m[0]+m[2]<=800 && m[1]+m[3]<=800;
    }
    static float width(int[] m) { return (1000-m[0]-m[2])*.001f; }
    static float height(int[] m) { return (1000-m[1]-m[3])*.001f; }

    // The tablet capture can itself contain padding outside the packed stereo frame.
    float x, y, w=1f, h=1f;
    void configure(int slot, int mode, int[] margins, float left, float top, float width, float height) {
        x=left; y=top; w=width; h=height;
        VrEngineNative.setWindowUvCrop(slot, x, y, w, h, mode, margins);
    }
}
