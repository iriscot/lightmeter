package org.iriscot.lightmeter;

import android.graphics.Color;

/** Small colour-science helpers for UI rendering. */
public final class ColorScience {
    private ColorScience() {}

    public static int xyToArgb(double x, double y) {
        if (!(x > 0.0) || !(y > 0.0) || x + y >= 1.0) return 0xFF9AA6AB;
        double Y = 1.0;
        double X = x * (Y / y);
        double Z = (1.0 - x - y) * (Y / y);

        double rLin =  3.2406 * X - 1.5372 * Y - 0.4986 * Z;
        double gLin = -0.9689 * X + 1.8758 * Y + 0.0415 * Z;
        double bLin =  0.0557 * X - 0.2040 * Y + 1.0570 * Z;

        rLin = Math.max(0.0, rLin);
        gLin = Math.max(0.0, gLin);
        bLin = Math.max(0.0, bLin);

        double max = Math.max(rLin, Math.max(gLin, bLin));
        if (max > 1.0) {
            rLin /= max;
            gLin /= max;
            bLin /= max;
        }

        int r = (int) Math.round(255.0 * gammaEncode(rLin));
        int g = (int) Math.round(255.0 * gammaEncode(gLin));
        int b = (int) Math.round(255.0 * gammaEncode(bLin));
        return Color.argb(255, clamp8(r), clamp8(g), clamp8(b));
    }

    private static double gammaEncode(double v) {
        if (v <= 0.0031308) return 12.92 * v;
        return 1.055 * Math.pow(v, 1.0 / 2.4) - 0.055;
    }

    private static int clamp8(int v) {
        return Math.max(0, Math.min(255, v));
    }
}
