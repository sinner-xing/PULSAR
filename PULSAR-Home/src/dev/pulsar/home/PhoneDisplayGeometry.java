package dev.pulsar.home;

import static dev.pulsar.home.VrEngineNative.*;

/** One applied phone window configuration, shared by the compositor and pointer input. */
final class PhoneDisplayGeometry {
    final int width, height, mode;
    final boolean swap, portrait;
    final float x, y, w, h, aspect;
    private final int layout, turns, eye;
    private final boolean flat, flipH, flipV;
    private final float offsetX, offsetY, left, top, trimW, trimH;

    PhoneDisplayGeometry(int width, int height, int mode, boolean crop169,
                         float bars, int[] margins, boolean swap, int viewEye, float alignX,
                         float alignY, boolean flipH, boolean flipV, int turns) {
        this.width = width;
        this.height = height;
        this.mode = mode;
        this.swap = swap;
        this.flipH = flipH;
        this.flipV = flipV;
        this.turns = turns & 3;
        int projection = projectionOf(mode);
        flat = projection == PROJ_FLAT;
        layout = layoutOf(mode);
        left = margins[0] * .001f;
        top = margins[1] * .001f;
        trimW = VideoTrim.width(margins);
        trimH = VideoTrim.height(margins);

        float raw = (float) width / height;
        float sx = 1f, sy = 1f, ox = 0f, oy = 0f;
        float ratio;
        if (mode == STEREO_2D) {
            ratio = raw;
        } else if (!flat) {
            if (projection == PROJ_180) {
                oy = bars;
                sy = 1f - 2f * oy;
            }
            ratio = raw / sy;
        } else if (mode == STEREO_FULL_SBS && bars > .02f && bars < .45f) {
            oy = bars;
            sy = 1f - 2f * oy;
            ratio = Math.max(.5f, Math.min(2.6f, raw * .5f / sy));
        } else if (crop169 && raw >= 1f) {
            float target = mode == STEREO_FULL_SBS ? 32f / 9f
                    : mode == STEREO_FULL_OU ? 8f / 9f : 16f / 9f;
            if (raw > target + .01f) {
                sx = target / raw;
                ox = (1f - sx) * .5f;
            } else if (raw < target - .01f) {
                sy = raw / target;
                oy = (1f - sy) * .5f;
            }
            ratio = 16f / 9f;
        } else {
            ratio = mode == STEREO_FULL_SBS ? raw * .5f : mode == STEREO_FULL_OU ? raw * 2f : raw;
        }
        x = ox;
        y = oy;
        w = sx;
        h = sy;
        portrait = raw < 1f && ratio < 1f;
        ratio *= trimW / trimH;
        aspect = flat && (turns & 1) != 0 ? 1f / ratio : ratio;

        // Match cv10_optics.h: use the displayed left eye in binocular mode.
        eye = ((viewEye == VIEW_EYE_RIGHT) ^ swap ^ flipH) ? 1 : 0;
        boolean align = layout != LAYOUT_2D && viewEye == VIEW_EYE_BOTH && projection != PROJ_EAC_360;
        offsetX = align ? -.5f * alignX : 0f;
        offsetY = align ? -.5f * alignY : 0f;
    }

    private static float clamp(float a) {
        return Math.max(0f, Math.min(1f, a));
    }

    float[] map(float u, float v, float depthInset) {
        if (mode == STEREO_2D) {
            u = depthInset + u * (1f - 2f * depthInset);
            v = depthInset + v * (1f - 2f * depthInset);
        }
        if (flat) {
            if (flipH) u = 1f - u;
            if (flipV) v = 1f - v;
            for (int i = 0; i < turns; i++) {
                float oldU = u;
                u = v;
                v = 1f - oldU;
            }
        }
        u = clamp(u + offsetX);
        v = clamp(v + offsetY);
        float su = left + u * trimW;
        float sv = top + v * trimH;
        // The shader insets both ends of the packed axis by two source pixels.
        boolean inset = mode < STEREO_EAC_360_2D;
        if (layout == LAYOUT_SBS) {
            su = (su + eye) * .5f;
            if (inset) su += (1f - 2f * u) * 2f / (width * w);
        } else if (layout == LAYOUT_OU) {
            sv = (sv + eye) * .5f;
            if (inset) sv += (1f - 2f * v) * 2f / (height * h);
        }
        return new float[]{clamp(x + w * su), clamp(y + h * sv)};
    }
}
