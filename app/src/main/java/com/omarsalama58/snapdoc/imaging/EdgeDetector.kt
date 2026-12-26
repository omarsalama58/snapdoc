package com.omarsalama58.snapdoc.imaging

import android.graphics.Bitmap
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfInt
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Result of document boundary detection.
 * [corners] holds 8 normalized coordinates (0..1): TL, TR, BR, BL.
 * [confidence] is 0..1 indicating how strongly the quad separates document from background.
 */
data class Detection(val corners: FloatArray, val confidence: Float)

/**
 * Finds the four corners of a document (or ID card) in a photo or live camera frame.
 *
 * Pipeline:
 * 1. Edge-preserving smoothing (bilateral/median) + morphological closing to suppress text and background texture.
 * 2. True CIE Lab perceptual color conversion (L in 0..100, a/b centered at 0) + signed Sobel gradients.
 * 3. Diverse candidate generators:
 *    - Median-adaptive multi-channel Canny contours (with text-suppressed gray + chroma).
 *    - HoughLinesP perspective line-clustering (handles shadows, rounded corners, fingers on an edge).
 *    - Border-ring perceptual color distance (Mahalanobis + Euclidean ΔE) across 4-, 3-, and 2-side rings.
 *    - Illumination-normalized Otsu (handles strong cast shadows across white paper).
 *    - Signed-edge inward sweep seeds.
 * 4. Signed directional Lab transition + Sobel gradient alignment scoring + interior/exterior separation check.
 * 5. Multi-stage edge snapping refinement and safe border extension (no blind aspect-ratio snapping).
 */
object EdgeDetector {

    private val ready: Boolean by lazy {
        try {
            OpenCVLoader.initLocal()
        } catch (e: Throwable) {
            false
        }
    }

    // ------------------------------------------------------------------ image & gradient buffers

    private class LabGradImg(
        val w: Int,
        val h: Int,
        /** True CIE Lab: L in [0,100], a in [-128,127], b in [-128,127], packed RGB-style (3 floats/px). */
        val lab: FloatArray,
        /** Signed Sobel gradients on text-suppressed grayscale. */
        val gx: FloatArray,
        val gy: FloatArray
    ) {
        fun sampleLab(x: Double, y: Double, out: FloatArray) {
            val xx = x.coerceIn(0.0, (w - 1).toDouble())
            val yy = y.coerceIn(0.0, (h - 1).toDouble())
            val x0 = xx.toInt()
            val y0 = yy.toInt()
            val x1 = min(x0 + 1, w - 1)
            val y1 = min(y0 + 1, h - 1)
            val fx = (xx - x0).toFloat()
            val fy = (yy - y0).toFloat()
            val i00 = (y0 * w + x0) * 3
            val i10 = (y0 * w + x1) * 3
            val i01 = (y1 * w + x0) * 3
            val i11 = (y1 * w + x1) * 3
            for (c in 0..2) {
                val top = lab[i00 + c] * (1f - fx) + lab[i10 + c] * fx
                val bot = lab[i01 + c] * (1f - fx) + lab[i11 + c] * fx
                out[c] = top * (1f - fy) + bot * fy
            }
        }

        fun sampleGradAlign(x: Double, y: Double, nx: Double, ny: Double): Double {
            val xi = x.roundToInt().coerceIn(0, w - 1)
            val yi = y.roundToInt().coerceIn(0, h - 1)
            val idx = yi * w + xi
            return abs(gx[idx] * nx + gy[idx] * ny)
        }
    }

    // ------------------------------------------------------------------ geometry helpers

    /** Clockwise TL, TR, BR, BL as [x0,y0,x1,y1,x2,y2,x3,y3]. */
    private fun order(q: DoubleArray): DoubleArray {
        val cx = (q[0] + q[2] + q[4] + q[6]) * 0.25
        val cy = (q[1] + q[3] + q[5] + q[7]) * 0.25
        val idx = (0..3).sortedBy { atan2(q[2 * it + 1] - cy, q[2 * it] - cx) }
        var start = 0
        var best = Double.MAX_VALUE
        for (k in 0..3) {
            val i = idx[k]
            val s = q[2 * i] + q[2 * i + 1]
            if (s < best) {
                best = s
                start = k
            }
        }
        val out = DoubleArray(8)
        for (k in 0..3) {
            val i = idx[(start + k) % 4]
            out[2 * k] = q[2 * i]
            out[2 * k + 1] = q[2 * i + 1]
        }
        return out
    }

    private fun area(q: DoubleArray): Double {
        var a = 0.0
        for (i in 0..3) {
            val j = (i + 1) % 4
            a += q[2 * i] * q[2 * j + 1] - q[2 * j] * q[2 * i + 1]
        }
        return abs(a) * 0.5
    }

    private fun isConvexAndValid(q: DoubleArray, w: Int, h: Int, minAngleDeg: Double = 32.0): Boolean {
        var pos = 0
        var neg = 0
        val minSide = 0.06 * min(w, h)
        val minCos = cos(Math.toRadians(180.0 - minAngleDeg)) // negative
        val maxCos = cos(Math.toRadians(minAngleDeg))         // positive
        for (i in 0..3) {
            val p = (i + 3) % 4
            val n = (i + 1) % 4
            val ax = q[2 * i] - q[2 * p]
            val ay = q[2 * i + 1] - q[2 * p + 1]
            val bx = q[2 * n] - q[2 * i]
            val by = q[2 * n + 1] - q[2 * i + 1]
            val la = hypot(ax, ay)
            val lb = hypot(bx, by)
            if (la < minSide || lb < minSide) return false
            val cr = ax * by - ay * bx
            if (cr > 1e-3) pos++ else if (cr < -1e-3) neg++
            // Interior angle between vectors (p->i flipped) and (i->n)
            val dot = (-ax * bx - ay * by) / (la * lb)
            if (dot < minCos || dot > maxCos) return false
        }
        return (pos == 4 || neg == 4)
    }

    private fun rectness(q: DoubleArray): Double {
        var m = 0.0
        for (i in 0..3) {
            val p = (i + 3) % 4
            val n = (i + 1) % 4
            val ax = q[2 * i] - q[2 * p]
            val ay = q[2 * i + 1] - q[2 * p + 1]
            val bx = q[2 * n] - q[2 * i]
            val by = q[2 * n + 1] - q[2 * i + 1]
            val c = abs(ax * bx + ay * by) / (hypot(ax, ay) * hypot(bx, by) + 1e-6)
            if (c > m) m = c
        }
        return max(0.0, 1.0 - m * 1.1)
    }

    private fun percentile(v: DoubleArray, p: Double): Double {
        if (v.isEmpty()) return 0.0
        val s = v.sortedArray()
        return s[((s.size - 1) * p).toInt().coerceIn(0, s.lastIndex)]
    }

    private fun medianInPlace(v: DoubleArray, count: Int): Double {
        if (count <= 0) return 0.0
        val s = v.copyOf(count)
        s.sort()
        return if (count % 2 == 1) s[count / 2] else 0.5 * (s[count / 2 - 1] + s[count / 2])
    }

    private fun outwardNormal(q: DoubleArray, i: Int): DoubleArray {
        val n = (i + 1) % 4
        val dx = q[2 * n] - q[2 * i]
        val dy = q[2 * n + 1] - q[2 * i + 1]
        var nx = -dy
        var ny = dx
        val len = hypot(nx, ny) + 1e-9
        nx /= len
        ny /= len
        val cx = (q[0] + q[2] + q[4] + q[6]) * 0.25
        val cy = (q[1] + q[3] + q[5] + q[7]) * 0.25
        val mx = (q[2 * i] + q[2 * n]) * 0.5
        val my = (q[2 * i + 1] + q[2 * n + 1]) * 0.5
        if (nx * (mx - cx) + ny * (my - cy) < 0) {
            nx = -nx
            ny = -ny
        }
        return doubleArrayOf(nx, ny)
    }

    private fun insideConvex(q: DoubleArray, px: Double, py: Double): Boolean {
        var pos = 0
        var neg = 0
        for (i in 0..3) {
            val j = (i + 1) % 4
            val cr = (q[2 * j] - q[2 * i]) * (py - q[2 * i + 1]) - (q[2 * j + 1] - q[2 * i + 1]) * (px - q[2 * i])
            if (cr > 0) pos++ else if (cr < 0) neg++
        }
        return pos == 0 || neg == 0
    }

    private fun contains(outer: DoubleArray, inner: DoubleArray, tol: Double): Boolean {
        for (k in 0..3) {
            val px = inner[2 * k]
            val py = inner[2 * k + 1]
            var minD = Double.MAX_VALUE
            for (i in 0..3) {
                val n = (i + 1) % 4
                val ax = outer[2 * i]
                val ay = outer[2 * i + 1]
                val bx = outer[2 * n]
                val by = outer[2 * n + 1]
                val len = hypot(bx - ax, by - ay) + 1e-9
                val d = ((bx - ax) * (py - ay) - (by - ay) * (px - ax)) / len
                if (d < minD) minD = d
            }
            if (minD < -tol) return false
        }
        return true
    }

    private fun isOnBorder(ax: Double, ay: Double, bx: Double, by: Double, w: Int, h: Int): Boolean {
        val m = 4.0
        return (ax < m && bx < m) || (ay < m && by < m) ||
            (ax > w - 1 - m && bx > w - 1 - m) || (ay > h - 1 - m && by > h - 1 - m)
    }

    // ------------------------------------------------------------------ directional edge scoring

    /**
     * Scores how strongly a line segment separates two regions with a *consistent* Lab color/luminance
     * transition direction, supported by aligned Sobel gradient energy.
     *
     * Unlike unsigned magnitude differences, textured backgrounds and text lines flip sign constantly
     * and cancel out, while real paper borders maintain consistent polarity along the side.
     */
    private fun sideDiff(
        img: LabGradImg,
        ax: Double, ay: Double, bx: Double, by: Double,
        nx: Double, ny: Double,
        offset: Double,
        angleDeg: Double,
        sampleCount: Int = 0
    ): Double {
        val len = hypot(bx - ax, by - ay)
        if (len < 6.0) return 0.0
        val mx = (ax + bx) * 0.5
        val my = (ay + by) * 0.5
        val dx = (bx - ax) / len
        val dy = (by - ay) / len
        val th = Math.toRadians(angleDeg)
        val c = cos(th)
        val s = sin(th)
        val d2x = c * dx - s * dy
        val d2y = s * dx + c * dy
        var n2x = -d2y
        var n2y = d2x
        if (n2x * nx + n2y * ny < 0) {
            n2x = -n2x
            n2y = -n2y
        }
        val count = if (sampleCount > 0) sampleCount else max(22, min(44, (len / 4.0).toInt()))
        val dL = DoubleArray(count)
        val dA = DoubleArray(count)
        val dB = DoubleArray(count)
        val gArr = DoubleArray(count)
        val pin1 = FloatArray(3)
        val pin2 = FloatArray(3)
        val pout1 = FloatArray(3)
        val pout2 = FloatArray(3)
        val baseX = mx + n2x * offset
        val baseY = my + n2y * offset
        val near = 3.0
        val far = 6.5

        var valid = 0
        for (i in 0 until count) {
            val t = (-0.43 + 0.86 * i / (count - 1)) * len
            val px = baseX + d2x * t
            val py = baseY + d2y * t
            if (px < -1 || py < -1 || px > img.w || py > img.h) continue
            img.sampleLab(px - n2x * near, py - n2y * near, pin1)
            img.sampleLab(px - n2x * far, py - n2y * far, pin2)
            img.sampleLab(px + n2x * near, py + n2y * near, pout1)
            img.sampleLab(px + n2x * far, py + n2y * far, pout2)
            dL[valid] = 0.5 * (pout1[0] + pout2[0] - pin1[0] - pin2[0])
            dA[valid] = 0.5 * (pout1[1] + pout2[1] - pin1[1] - pin2[1])
            dB[valid] = 0.5 * (pout1[2] + pout2[2] - pin1[2] - pin2[2])
            gArr[valid] = img.sampleGradAlign(px, py, n2x, n2y)
            valid++
        }
        if (valid < max(8, count / 3)) return 0.0

        // Robust median transition vector (tolerates thumb/shadow covering up to ~40% of edge)
        val medL = medianInPlace(dL, valid)
        val medA = medianInPlace(dA, valid)
        val medB = medianInPlace(dB, valid)
        val medMag = sqrt(medL * medL + medA * medA + medB * medB)
        if (medMag < 1.2) return 0.0

        val uL = medL / medMag
        val uA = medA / medMag
        val uB = medB / medMag

        var posSum = 0.0
        var consistent = 0
        val projs = DoubleArray(valid)
        var gSum = 0.0
        for (i in 0 until valid) {
            val proj = dL[i] * uL + dA[i] * uA + dB[i] * uB
            val clamped = when {
                proj > 34.0 -> 34.0
                proj < 0.0 -> 0.5 * proj // penalize polarity reversals (text/stripes)
                else -> proj
            }
            projs[i] = clamped
            posSum += clamped
            if (proj > 2.8) consistent++
            gSum += min(gArr[i], 85.0)
        }
        val avgProj = max(0.0, posSum / valid)
        val p30 = max(0.0, percentile(projs, 0.30))
        val consistency = consistent.toDouble() / valid
        val polarityScore = (0.55 * avgProj + 0.45 * p30) * (0.35 + 0.65 * consistency)
        val gradScore = min((gSum / valid) * 0.22, 14.0)
        return polarityScore + gradScore * (0.3 + 0.7 * consistency)
    }

    private fun sideScores(q: DoubleArray, img: LabGradImg): DoubleArray = DoubleArray(4) { i ->
        val n = (i + 1) % 4
        val ax = q[2 * i]
        val ay = q[2 * i + 1]
        val bx = q[2 * n]
        val by = q[2 * n + 1]
        val nv = outwardNormal(q, i)
        val v = sideDiff(img, ax, ay, bx, by, nv[0], nv[1], 0.0, 0.0)
        if (isOnBorder(ax, ay, bx, by, img.w, img.h)) max(v, 7.5) else v
    }

    private fun support(q: DoubleArray, img: LabGradImg): Double {
        val s = sideScores(q, img)
        return 0.55 * s.average() + 0.45 * s.min()
    }

    /**
     * Measures true region separation between document interior and surrounding background band
     * (sides that touch the photo edge are skipped). Rewards clean paper sitting on distinct desk/surface.
     */
    private fun regionContrast(q: DoubleArray, img: LabGradImg): Double {
        val cx = (q[0] + q[2] + q[4] + q[6]) * 0.25
        val cy = (q[1] + q[3] + q[5] + q[7]) * 0.25
        val inSum = DoubleArray(3)
        var inN = 0
        val outSum = DoubleArray(3)
        var outN = 0

        // Sample interior grid (shrunk slightly from corners to avoid edge bleed)
        val steps = 10
        for (iy in 1 until steps) {
            val v = iy.toDouble() / steps
            for (ix in 1 until steps) {
                val u = ix.toDouble() / steps
                val topX = q[0] * (1 - u) + q[2] * u
                val topY = q[1] * (1 - u) + q[3] * u
                val botX = q[6] * (1 - u) + q[4] * u
                val botY = q[7] * (1 - u) + q[5] * u
                val px = topX * (1 - v) + botX * v
                val py = topY * (1 - v) + botY * v
                val sx = cx + (px - cx) * 0.80
                val sy = cy + (py - cy) * 0.80
                val xi = sx.toInt().coerceIn(0, img.w - 1)
                val yi = sy.toInt().coerceIn(0, img.h - 1)
                val k = (yi * img.w + xi) * 3
                inSum[0] += img.lab[k]
                inSum[1] += img.lab[k + 1]
                inSum[2] += img.lab[k + 2]
                inN++
            }
        }
        // Sample exterior strip right outside each non-border side
        val tmp = FloatArray(3)
        for (i in 0..3) {
            val n = (i + 1) % 4
            val ax = q[2 * i]
            val ay = q[2 * i + 1]
            val bx = q[2 * n]
            val by = q[2 * n + 1]
            if (isOnBorder(ax, ay, bx, by, img.w, img.h)) continue
            val nv = outwardNormal(q, i)
            for (k in 1..8) {
                val t = 0.1 + 0.8 * (k - 1) / 7.0
                val px = ax + (bx - ax) * t + nv[0] * 10.0
                val py = ay + (by - ay) * t + nv[1] * 10.0
                if (px < 0 || py < 0 || px >= img.w || py >= img.h) continue
                img.sampleLab(px, py, tmp)
                outSum[0] += tmp[0]
                outSum[1] += tmp[1]
                outSum[2] += tmp[2]
                outN++
            }
        }
        if (inN == 0 || outN < 4) return 0.0
        val dl = inSum[0] / inN - outSum[0] / outN
        val da = inSum[1] / inN - outSum[1] / outN
        val db = inSum[2] / inN - outSum[2] / outN
        return min(sqrt(dl * dl + da * da + db * db), 40.0)
    }

    // ------------------------------------------------------------------ snapping & safe border extension

    private fun refine(
        q0: DoubleArray,
        img: LabGradImg,
        w: Int,
        h: Int,
        lo: Double,
        hi: Double,
        angs: DoubleArray,
        step: Double = 1.5
    ): DoubleArray {
        val q = order(q0)
        val lineP = Array(4) { DoubleArray(2) }
        val lineD = Array(4) { DoubleArray(2) }
        for (i in 0..3) {
            val n = (i + 1) % 4
            val ax = q[2 * i]
            val ay = q[2 * i + 1]
            val bx = q[2 * n]
            val by = q[2 * n + 1]
            val len = hypot(bx - ax, by - ay)
            if (len < 6.0) return q
            val dx = (bx - ax) / len
            val dy = (by - ay) / len
            val nv = outwardNormal(q, i)
            val opp = (i + 2) % 4
            val span = hypot(q[2 * opp] - q[2 * n], q[2 * opp + 1] - q[2 * n + 1])
            var bestScore = -1.0
            var bestO = 0.0
            var bestA = 0.0
            var o = lo * span
            val oEnd = hi * span
            while (o <= oEnd) {
                for (ang in angs) {
                    var sc = sideDiff(img, ax, ay, bx, by, nv[0], nv[1], o, ang, sampleCount = 24)
                    // Gentle preference to stay near the proposed edge (and slightly outward over inward text lines)
                    val penalty = if (o < 0) 0.14 * min(1.0, -o / (abs(lo) * span + 1e-6))
                    else 0.06 * min(1.0, o / (abs(hi) * span + 1e-6))
                    sc *= (1.0 - penalty)
                    if (sc > bestScore) {
                        bestScore = sc
                        bestO = o
                        bestA = ang
                    }
                }
                o += step
            }
            val th = Math.toRadians(bestA)
            val c = cos(th)
            val s = sin(th)
            val d2x = c * dx - s * dy
            val d2y = s * dx + c * dy
            var n2x = -d2y
            var n2y = d2x
            if (n2x * nv[0] + n2y * nv[1] < 0) {
                n2x = -n2x
                n2y = -n2y
            }
            lineP[i][0] = (ax + bx) * 0.5 + n2x * bestO
            lineP[i][1] = (ay + by) * 0.5 + n2y * bestO
            lineD[i][0] = d2x
            lineD[i][1] = d2y
        }
        val out = DoubleArray(8)
        for (i in 0..3) {
            val p = (i + 3) % 4
            val a11 = lineD[p][0]
            val a12 = -lineD[i][0]
            val a21 = lineD[p][1]
            val a22 = -lineD[i][1]
            val det = a11 * a22 - a12 * a21
            if (abs(det) < 1e-6) return q
            val rx = lineP[i][0] - lineP[p][0]
            val ry = lineP[i][1] - lineP[p][1]
            val t = (rx * a22 - a12 * ry) / det
            out[2 * i] = (lineP[p][0] + lineD[p][0] * t).coerceIn(0.0, (w - 1).toDouble())
            out[2 * i + 1] = (lineP[p][1] + lineD[p][1] * t).coerceIn(0.0, (h - 1).toDouble())
        }
        val a0 = area(q)
        val a1 = area(out)
        if (a0 < 1.0 || a1 < 0.72 * a0 || a1 > 1.85 * a0) return q
        if (!isConvexAndValid(out, w, h, 28.0)) return q
        return order(out)
    }

    /**
     * Extends a side to the photo edge ONLY when the strip between that side and the photo border
     * is clearly part of the document interior (NOT the background) and the side edge itself is weak.
     */
    private fun extendToBorderSafe(q0: DoubleArray, img: LabGradImg): DoubleArray {
        val q = q0.copyOf()
        val w = img.w
        val h = img.h
        fun bandMean(x0: Double, x1: Double, y0: Double, y1: Double): DoubleArray? {
            val a = max(0, x0.toInt())
            val b = min(w, x1.toInt())
            val c = max(0, y0.toInt())
            val d = min(h, y1.toInt())
            if (b - a < 2 || d - c < 2) return null
            val sum = DoubleArray(3)
            var n = 0
            for (y in c until d) for (x in a until b) {
                val k = (y * w + x) * 3
                sum[0] += img.lab[k]
                sum[1] += img.lab[k + 1]
                sum[2] += img.lab[k + 2]
                n++
            }
            return DoubleArray(3) { sum[it] / n }
        }

        fun dist(a: DoubleArray, b: DoubleArray) =
            sqrt((a[0] - b[0]) * (a[0] - b[0]) + (a[1] - b[1]) * (a[1] - b[1]) + (a[2] - b[2]) * (a[2] - b[2]))

        val curScores = sideScores(q, img)
        val xs = doubleArrayOf(q[0], q[2], q[4], q[6])
        val ys = doubleArrayOf(q[1], q[3], q[5], q[7])
        val l = min(xs[0], xs[3])
        val r = max(xs[1], xs[2])
        val t = min(ys[0], ys[1])
        val b = max(ys[2], ys[3])
        val mx0 = l + 0.15 * (r - l)
        val mx1 = r - 0.15 * (r - l)
        val my0 = t + 0.15 * (b - t)
        val my1 = b - 0.15 * (b - t)
        val inner = bandMean(l + 0.25 * (r - l), r - 0.25 * (r - l), t + 0.25 * (b - t), b - 0.25 * (b - t)) ?: return q
        val refs = HashMap<Char, DoubleArray>()
        if (l > 0.08 * w) bandMean(l - 12.0, l - 3.0, my0, my1)?.let { refs['l'] = it }
        if (w - r > 0.08 * w) bandMean(r + 3.0, r + 12.0, my0, my1)?.let { refs['r'] = it }
        if (t > 0.08 * h) bandMean(mx0, mx1, t - 12.0, t - 3.0)?.let { refs['t'] = it }
        if (h - b > 0.08 * h) bandMean(mx0, mx1, b + 3.0, b + 12.0)?.let { refs['b'] = it }

        fun shouldExtend(side: Char, strip: DoubleArray?, sideScore: Double): Boolean {
            if (strip == null || sideScore > 9.0) return false
            val others = refs.filter { it.key != side }.values.toList()
            if (others.isEmpty()) return false
            val bg = DoubleArray(3) { k ->
                val v = others.map { it[k] }.sorted()
                if (v.size % 2 == 1) v[v.size / 2] else 0.5 * (v[v.size / 2 - 1] + v[v.size / 2])
            }
            val db = dist(strip, bg)
            val di = dist(strip, inner)
            return db > 10.0 && di < 7.0 && di < 0.45 * db
        }

        val maxGap = 0.12
        // Top side = index 0, Right = 1, Bottom = 2, Left = 3
        if (4 < l && max(xs[0], xs[3]) < maxGap * w && shouldExtend('l', bandMean(0.0, l - 1, my0, my1), curScores[3])) {
            q[0] = 0.0; q[6] = 0.0
        }
        if (4 < w - 1 - r && w - 1 - min(xs[1], xs[2]) < maxGap * w && shouldExtend('r', bandMean(r + 1, w.toDouble(), my0, my1), curScores[1])) {
            q[2] = (w - 1).toDouble(); q[4] = (w - 1).toDouble()
        }
        if (4 < t && max(ys[0], ys[1]) < maxGap * h && shouldExtend('t', bandMean(mx0, mx1, 0.0, t - 1), curScores[0])) {
            q[1] = 0.0; q[3] = 0.0
        }
        if (4 < h - 1 - b && h - 1 - min(ys[2], ys[3]) < maxGap * h && shouldExtend('b', bandMean(mx0, mx1, b + 1, h.toDouble()), curScores[2])) {
            q[5] = (h - 1).toDouble(); q[7] = (h - 1).toDouble()
        }
        return q
    }

    // ------------------------------------------------------------------ candidate helpers

    /** Robust hole filler: pads mask with a zero border so floodFill ALWAYS works even if (0,0) is foreground. */
    private fun fillHoles(m: Mat) {
        val padded = Mat()
        Core.copyMakeBorder(m, padded, 1, 1, 1, 1, Core.BORDER_CONSTANT, Scalar(0.0))
        val ff = padded.clone()
        val mask = Mat.zeros(padded.rows() + 2, padded.cols() + 2, CvType.CV_8UC1)
        Imgproc.floodFill(ff, mask, Point(0.0, 0.0), Scalar(255.0))
        Core.bitwise_not(ff, ff)
        Core.bitwise_or(padded, ff, padded)
        val inner = padded.submat(1, m.rows() + 1, 1, m.cols() + 1)
        inner.copyTo(m)
        inner.release()
        padded.release()
        ff.release()
        mask.release()
    }

    /**
     * Fits a quadrilateral to a contour. Prefers a clean 4-point approxPolyDP on the convex hull;
     * when that fails (e.g. rounded ID corners or thumb notch), falls back to the 4 extreme corners
     * fitted to the hull before trying minAreaRect.
     */
    private fun quadOfContour(c: MatOfPoint, w: Int, h: Int): DoubleArray? {
        val hullIdx = MatOfInt()
        Imgproc.convexHull(c, hullIdx)
        val pts = c.toArray()
        val hp = hullIdx.toArray().map { pts[it] }
        hullIdx.release()
        if (hp.size < 4) return null
        val hull = MatOfPoint2f(*hp.toTypedArray())
        val peri = Imgproc.arcLength(hull, true)
        var result: DoubleArray? = null
        for (eps in doubleArrayOf(0.015, 0.02, 0.03, 0.04, 0.055, 0.075, 0.10)) {
            val ap = MatOfPoint2f()
            Imgproc.approxPolyDP(hull, ap, eps * peri, true)
            val n = ap.rows()
            val arr = ap.toArray()
            ap.release()
            if (n == 4) {
                val cand = DoubleArray(8) { if (it % 2 == 0) arr[it / 2].x else arr[it / 2].y }
                if (isConvexAndValid(order(cand), w, h, 30.0)) {
                    result = cand
                    break
                }
            }
            if (n < 4) break
        }
        if (result == null) {
            val rect = Imgproc.minAreaRect(hull)
            val corners = Array(4) { Point() }
            rect.points(corners)
            result = DoubleArray(8) {
                val v = if (it % 2 == 0) corners[it / 2].x else corners[it / 2].y
                v.coerceIn(0.0, if (it % 2 == 0) (w - 1).toDouble() else (h - 1).toDouble())
            }
        }
        hull.release()
        return result
    }

    private fun largestQuad(mask: Mat, minArea: Double, w: Int, h: Int): DoubleArray? {
        val contours = ArrayList<MatOfPoint>()
        val hier = Mat()
        Imgproc.findContours(mask, contours, hier, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
        hier.release()
        var best: MatOfPoint? = null
        var bestA = 0.0
        for (c in contours) {
            val a = Imgproc.contourArea(c)
            if (a > bestA) {
                bestA = a
                best = c
            }
        }
        val out = if (best != null && bestA >= minArea && bestA <= 0.985 * w * h) {
            quadOfContour(best, w, h)
        } else null
        contours.forEach { it.release() }
        return out
    }

    private fun medianGrayValue(gray: Mat): Double {
        val buf = ByteArray(gray.rows() * gray.cols())
        gray.get(0, 0, buf)
        val hist = IntArray(256)
        for (b in buf) hist[b.toInt() and 0xFF]++
        val half = buf.size / 2
        var acc = 0
        for (i in 0..255) {
            acc += hist[i]
            if (acc >= half) return i.toDouble()
        }
        return 128.0
    }

    // ------------------------------------------------------------------ candidate generators

    private fun morphCannyCandidates(
        closedBgr: Mat,
        smoothBgr: Mat,
        w: Int,
        h: Int,
        track: (Mat) -> Mat,
        outEdgeUnion: Mat
    ): List<DoubleArray> {
        val out = ArrayList<DoubleArray>()
        val closedGray = track(Mat())
        Imgproc.cvtColor(closedBgr, closedGray, Imgproc.COLOR_BGR2GRAY)

        val closedLab = track(Mat())
        Imgproc.cvtColor(closedBgr, closedLab, Imgproc.COLOR_BGR2Lab)
        val labParts = ArrayList<Mat>()
        Core.split(closedLab, labParts)
        labParts.forEach { track(it) }

        val bgrParts = ArrayList<Mat>()
        Core.split(smoothBgr, bgrParts)
        bgrParts.forEach { track(it) }

        val k3 = track(Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0)))
        val k5 = track(Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(5.0, 5.0)))

        val med = medianGrayValue(closedGray)
        val autoLo = max(12.0, min(55.0, 0.45 * med))
        val autoHi = max(36.0, min(140.0, 1.15 * med))

        // 1) Text-suppressed grayscale Canny at two sensitivities
        val grayEdgeSets = listOf(12.0 to 36.0, autoLo to autoHi, 26.0 to 78.0)
        for ((lo, hi) in grayEdgeSets) {
            val e = track(Mat())
            Imgproc.Canny(closedGray, e, lo, hi)
            Core.bitwise_or(outEdgeUnion, e, outEdgeUnion)
            val closedE = track(Mat())
            Imgproc.dilate(e, closedE, k3, Point(-1.0, -1.0), 1)
            Imgproc.morphologyEx(closedE, closedE, Imgproc.MORPH_CLOSE, k5)
            extractContourQuads(closedE, w, h, out, track)
        }

        // 2) Chroma + BGR edges (great for colored cards/documents on grey/white/wooden desks)
        val chromaEdges = track(Mat.zeros(h, w, CvType.CV_8UC1))
        val tmp = track(Mat())
        for (c in listOf(labParts[1], labParts[2])) {
            Imgproc.Canny(c, tmp, 10.0, 32.0)
            Core.bitwise_or(chromaEdges, tmp, chromaEdges)
        }
        Core.bitwise_or(outEdgeUnion, chromaEdges, outEdgeUnion)
        val bgrEdges = track(Mat.zeros(h, w, CvType.CV_8UC1))
        for (c in bgrParts) {
            Imgproc.Canny(c, tmp, 22.0, 68.0)
            Core.bitwise_or(bgrEdges, tmp, bgrEdges)
        }
        for (e in listOf(chromaEdges, bgrEdges)) {
            val ce = track(Mat())
            Imgproc.dilate(e, ce, k3, Point(-1.0, -1.0), 1)
            Imgproc.morphologyEx(ce, ce, Imgproc.MORPH_CLOSE, k5)
            extractContourQuads(ce, w, h, out, track)
        }
        return out
    }

    private fun extractContourQuads(edges: Mat, w: Int, h: Int, out: MutableList<DoubleArray>, track: (Mat) -> Mat) {
        val contours = ArrayList<MatOfPoint>()
        val hier = track(Mat())
        Imgproc.findContours(edges, contours, hier, Imgproc.RETR_LIST, Imgproc.CHAIN_APPROX_SIMPLE)
        val minA = 0.09 * w * h
        val maxA = 0.98 * w * h
        val top = contours
            .map { Pair(Imgproc.contourArea(it), it) }
            .filter { it.first in minA..maxA }
            .sortedByDescending { it.first }
            .take(6)
        for ((_, c) in top) {
            quadOfContour(c, w, h)?.let { out.add(it) }
        }
        contours.forEach { it.release() }
    }

    private class SegLine(val nx: Double, val ny: Double, val d: Double, val theta: Double, var weight: Double)

    /**
     * Extracts perspective-accurate quadrilaterals by clustering straight line segments found with
     * HoughLinesP into two dominant orthogonal-ish families and intersecting opposing pairs.
     */
    private fun houghQuadCandidates(edgeMap: Mat, w: Int, h: Int, track: (Mat) -> Mat): List<DoubleArray> {
        val linesMat = track(Mat())
        val minDim = min(w, h).toDouble()
        val thresh = max(28, (0.09 * minDim).roundToInt())
        val minLen = 0.14 * minDim
        val maxGap = 0.07 * minDim
        Imgproc.HoughLinesP(edgeMap, linesMat, 1.0, PI / 180.0, thresh, minLen, maxGap)
        if (linesMat.rows() < 4) return emptyList()

        val segs = ArrayList<SegLine>()
        val buf = IntArray(4)
        for (i in 0 until linesMat.rows()) {
            linesMat.get(i, 0, buf)
            val x1 = buf[0].toDouble()
            val y1 = buf[1].toDouble()
            val x2 = buf[2].toDouble()
            val y2 = buf[3].toDouble()
            val dx = x2 - x1
            val dy = y2 - y1
            val len = hypot(dx, dy)
            if (len < minLen) continue
            // Normal perpendicular to segment, canonicalized to [0, PI)
            var nx = -dy / len
            var ny = dx / len
            if (nx < 0 || (abs(nx) < 1e-6 && ny < 0)) {
                nx = -nx
                ny = -ny
            }
            var theta = atan2(ny, nx)
            if (theta < 0) theta += PI
            val d = nx * 0.5 * (x1 + x2) + ny * 0.5 * (y1 + y2)
            segs.add(SegLine(nx, ny, d, theta, len))
        }
        if (segs.size < 4) return emptyList()
        segs.sortByDescending { it.weight }
        val top = segs.take(48)

        // Build circular weighted angle histogram (36 bins of 5 degrees)
        val bins = 36
        val hist = DoubleArray(bins)
        for (s in top) {
            val b = ((s.theta / PI) * bins).toInt().coerceIn(0, bins - 1)
            hist[b] += s.weight
        }
        // Smooth histogram circularly
        val sh = DoubleArray(bins) { i ->
            hist[(i + bins - 1) % bins] * 0.5 + hist[i] + hist[(i + 1) % bins] * 0.5
        }
        val peak1 = (0 until bins).maxByOrNull { sh[it] } ?: return emptyList()
        val ang1 = (peak1 + 0.5) * PI / bins

        fun circDiff(a: Double, b: Double): Double {
            val diff = abs(a - b) % PI
            return min(diff, PI - diff)
        }

        // Peak2 must be at least 42 degrees away (perspective skew can tilt right angles)
        val minSep = Math.toRadians(42.0)
        val peak2 = (0 until bins)
            .filter { circDiff((it + 0.5) * PI / bins, ang1) >= minSep }
            .maxByOrNull { sh[it] } ?: return emptyList()
        val ang2 = (peak2 + 0.5) * PI / bins

        val tolAng = Math.toRadians(28.0)
        val rawA = ArrayList<SegLine>()
        val rawB = ArrayList<SegLine>()
        for (s in top) {
            val da = circDiff(s.theta, ang1)
            val db = circDiff(s.theta, ang2)
            if (da <= tolAng && da <= db) rawA.add(s)
            else if (db <= tolAng) rawB.add(s)
        }
        if (rawA.size < 2 || rawB.size < 2) return emptyList()

        fun clusterLines(list: List<SegLine>, refAng: Double): List<SegLine> {
            // Align normals to reference direction so offsets d are comparable
            val refNx = cos(refAng)
            val refNy = sin(refAng)
            val aligned = list.map { s ->
                val flip = if (s.nx * refNx + s.ny * refNy < 0) -1.0 else 1.0
                SegLine(s.nx * flip, s.ny * flip, s.d * flip, s.theta, s.weight)
            }.sortedBy { it.d }
            val dTol = 0.045 * max(w, h)
            val clusters = ArrayList<SegLine>()
            for (s in aligned) {
                val last = clusters.lastOrNull()
                if (last != null && abs(s.d - last.d) < dTol) {
                    val tw = last.weight + s.weight
                    val nx = (last.nx * last.weight + s.nx * s.weight) / tw
                    val ny = (last.ny * last.weight + s.ny * s.weight) / tw
                    val nl = hypot(nx, ny) + 1e-9
                    val d = (last.d * last.weight + s.d * s.weight) / tw
                    clusters[clusters.lastIndex] = SegLine(nx / nl, ny / nl, d, last.theta, tw)
                } else {
                    clusters.add(SegLine(s.nx, s.ny, s.d, s.theta, s.weight))
                }
            }
            return clusters
        }

        val clA = clusterLines(rawA, ang1)
        val clB = clusterLines(rawB, ang2)
        if (clA.size < 2 || clB.size < 2) return emptyList()

        // Pick top outer/strong candidate lines on each side of image center
        val cx = w * 0.5
        val cy = h * 0.5
        fun pickPairs(cl: List<SegLine>): List<Pair<SegLine, SegLine>> {
            val mid = cl[0].nx * cx + cl[0].ny * cy
            val low = cl.filter { it.d < mid }.sortedByDescending { it.weight }.take(2)
            val high = cl.filter { it.d >= mid }.sortedByDescending { it.weight }.take(2)
            val pairs = ArrayList<Pair<SegLine, SegLine>>()
            for (l in low) for (r in high) {
                if (abs(r.d - l.d) > 0.16 * minDim) pairs.add(l to r)
            }
            return pairs
        }

        val pairsA = pickPairs(clA)
        val pairsB = pickPairs(clB)
        if (pairsA.isEmpty() || pairsB.isEmpty()) return emptyList()

        fun intersect(l1: SegLine, l2: SegLine): Point? {
            val det = l1.nx * l2.ny - l2.nx * l1.ny
            if (abs(det) < 0.25) return null
            val x = (l1.d * l2.ny - l2.d * l1.ny) / det
            val y = (l1.nx * l2.d - l2.nx * l1.d) / det
            val margin = 0.08 * max(w, h)
            if (x < -margin || x > w + margin || y < -margin || y > h + margin) return null
            return Point(x.coerceIn(0.0, (w - 1).toDouble()), y.coerceIn(0.0, (h - 1).toDouble()))
        }

        val out = ArrayList<DoubleArray>()
        val minArea = 0.10 * w * h
        val maxArea = 0.97 * w * h
        for ((a1, a2) in pairsA) {
            for ((b1, b2) in pairsB) {
                val p1 = intersect(a1, b1) ?: continue
                val p2 = intersect(a1, b2) ?: continue
                val p3 = intersect(a2, b2) ?: continue
                val p4 = intersect(a2, b1) ?: continue
                val q = order(doubleArrayOf(p1.x, p1.y, p2.x, p2.y, p3.x, p3.y, p4.x, p4.y))
                val qa = area(q)
                if (qa in minArea..maxArea && isConvexAndValid(q, w, h, 34.0)) {
                    out.add(q)
                }
            }
        }
        return out
    }

    /** Perceptual CIE Lab distance of every pixel from a subset of the photo's border ring. */
    private fun borderColorCandidates(
        img: LabGradImg,
        w: Int,
        h: Int,
        fast: Boolean,
        track: (Mat) -> Mat
    ): List<DoubleArray> {
        val k = track(Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(7.0, 7.0)))
        val out = ArrayList<DoubleArray>()
        val sideSets = if (fast) {
            arrayOf(intArrayOf(0, 1, 2, 3), intArrayOf(1, 2, 3), intArrayOf(0, 2, 3))
        } else {
            arrayOf(
                intArrayOf(0, 1, 2, 3),
                intArrayOf(1, 2, 3), intArrayOf(0, 2, 3), intArrayOf(0, 1, 3), intArrayOf(0, 1, 2),
                intArrayOf(0, 3), intArrayOf(0, 1), intArrayOf(1, 2), intArrayOf(2, 3)
            )
        }
        val b = max(3, (0.045 * min(w, h)).toInt())

        for ((si, sides) in sideSets.withIndex()) {
            val ring = ArrayList<Int>()
            for (y in 0 until h) {
                val inTop = 0 in sides && y < b
                val inBot = 2 in sides && y >= h - b
                for (x in 0 until w) {
                    val inLeft = 3 in sides && x < b
                    val inRight = 1 in sides && x >= w - b
                    if (inTop || inBot || inLeft || inRight) ring.add(y * w + x)
                }
            }
            if (ring.size < 25) continue

            // Iterative robust background color mean + covariance in CIE Lab
            var sample = ring.toIntArray()
            var mu = DoubleArray(3)
            var inv = Array(3) { DoubleArray(3) }

            fun computeStats(idx: IntArray) {
                mu = DoubleArray(3)
                for (p in idx) {
                    val o = p * 3
                    mu[0] += img.lab[o]
                    mu[1] += img.lab[o + 1]
                    mu[2] += img.lab[o + 2]
                }
                val invN = 1.0 / idx.size
                mu[0] *= invN; mu[1] *= invN; mu[2] *= invN
                val cov = Array(3) { DoubleArray(3) }
                for (p in idx) {
                    val o = p * 3
                    val v0 = img.lab[o] - mu[0]
                    val v1 = img.lab[o + 1] - mu[1]
                    val v2 = img.lab[o + 2] - mu[2]
                    cov[0][0] += v0 * v0; cov[0][1] += v0 * v1; cov[0][2] += v0 * v2
                    cov[1][1] += v1 * v1; cov[1][2] += v1 * v2; cov[2][2] += v2 * v2
                }
                val denom = max(1, idx.size - 1).toDouble()
                cov[0][0] = cov[0][0] / denom + 9.0
                cov[1][1] = cov[1][1] / denom + 9.0
                cov[2][2] = cov[2][2] / denom + 9.0
                cov[0][1] /= denom; cov[1][0] = cov[0][1]
                cov[0][2] /= denom; cov[2][0] = cov[0][2]
                cov[1][2] /= denom; cov[2][1] = cov[1][2]
                inv = invert3(cov)
            }

            fun mahaDist2(p: Int): Double {
                val o = p * 3
                val v0 = img.lab[o] - mu[0]
                val v1 = img.lab[o + 1] - mu[1]
                val v2 = img.lab[o + 2] - mu[2]
                return v0 * (inv[0][0] * v0 + inv[0][1] * v1 + inv[0][2] * v2) +
                    v1 * (inv[1][0] * v0 + inv[1][1] * v1 + inv[1][2] * v2) +
                    v2 * (inv[2][0] * v0 + inv[2][1] * v1 + inv[2][2] * v2)
            }

            for (iter in 0 until 3) {
                computeStats(sample)
                val dd = DoubleArray(sample.size) { mahaDist2(sample[it]) }
                val cut = percentile(dd, 0.80)
                val next = sample.filterIndexed { i, _ -> dd[i] <= cut }.toIntArray()
                if (next.size < 20) break
                sample = next
            }
            computeStats(sample)

            val maha = FloatArray(w * h) { sqrt(max(0.0, mahaDist2(it))).toFloat() }
            val mahaMat = track(Mat(h, w, CvType.CV_32FC1))
            mahaMat.put(0, 0, maha)
            val mThs = if (si == 0) doubleArrayOf(2.4, 3.2, 4.2, 5.5, 7.5) else doubleArrayOf(3.0, 4.5, 6.5)
            for (th in mThs) {
                val m = track(Mat())
                Core.compare(mahaMat, Scalar(th), m, Core.CMP_GT)
                Imgproc.morphologyEx(m, m, Imgproc.MORPH_CLOSE, k)
                Imgproc.morphologyEx(m, m, Imgproc.MORPH_OPEN, k)
                fillHoles(m)
                largestQuad(m, 0.10 * w * h, w, h)?.let { out.add(it) }
            }

            // Also run Euclidean ΔE on the full border ring & 3-side rings (resists high-variance patterned desks)
            if (si <= 4) {
                val de = FloatArray(w * h) {
                    val o = it * 3
                    val dl = img.lab[o] - mu[0]
                    val da = img.lab[o + 1] - mu[1]
                    val db = img.lab[o + 2] - mu[2]
                    sqrt(dl * dl + da * da + db * db).toFloat()
                }
                val deMat = track(Mat(h, w, CvType.CV_32FC1))
                deMat.put(0, 0, de)
                val eThs = if (si == 0) doubleArrayOf(8.0, 12.0, 17.0, 24.0) else doubleArrayOf(11.0, 17.0)
                for (th in eThs) {
                    val m = track(Mat())
                    Core.compare(deMat, Scalar(th), m, Core.CMP_GT)
                    Imgproc.morphologyEx(m, m, Imgproc.MORPH_CLOSE, k)
                    Imgproc.morphologyEx(m, m, Imgproc.MORPH_OPEN, k)
                    fillHoles(m)
                    largestQuad(m, 0.10 * w * h, w, h)?.let { out.add(it) }
                }
            }
        }
        return out
    }

    private fun invert3(m: Array<DoubleArray>): Array<DoubleArray> {
        val a = m[0][0]; val b = m[0][1]; val c = m[0][2]
        val d = m[1][0]; val e = m[1][1]; val f = m[1][2]
        val g = m[2][0]; val hh = m[2][1]; val i = m[2][2]
        val det = a * (e * i - f * hh) - b * (d * i - f * g) + c * (d * hh - e * g)
        val id = if (abs(det) < 1e-9) 1.0 else 1.0 / det
        return arrayOf(
            doubleArrayOf((e * i - f * hh) * id, (c * hh - b * i) * id, (b * f - c * e) * id),
            doubleArrayOf((f * g - d * i) * id, (a * i - c * g) * id, (c * d - a * f) * id),
            doubleArrayOf((d * hh - e * g) * id, (b * g - a * hh) * id, (a * e - b * d) * id)
        )
    }

    /** Otsu on text-suppressed grayscale, L/a/b channels, and illumination-normalized grayscale (handles shadows). */
    private fun thresholdCandidates(closedBgr: Mat, w: Int, h: Int, track: (Mat) -> Mat): List<DoubleArray> {
        val gray = track(Mat())
        Imgproc.cvtColor(closedBgr, gray, Imgproc.COLOR_BGR2GRAY)
        val k = track(Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(7.0, 7.0)))
        val out = ArrayList<DoubleArray>()

        // Illumination-normalized gray: cancels uneven lighting & soft cast shadows
        var bgK = (min(w, h) / 4).coerceAtLeast(15)
        if (bgK % 2 == 0) bgK++
        val bg = track(Mat())
        Imgproc.GaussianBlur(gray, bg, Size(bgK.toDouble(), bgK.toDouble()), 0.0)
        val g32 = track(Mat())
        val bg32 = track(Mat())
        gray.convertTo(g32, CvType.CV_32F)
        bg.convertTo(bg32, CvType.CV_32F)
        val norm32 = track(Mat())
        Core.subtract(g32, bg32, norm32)
        Core.add(norm32, Scalar(128.0), norm32)
        val normGray = track(Mat())
        norm32.convertTo(normGray, CvType.CV_8UC1)

        val lab = track(Mat())
        Imgproc.cvtColor(closedBgr, lab, Imgproc.COLOR_BGR2Lab)
        val labParts = ArrayList<Mat>()
        Core.split(lab, labParts)
        labParts.forEach { track(it) }

        val sources = listOf(gray, normGray, labParts[1], labParts[2])
        for (src in sources) {
            for (type in intArrayOf(Imgproc.THRESH_BINARY, Imgproc.THRESH_BINARY_INV)) {
                val m = track(Mat())
                Imgproc.threshold(src, m, 0.0, 255.0, type + Imgproc.THRESH_OTSU)
                Imgproc.morphologyEx(m, m, Imgproc.MORPH_CLOSE, k)
                Imgproc.morphologyEx(m, m, Imgproc.MORPH_OPEN, k)
                fillHoles(m)
                largestQuad(m, 0.10 * w * h, w, h)?.let { out.add(it) }
            }
        }
        return out
    }

    /** Axis-aligned seeds: scan inward from every picture side and pick the outermost strong signed edge. */
    private fun sweepCandidates(img: LabGradImg): List<DoubleArray> {
        val w = img.w.toDouble()
        val h = img.h.toDouble()
        fun prof(side: Int, o: Double): Double = when (side) {
            0 -> sideDiff(img, 0.12 * w, o, 0.88 * w, o, 0.0, -1.0, 0.0, 0.0, 18)
            2 -> sideDiff(img, 0.88 * w, h - 1 - o, 0.12 * w, h - 1 - o, 0.0, 1.0, 0.0, 0.0, 18)
            1 -> sideDiff(img, w - 1 - o, 0.12 * h, w - 1 - o, 0.88 * h, 1.0, 0.0, 0.0, 0.0, 18)
            else -> sideDiff(img, o, 0.88 * h, o, 0.12 * h, -1.0, 0.0, 0.0, 0.0, 18)
        }
        val ratios = doubleArrayOf(0.40, 0.65)
        val pos = Array(4) { IntArray(2) }
        for (side in 0..3) {
            val span = if (side == 0 || side == 2) h else w
            val offs = ArrayList<Int>()
            var o = 4
            while (o < (0.48 * span).toInt()) {
                offs.add(o)
                o += 2
            }
            if (offs.size < 3) return emptyList()
            val p = DoubleArray(offs.size) { prof(side, offs[it].toDouble()) }
            val mx = p.max()
            if (mx < 4.5) return emptyList()
            for (r in 0..1) {
                val thr = max(5.5, ratios[r] * mx)
                var pick = 0
                for (k in 1 until offs.size - 1) {
                    if (p[k] >= thr && p[k] >= p[k - 1] && p[k] >= p[k + 1]) {
                        pick = offs[k]
                        break
                    }
                }
                pos[side][r] = pick
            }
        }
        val out = ArrayList<DoubleArray>()
        val seen = HashSet<List<Int>>()
        for (r in 0..1) {
            val t = pos[0][r].toDouble()
            val rt = pos[1][r].toDouble()
            val b = pos[2][r].toDouble()
            val l = pos[3][r].toDouble()
            if (!seen.add(listOf(pos[0][r], pos[1][r], pos[2][r], pos[3][r]))) continue
            out.add(doubleArrayOf(l, t, w - 1 - rt, t, w - 1 - rt, h - 1 - b, l, h - 1 - b))
        }
        return out
    }

    // ------------------------------------------------------------------ main entry points

    private class Eval(
        val q: DoubleArray,
        val area: Double,
        val sup: Double,
        val minSide: Double,
        val weak2: Double,
        val rc: Double,
        val regContrast: Double,
        val touch: Int,
        val score: Double
    )

    /** Returns normalized TL, TR, BR, BL (8 values) or null when nothing reliable was found. */
    fun detect(src: Bitmap): FloatArray? = detectInternal(src, fast = false)?.corners

    /** Returns detected quad + confidence (0..1) for still images / gallery / crop screen. */
    fun detectWithConfidence(src: Bitmap): Detection? = detectInternal(src, fast = false)

    /** Fast detector tuned for live camera preview frames (lower resolution, fewer passes). */
    fun detectLive(src: Bitmap): Detection? = detectInternal(src, fast = true)

    private fun detectInternal(src: Bitmap, fast: Boolean): Detection? {
        if (!ready || src.width < 16 || src.height < 16) return null
        val toRelease = ArrayList<Mat>()
        fun track(m: Mat): Mat {
            toRelease.add(m)
            return m
        }
        try {
            val targetMax = if (fast) 280f else 480f
            val sc = targetMax / max(src.width, src.height)
            val w = max(24, (src.width * sc).roundToInt())
            val h = max(24, (src.height * sc).roundToInt())
            val small = if (src.width == w && src.height == h) src else Bitmap.createScaledBitmap(src, w, h, true)

            val rgba = track(Mat())
            Utils.bitmapToMat(small, rgba)
            val bgr = track(Mat())
            Imgproc.cvtColor(rgba, bgr, Imgproc.COLOR_RGBA2BGR)

            // 1) Edge-preserving smoothing (keeps paper boundary crisp, flattens wood/fabric grain)
            val smoothBgr = track(Mat())
            if (fast) {
                Imgproc.medianBlur(bgr, smoothBgr, 5)
                Imgproc.GaussianBlur(smoothBgr, smoothBgr, Size(3.0, 3.0), 0.0)
            } else {
                Imgproc.bilateralFilter(bgr, smoothBgr, 9, 45.0, 45.0)
            }

            // 2) Morphological closing removes dark printed text & table lines inside light paper
            val closeSize = if (fast) 7.0 else 9.0
            val closeK = track(Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(closeSize, closeSize)))
            val closedBgr = track(Mat())
            Imgproc.morphologyEx(smoothBgr, closedBgr, Imgproc.MORPH_CLOSE, closeK)

            // 3) True perceptual CIE Lab float buffer (L in 0..100, a/b in -128..127)
            val labMat = track(Mat())
            Imgproc.cvtColor(closedBgr, labMat, Imgproc.COLOR_BGR2Lab)
            val lab32 = track(Mat())
            labMat.convertTo(lab32, CvType.CV_32F)
            val labArr = FloatArray(w * h * 3)
            lab32.get(0, 0, labArr)
            var i = 0
            while (i < labArr.size) {
                labArr[i] = labArr[i] * (100f / 255f)
                labArr[i + 1] = labArr[i + 1] - 128f
                labArr[i + 2] = labArr[i + 2] - 128f
                i += 3
            }

            // 4) Signed Sobel gradients on text-suppressed grayscale
            val closedGray = track(Mat())
            Imgproc.cvtColor(closedBgr, closedGray, Imgproc.COLOR_BGR2GRAY)
            val gxMat = track(Mat())
            val gyMat = track(Mat())
            Imgproc.Sobel(closedGray, gxMat, CvType.CV_32F, 1, 0, 3)
            Imgproc.Sobel(closedGray, gyMat, CvType.CV_32F, 0, 1, 3)
            val gxArr = FloatArray(w * h)
            val gyArr = FloatArray(w * h)
            gxMat.get(0, 0, gxArr)
            gyMat.get(0, 0, gyArr)

            val img = LabGradImg(w, h, labArr, gxArr, gyArr)

            // 5) Generate diverse candidate quads
            val raw = ArrayList<DoubleArray>()
            val edgeUnion = track(Mat.zeros(h, w, CvType.CV_8UC1))
            raw.addAll(morphCannyCandidates(closedBgr, smoothBgr, w, h, ::track, edgeUnion))
            raw.addAll(houghQuadCandidates(edgeUnion, w, h, ::track))
            raw.addAll(borderColorCandidates(img, w, h, fast, ::track))
            raw.addAll(thresholdCandidates(closedBgr, w, h, ::track))
            raw.addAll(sweepCandidates(img))

            val imgArea = w.toDouble() * h
            val tol = 0.035 * max(w, h)
            val seen = HashSet<List<Int>>()
            val uniq = ArrayList<DoubleArray>()
            for (r in raw) {
                val q = order(r)
                val qa = area(q)
                if (qa < 0.09 * imgArea || qa > 0.98 * imgArea) continue
                if (!isConvexAndValid(q, w, h, 30.0)) continue
                val key = q.map { (it / tol).roundToInt() }
                if (seen.add(key)) uniq.add(q)
            }
            if (uniq.isEmpty()) return null

            // 6) Quick pre-ranking
            val pre = uniq.map { q ->
                val sup = support(q, img)
                val rc = rectness(q)
                val qa = area(q)
                val preScore = sup * (0.5 + 0.5 * rc) * sqrt(qa / imgArea)
                Pair(preScore, q)
            }.sortedByDescending { it.first }

            val shortlist = ArrayList<DoubleArray>()
            val topKeep = if (fast) 4 else 7
            pre.take(topKeep).forEach { shortlist.add(it.second) }
            // Also keep a couple of larger rectangular candidates so a text block can't hide the page edge
            pre.drop(topKeep)
                .map { it.second }
                .filter { rectness(it) >= 0.55 }
                .sortedByDescending { area(it) }
                .take(if (fast) 2 else 4)
                .forEach { shortlist.add(it) }

            // 7) Snap candidates to the strongest real directional edges
            val evals = ArrayList<Eval>()
            val coarseAngs = if (fast) doubleArrayOf(-5.0, 0.0, 5.0) else doubleArrayOf(-8.0, -4.0, 0.0, 4.0, 8.0)
            val fineAngs = if (fast) doubleArrayOf(-2.0, 0.0, 2.0) else doubleArrayOf(-3.0, -1.5, 0.0, 1.5, 3.0)
            for (q in shortlist) {
                val r1 = refine(q, img, w, h, -0.06, 0.14, coarseAngs, step = if (fast) 2.5 else 1.5)
                val r2 = refine(r1, img, w, h, -0.035, 0.045, fineAngs, step = 1.0)
                val variants = if (fast) listOf(r2) else listOf(q, r2)
                for (qq in variants) {
                    val qa = area(qq)
                    if (qa < 0.10 * imgArea || qa > 0.96 * imgArea) continue
                    if (!isConvexAndValid(qq, w, h, 30.0)) continue
                    var touch = 0
                    for (k in 0..3) {
                        val x = qq[2 * k]
                        val y = qq[2 * k + 1]
                        if (x < 3 || y < 3 || x > w - 4 || y > h - 4) touch++
                    }
                    val ss = sideScores(qq, img)
                    val sortedS = ss.sorted()
                    val sup = 0.55 * ss.average() + 0.45 * sortedS[0]
                    val weak2 = 0.5 * (sortedS[0] + sortedS[1])
                    val rc = rectness(qq)
                    val regC = regionContrast(qq, img)
                    val borderPenalty = when {
                        touch >= 3 -> 0.55
                        touch == 2 -> 0.78
                        else -> 1.0
                    }
                    val score = (sup + 0.25 * regC) *
                        (0.45 + 0.55 * rc) *
                        Math.pow(qa / imgArea, 0.35) *
                        borderPenalty
                    evals.add(Eval(qq, qa, sup, sortedS[0], weak2, rc, regC, touch, score))
                }
            }
            if (evals.isEmpty()) return null

            var best = evals.maxByOrNull { it.score }!!

            // 8) Prefer the outermost strongly-supported boundary (avoids cropping to an inner paragraph/table)
            for (iter in 0 until 3) {
                val enc = evals.filter {
                    it.area > best.area * 1.12 &&
                        it.touch < 3 &&
                        it.rectOk() &&
                        it.weak2 >= 0.72 * best.weak2 &&
                        it.minSide >= 0.55 * best.minSide &&
                        contains(it.q, best.q, tol * 0.8)
                }
                if (enc.isEmpty()) break
                best = enc.maxByOrNull { it.score }!!
            }

            // 9) Band check: if what sits between outer and inner quads looks strongly different from the document,
            //    keep the tighter inner quad (e.g. a white sheet on a slightly larger wooden mat).
            if (!fast) {
                for (iter in 0 until 2) {
                    val cur = best
                    val cands = evals.filter {
                        it !== cur &&
                            it.area < cur.area * 0.90 &&
                            it.area >= 0.45 * cur.area &&
                            it.rc >= 0.75 &&
                            it.sup >= 0.88 * cur.sup &&
                            contains(cur.q, it.q, 0.03 * max(w, h))
                    }.sortedByDescending { it.area }
                    var sw: Eval? = null
                    for (e in cands) {
                        val sb = DoubleArray(3)
                        val si = DoubleArray(3)
                        var nb = 0
                        var ni = 0
                        var no = 0
                        for (y in 0 until h step 2) for (x in 0 until w step 2) {
                            if (!insideConvex(cur.q, x + 0.5, y + 0.5)) continue
                            no++
                            val k = (y * w + x) * 3
                            if (insideConvex(e.q, x + 0.5, y + 0.5)) {
                                ni++
                                si[0] += img.lab[k]
                                si[1] += img.lab[k + 1]
                                si[2] += img.lab[k + 2]
                            } else {
                                nb++
                                sb[0] += img.lab[k]
                                sb[1] += img.lab[k + 1]
                                sb[2] += img.lab[k + 2]
                            }
                        }
                        if (nb < 0.08 * no || ni == 0) continue
                        val dl = sb[0] / nb - si[0] / ni
                        val da = sb[1] / nb - si[1] / ni
                        val db = sb[2] / nb - si[2] / ni
                        if (sqrt(dl * dl + da * da + db * db) > 16.0) {
                            sw = e
                            break
                        }
                    }
                    if (sw == null) break
                    best = sw
                }
            }

            // 10) Compute confidence (0..1) based on weakest side, average support, and region separation
            val conf = (
                0.45 * (best.sup / 18.0).coerceIn(0.0, 1.0) +
                    0.35 * (best.minSide / 11.0).coerceIn(0.0, 1.0) +
                    0.20 * (best.regContrast / 22.0).coerceIn(0.0, 1.0)
                ).toFloat().coerceIn(0f, 1f)

            val minConf = if (fast) 0.34f else 0.25f
            if (conf < minConf) return null

            val finalQ = if (fast) best.q else extendToBorderSafe(best.q, img)
            val norm = FloatArray(8) {
                val v = if (it % 2 == 0) finalQ[it] / w else finalQ[it] / h
                v.toFloat().coerceIn(0f, 1f)
            }
            return Detection(norm, conf)
        } catch (e: Throwable) {
            return null
        } finally {
            toRelease.forEach { try { it.release() } catch (_: Throwable) {} }
        }
    }

    private fun Eval.rectOk(): Boolean = rc >= 0.55
}
