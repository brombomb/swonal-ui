package com.swonal.kiosk.ui.history

import kotlin.math.cbrt
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Color math for the History color tests: WCAG contrast on colors as they show (each layer over the
 * one below), CIELAB distance, and red-green color blindness simulation.
 */
internal object ContrastMath {

    /** [top] drawn over the opaque [under], as one opaque color. */
    fun over(top: Int, under: Int): Int {
        val a = ((top ushr 24) and 0xFF) / 255.0
        fun ch(shift: Int) = Math.round(((top shr shift) and 0xFF) * a + ((under shr shift) and 0xFF) * (1 - a)).toInt()
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    /** The WCAG 2 contrast ratio of two opaque colors, 1..21. */
    fun contrast(a: Int, b: Int): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    /** CIE76 color difference (Euclidean distance in CIELAB, D65) of two opaque colors; about 2.3 is just noticeable. */
    fun deltaE(a: Int, b: Int): Double {
        val la = lab(linear(a))
        val lb = lab(linear(b))
        return sqrt((la[0] - lb[0]).pow(2) + (la[1] - lb[1]).pow(2) + (la[2] - lb[2]).pow(2))
    }

    /** Red-green color blindness types, with Machado et al. (2009) full-severity matrices on linear RGB. */
    enum class Cvd(val matrix: DoubleArray) {
        DEUTERANOPIA(doubleArrayOf(0.367322, 0.860646, -0.227968, 0.280085, 0.672501, 0.047413, -0.011820, 0.042940, 0.968881)),
        PROTANOPIA(doubleArrayOf(0.152286, 1.052583, -0.204868, 0.114503, 0.786281, 0.099216, -0.003882, -0.048116, 1.051998))
    }

    /** [c] (opaque) as someone with [cvd] sees it. */
    fun simulate(c: Int, cvd: Cvd): Int {
        val l = linear(c)
        val m = cvd.matrix
        fun ch(row: Int): Int {
            val v = (m[3 * row] * l[0] + m[3 * row + 1] * l[1] + m[3 * row + 2] * l[2]).coerceIn(0.0, 1.0)
            val s = if (v <= 0.0031308) 12.92 * v else 1.055 * v.pow(1 / 2.4) - 0.055
            return Math.round(s * 255).toInt()
        }
        return (0xFF shl 24) or (ch(0) shl 16) or (ch(1) shl 8) or ch(2)
    }

    private fun luminance(c: Int): Double {
        val l = linear(c)
        return 0.2126 * l[0] + 0.7152 * l[1] + 0.0722 * l[2]
    }

    /** sRGB channels of [c] linearized, red, green, blue. */
    private fun linear(c: Int): DoubleArray {
        fun lin(v: Int): Double {
            val s = v / 255.0
            return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        return doubleArrayOf(lin((c shr 16) and 0xFF), lin((c shr 8) and 0xFF), lin(c and 0xFF))
    }

    private fun lab(rgb: DoubleArray): DoubleArray {
        val x = (0.4124 * rgb[0] + 0.3576 * rgb[1] + 0.1805 * rgb[2]) / 0.95047
        val y = 0.2126 * rgb[0] + 0.7152 * rgb[1] + 0.0722 * rgb[2]
        val z = (0.0193 * rgb[0] + 0.1192 * rgb[1] + 0.9505 * rgb[2]) / 1.08883
        fun f(t: Double) = if (t > 0.008856) cbrt(t) else 7.787 * t + 16.0 / 116.0
        return doubleArrayOf(116 * f(y) - 16, 500 * (f(x) - f(y)), 200 * (f(y) - f(z)))
    }
}
