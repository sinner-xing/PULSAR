package dev.pulsar.home;

import static dev.pulsar.home.VrEngineNative.*;

/** Interpret an unprojected video frame in display orientation. */
final class StereoLayout {
    static final int UNDECIDED = -1;
    private static final int SIZE = 64;
    final int layout;
    final float top;

    static boolean fullSize(int layout, int w, int h) {
        return (layout == LAYOUT_SBS && w >= 3L*h)
            || (layout == LAYOUT_OU && 5L*w <= 6L*h);
    }

    StereoLayout(byte[] rgba) {
        float[] luma = new float[SIZE*SIZE];
        for (int i = 0; i < luma.length; i++) {
            luma[i] = (rgba[4*i]&255)*0.30f + (rgba[4*i+1]&255)*0.59f + (rgba[4*i+2]&255)*0.11f;
        }
        // A fullscreen cast can include the tablet's symmetric black bars.
        // Exclude them from the comparison so dark borders alone cannot imply stereo.
        int pad = 0;
        while (pad < SIZE/2 && black(luma, pad) && black(luma, SIZE-1-pad)) pad++;
        double lr = correlation(luma, true, pad);
        double tb = correlation(luma, false, pad);
        if (lr >= .85 && !(tb > lr)) layout = LAYOUT_SBS;
        else if (tb >= .85) layout = LAYOUT_OU;
        else if (Double.isNaN(lr) || Double.isNaN(tb)) layout = UNDECIDED;
        else layout = LAYOUT_2D;
        top = (float)pad / SIZE;
    }

    private static boolean black(float[] y, int row) {
        for (int i = row*SIZE; i < (row+1)*SIZE; ++i) if (y[i] >= 5) return false;
        return true;
    }

    // video2webxr stereo.js: Pearson correlation on brightness, reject flat half-frames.
    private static double correlation(float[] y, boolean lr, int pad) {
        int rows = (SIZE - 2*pad) / (lr ? 1 : 2);
        int cols = lr ? SIZE/2 : SIZE;
        int offset = lr ? cols : rows*SIZE;
        int n = rows*cols;
        if (n == 0) return Double.NaN;
        double a = 0, b = 0, aa = 0, bb = 0, ab = 0;
        for (int row = pad; row < pad+rows; ++row) {
            for (int i = row*SIZE; i < row*SIZE+cols; ++i) {
                double x = y[i], z = y[i+offset];
                a += x; b += z; aa += x*x; bb += z*z; ab += x*z;
            }
        }
        double va = aa - a*a/n, vb = bb - b*b/n;
        if (va < 25*n || vb < 25*n) return Double.NaN;
        return (ab-a*b/n) / Math.sqrt(va*vb);
    }
}
