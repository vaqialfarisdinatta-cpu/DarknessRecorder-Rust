package com.motiondarkness.recorder;

/** Jembatan ke inti Rust (librust_core.so). */
public final class RustCore {
    private static final boolean LOADED;

    static {
        boolean ok;
        try {
            System.loadLibrary("rust_core");
            ok = true;
        } catch (Throwable t) {
            ok = false;
        }
        LOADED = ok;
    }

    private RustCore() {}

    private static native long nativeConfig(int screenW, int screenH, int target);

    /** @return {lebar, tinggi, bitrate} untuk target 480/720/1080. */
    public static int[] config(int screenW, int screenH, int target) {
        if (LOADED) {
            try {
                long packed = nativeConfig(screenW, screenH, target);
                return new int[]{
                        (int) (packed >> 36),
                        (int) ((packed >> 23) & 0x1FFF),
                        (int) (packed & 0x7FFFFF)
                };
            } catch (Throwable ignored) {
                // jatuh ke fallback Java di bawah
            }
        }
        // Fallback identik dengan logika Rust, supaya app tidak pernah crash
        // hanya karena .so gagal dimuat.
        int sw = screenW > 0 ? screenW : 720;
        int sh = screenH > 0 ? screenH : 1280;
        float scale = Math.min(1f, (float) target / Math.min(sw, sh));
        int w = Math.max(2, (int) (sw * scale) / 2 * 2);
        int h = Math.max(2, (int) (sh * scale) / 2 * 2);
        int shortSide = Math.min(w, h);
        int bitrate = shortSide <= 480 ? 2_500_000 : shortSide <= 720 ? 5_000_000 : 8_000_000;
        return new int[]{w, h, bitrate};
    }
}
