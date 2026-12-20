package com.dan.videostab

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin

object Transform {
    fun identity() = doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0)

    fun multiply(a: DoubleArray, b: DoubleArray): DoubleArray =
        DoubleArray(9) { i -> (0..2).sumOf { k -> a[(i / 3) * 3 + k] * b[k * 3 + i % 3] } }

    fun inverse(m: DoubleArray): DoubleArray {
        val r = doubleArrayOf(
            m[4] * m[8] - m[5] * m[7], m[2] * m[7] - m[1] * m[8], m[1] * m[5] - m[2] * m[4],
            m[5] * m[6] - m[3] * m[8], m[0] * m[8] - m[2] * m[6], m[2] * m[3] - m[0] * m[5],
            m[3] * m[7] - m[4] * m[6], m[1] * m[6] - m[0] * m[7], m[0] * m[4] - m[1] * m[3]
        )
        val det = m[0] * r[0] + m[1] * r[3] + m[2] * r[6]
        require(det.isFinite() && abs(det) > 1e-12) { "Invalid camera transform" }
        return DoubleArray(9) { r[it] / det }
    }

    fun map(m: DoubleArray, x: Double, y: Double): Pair<Double, Double> {
        val d = m[6] * x + m[7] * y + m[8]
        require(d.isFinite() && abs(d) > 1e-9) { "Invalid camera perspective" }
        return Pair((m[0] * x + m[1] * y + m[2]) / d, (m[3] * x + m[4] * y + m[5]) / d)
    }

    fun pose(x: Double, y: Double, angle: Double, width: Int, height: Int): DoubleArray {
        val cx = width / 2.0
        val cy = height / 2.0
        val c = cos(angle)
        val s = sin(angle)
        return doubleArrayOf(c, -s, cx + x - c * cx + s * cy,
            s, c, cy + y - s * cx - c * cy, 0.0, 0.0, 1.0)
    }

    fun validate(m: DoubleArray, width: Int, height: Int, cumulative: Boolean, frame: Int) {
        val corners = listOf(Pair(0.0, 0.0), Pair(width - 1.0, 0.0),
            Pair(width - 1.0, height - 1.0), Pair(0.0, height - 1.0))
        var sign = 0.0
        val mapped = corners.map { (x, y) ->
            val d = m[6] * x + m[7] * y + m[8]
            require(d.isFinite() && abs(d) >= 1e-6 && (sign == 0.0 || sign * d > 0)) { "Frame $frame: invalid homography perspective" }
            sign = d
            val p = map(m, x, y)
            require(p.first.isFinite() && p.second.isFinite() &&
                (cumulative || hypot(p.first - x, p.second - y) <= hypot(width.toDouble(), height.toDouble()))) {
                "Frame $frame: implausible homography displacement"
            }
            p
        }
        var area = 0.0
        for (i in mapped.indices) {
            val a = mapped[i]
            val b = mapped[(i + 1) % 4]
            val c = mapped[(i + 2) % 4]
            require((b.first - a.first) * (c.second - b.second) - (b.second - a.second) * (c.first - b.first) > 0) { "Frame $frame: invalid homography shape" }
            area += a.first * b.second - a.second * b.first
        }
        area /= 2.0
        val original = (width - 1.0) * (height - 1.0)
        require(area >= original * (if (cumulative) 1e-6 else 0.25) && (cumulative || area <= original * 4.0)) { "Frame $frame: implausible homography scale" }
    }

    fun crop(transforms: List<DoubleArray>, width: Int, height: Int): Double {
        fun inside(m: DoubleArray, zoom: Double): Boolean {
            val cx = width / 2.0
            val cy = height / 2.0
            val inverse = inverse(multiply(doubleArrayOf(zoom, 0.0, cx * (1 - zoom), 0.0, zoom, cy * (1 - zoom), 0.0, 0.0, 1.0), m))
            var sign = 0.0
            return listOf(Pair(0.0, 0.0), Pair(width - 1.0, 0.0), Pair(width - 1.0, height - 1.0), Pair(0.0, height - 1.0)).all { (x, y) ->
                val d = inverse[6] * x + inverse[7] * y + inverse[8]
                if (!d.isFinite() || abs(d) < 1e-9 || (sign != 0.0 && sign * d <= 0)) false
                else {
                    sign = d
                    val p = map(inverse, x, y)
                    p.first >= -1e-5 && p.second >= -1e-5 && p.first <= width - 1.0 + 1e-5 && p.second <= height - 1.0 + 1e-5
                }
            }
        }
        var required = 1.0
        for (transform in transforms) {
            if (inside(transform, 1.0)) continue
            var high = 1.05
            while (high < 32.0 && !inside(transform, high)) high = minOf(high * 1.5, 32.0)
            require(inside(transform, high)) { "Camera correction is too large to crop" }
            var low = 1.0
            repeat(40) {
                val middle = (low + high) / 2
                if (inside(transform, middle)) high = middle else low = middle
            }
            required = max(required, high)
        }
        return required * 1.002 - 1.0
    }
}
