package com.darkmodestudio.telezoom.imaging

import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.Image
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

enum class CrispLevel(val label: String, val amount: Float, val threshold: Float) {
    NATURAL("Natural", 0.45f, 6f),
    CRISP("Crisp", 0.85f, 5f),
    TELE_PLUS("Tele+", 1.25f, 4f)
}

data class YuvFrameData(
    val width: Int,
    val height: Int,
    val y: ByteArray,
    val u: ByteArray,
    val v: ByteArray,
    val uvWidth: Int,
    val uvHeight: Int
)

data class SuperResResult(
    val bitmap: Bitmap,
    val usedFrames: Int,
    val totalFrames: Int,
    val outputWidth: Int,
    val outputHeight: Int,
    val durationMs: Long
)

object SuperResEngine {

    fun extractYuvFrame(image: Image): YuvFrameData {
        val w = image.width
        val h = image.height
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yOut = ByteArray(w * h)
        val yBuf = yPlane.buffer
        val yRowStride = yPlane.rowStride
        val yPixStride = yPlane.pixelStride

        if (yPixStride == 1 && yRowStride == w) {
            yBuf.rewind()
            yBuf.get(yOut, 0, w * h)
        } else {
            val rowBuf = ByteArray(yRowStride)
            for (row in 0 until h) {
                yBuf.position(row * yRowStride)
                val toRead = min(yRowStride, yBuf.remaining())
                yBuf.get(rowBuf, 0, toRead)
                val dstOffset = row * w
                if (yPixStride == 1) {
                    System.arraycopy(rowBuf, 0, yOut, dstOffset, w)
                } else {
                    for (col in 0 until w) {
                        yOut[dstOffset + col] = rowBuf[col * yPixStride]
                    }
                }
            }
        }

        val uvW = w / 2
        val uvH = h / 2
        val uOut = ByteArray(uvW * uvH)
        val vOut = ByteArray(uvW * uvH)
        extractChromaPlane(uPlane, uvW, uvH, uOut)
        extractChromaPlane(vPlane, uvW, uvH, vOut)

        return YuvFrameData(w, h, yOut, uOut, vOut, uvW, uvH)
    }

    private fun extractChromaPlane(plane: Image.Plane, uvW: Int, uvH: Int, out: ByteArray) {
        val buf = plane.buffer
        val rowStride = plane.rowStride
        val pixStride = plane.pixelStride
        val rowBuf = ByteArray(rowStride)
        for (row in 0 until uvH) {
            buf.position(row * rowStride)
            val toRead = min(rowStride, buf.remaining())
            buf.get(rowBuf, 0, toRead)
            val dst = row * uvW
            if (pixStride == 1) {
                System.arraycopy(rowBuf, 0, out, dst, uvW)
            } else {
                for (col in 0 until uvW) {
                    val idx = col * pixStride
                    out[dst + col] = if (idx < toRead) rowBuf[idx] else 128.toByte()
                }
            }
        }
    }

    fun processBurst(
        frames: List<YuvFrameData>,
        zoomRatio: Float,
        sensorOrientation: Int,
        crispLevel: CrispLevel,
        onProgress: (Float) -> Unit = {}
    ): SuperResResult {
        val t0 = System.currentTimeMillis()
        require(frames.isNotEmpty()) { "Burst has no frames" }
        onProgress(0.10f)

        val scores = frames.map { computeSharpnessScore(it) }
        val refIdx = scores.indices.maxByOrNull { scores[it] } ?: 0
        val bestScore = scores[refIdx].coerceAtLeast(1.0)
        val refFrame = frames[refIdx]

        val keptFrames = frames.indices
            .filter { it == refIdx || scores[it] >= bestScore * 0.68 }
            .map { frames[it] }
        onProgress(0.25f)

        val w = refFrame.width
        val h = refFrame.height
        val upscale2x = zoomRatio >= 1.95f && w <= 2200 && h <= 1650
        val outW = if (upscale2x) w * 2 else w
        val outH = if (upscale2x) h * 2 else h

        val shifts = keptFrames.mapIndexed { idx, frame ->
            val shift = if (frame === refFrame) 0f to 0f else estimateSubPixelShift(refFrame, frame)
            onProgress(0.25f + 0.25f * ((idx + 1).toFloat() / keptFrames.size))
            shift
        }

        val yAcc = FloatArray(outW * outH)
        val wAcc = FloatArray(outW * outH)
        val uvOutW = outW / 2
        val uvOutH = outH / 2
        val uAcc = FloatArray(uvOutW * uvOutH)
        val vAcc = FloatArray(uvOutW * uvOutH)
        val uvWAcc = FloatArray(uvOutW * uvOutH)

        val scale = if (upscale2x) 2f else 1f
        val tau = 18f

        accumulateFrame(refFrame, refFrame, 0f, 0f, scale, tau, 1.25f, yAcc, wAcc, uAcc, vAcc, uvWAcc, outW, outH)

        var mergedCount = 1
        keptFrames.forEachIndexed { idx, frame ->
            if (frame !== refFrame) {
                val (dx, dy) = shifts[idx]
                if (abs(dx) <= 24f && abs(dy) <= 24f) {
                    accumulateFrame(frame, refFrame, dx, dy, scale, tau, 1.0f, yAcc, wAcc, uAcc, vAcc, uvWAcc, outW, outH)
                    mergedCount++
                }
            }
            onProgress(0.50f + 0.30f * ((idx + 1).toFloat() / keptFrames.size))
        }

        val yMerged = FloatArray(outW * outH)
        for (i in yMerged.indices) {
            val wt = wAcc[i]
            yMerged[i] = if (wt > 1e-4f) (yAcc[i] / wt).coerceIn(0f, 255f) else 0f
        }
        val uMerged = FloatArray(uvOutW * uvOutH)
        val vMerged = FloatArray(uvOutW * uvOutH)
        for (i in uMerged.indices) {
            val wt = uvWAcc[i]
            if (wt > 1e-4f) {
                uMerged[i] = (uAcc[i] / wt).coerceIn(0f, 255f)
                vMerged[i] = (vAcc[i] / wt).coerceIn(0f, 255f)
            } else {
                uMerged[i] = 128f
                vMerged[i] = 128f
            }
        }

        val yCrisp = applyLumaUnsharpMask(yMerged, outW, outH, crispLevel)
        onProgress(0.90f)

        val pixels = IntArray(outW * outH)
        for (row in 0 until outH) {
            val yRow = row * outW
            val uvRow = (row ushr 1) * uvOutW
            for (col in 0 until outW) {
                val yVal = yCrisp[yRow + col]
                val uvIdx = uvRow + (col ushr 1)
                val uVal = uMerged[uvIdx] - 128f
                val vVal = vMerged[uvIdx] - 128f
                val r = (yVal + 1.402f * vVal).roundToInt().coerceIn(0, 255)
                val g = (yVal - 0.344136f * uVal - 0.714136f * vVal).roundToInt().coerceIn(0, 255)
                val b = (yVal + 1.772f * uVal).roundToInt().coerceIn(0, 255)
                pixels[yRow + col] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }

        val rawBitmap = Bitmap.createBitmap(pixels, outW, outH, Bitmap.Config.ARGB_8888)
        val finalBitmap = if (sensorOrientation != 0) {
            val matrix = Matrix().apply { postRotate(sensorOrientation.toFloat()) }
            val rotated = Bitmap.createBitmap(rawBitmap, 0, 0, outW, outH, matrix, true)
            if (rotated !== rawBitmap) rawBitmap.recycle()
            rotated
        } else {
            rawBitmap
        }

        onProgress(1.0f)
        return SuperResResult(
            bitmap = finalBitmap,
            usedFrames = mergedCount,
            totalFrames = frames.size,
            outputWidth = finalBitmap.width,
            outputHeight = finalBitmap.height,
            durationMs = System.currentTimeMillis() - t0
        )
    }

    private fun computeSharpnessScore(frame: YuvFrameData): Double {
        val w = frame.width
        val h = frame.height
        val y = frame.y
        val x0 = w / 4
        val x1 = (w * 3) / 4
        val y0 = h / 4
        val y1 = (h * 3) / 4
        var energy = 0.0
        var count = 0
        var r = y0
        while (r < y1 - 2) {
            val rowOff = r * w
            val nextOff = (r + 1) * w
            var c = x0
            while (c < x1 - 2) {
                val p = y[rowOff + c].toInt() and 0xFF
                val px = y[rowOff + c + 1].toInt() and 0xFF
                val py = y[nextOff + c].toInt() and 0xFF
                val gx = px - p
                val gy = py - p
                energy += (gx * gx + gy * gy)
                count++
                c += 2
            }
            r += 2
        }
        return if (count > 0) energy / count else 0.0
    }

    private fun estimateSubPixelShift(ref: YuvFrameData, cur: YuvFrameData): Pair<Float, Float> {
        val w = ref.width
        val h = ref.height
        val rx0 = (w * 0.25f).toInt()
        val rx1 = (w * 0.75f).toInt()
        val ry0 = (h * 0.25f).toInt()
        val ry1 = (h * 0.75f).toInt()

        var bestDx = 0
        var bestDy = 0
        var bestErr = Long.MAX_VALUE
        var dy = -16
        while (dy <= 16) {
            var dx = -16
            while (dx <= 16) {
                val err = blockSad(ref.y, cur.y, w, h, rx0, ry0, rx1, ry1, dx, dy, step = 6)
                if (err < bestErr) {
                    bestErr = err
                    bestDx = dx
                    bestDy = dy
                }
                dx += 4
            }
            dy += 4
        }

        val cDx = bestDx
        val cDy = bestDy
        bestErr = Long.MAX_VALUE
        for (fdy in (cDy - 3)..(cDy + 3)) {
            for (fdx in (cDx - 3)..(cDx + 3)) {
                val err = blockSad(ref.y, cur.y, w, h, rx0, ry0, rx1, ry1, fdx, fdy, step = 3)
                if (err < bestErr) {
                    bestErr = err
                    bestDx = fdx
                    bestDy = fdy
                }
            }
        }

        val errC = blockSad(ref.y, cur.y, w, h, rx0, ry0, rx1, ry1, bestDx, bestDy, step = 2).toFloat()
        val errL = blockSad(ref.y, cur.y, w, h, rx0, ry0, rx1, ry1, bestDx - 1, bestDy, step = 2).toFloat()
        val errR = blockSad(ref.y, cur.y, w, h, rx0, ry0, rx1, ry1, bestDx + 1, bestDy, step = 2).toFloat()
        val errU = blockSad(ref.y, cur.y, w, h, rx0, ry0, rx1, ry1, bestDx, bestDy - 1, step = 2).toFloat()
        val errD = blockSad(ref.y, cur.y, w, h, rx0, ry0, rx1, ry1, bestDx, bestDy + 1, step = 2).toFloat()

        val denomX = (errL - 2f * errC + errR)
        val subX = if (abs(denomX) > 1e-3f) (0.5f * (errL - errR) / denomX).coerceIn(-0.5f, 0.5f) else 0f
        val denomY = (errU - 2f * errC + errD)
        val subY = if (abs(denomY) > 1e-3f) (0.5f * (errU - errD) / denomY).coerceIn(-0.5f, 0.5f) else 0f
        return (bestDx + subX) to (bestDy + subY)
    }

    private fun blockSad(
        refY: ByteArray, curY: ByteArray, w: Int, h: Int,
        x0: Int, y0: Int, x1: Int, y1: Int, dx: Int, dy: Int, step: Int
    ): Long {
        var sum = 0L
        var r = y0
        while (r < y1) {
            val cr = r + dy
            if (cr in 0 until h) {
                val refRow = r * w
                val curRow = cr * w
                var c = x0
                while (c < x1) {
                    val cc = c + dx
                    if (cc in 0 until w) {
                        val a = refY[refRow + c].toInt() and 0xFF
                        val b = curY[curRow + cc].toInt() and 0xFF
                        sum += abs(a - b)
                    }
                    c += step
                }
            }
            r += step
        }
        return sum
    }

    private fun accumulateFrame(
        frame: YuvFrameData, refFrame: YuvFrameData, dx: Float, dy: Float,
        scale: Float, tau: Float, baseWeight: Float,
        yAcc: FloatArray, wAcc: FloatArray, uAcc: FloatArray, vAcc: FloatArray, uvWAcc: FloatArray,
        outW: Int, outH: Int
    ) {
        val srcW = frame.width
        val srcH = frame.height
        val srcY = frame.y
        val refY = refFrame.y
        val invScale = 1f / scale
        val isRef = frame === refFrame

        for (oy in 0 until outH) {
            val refSy = oy * invScale
            val sy = refSy + dy
            val sy0 = sy.toInt()
            if (sy0 < 0 || sy0 >= srcH - 1) continue
            val fy = sy - sy0
            val rSy = refSy.toInt().coerceIn(0, srcH - 1)
            val refRow = rSy * srcW
            val srcRow0 = sy0 * srcW
            val srcRow1 = (sy0 + 1) * srcW
            val outRow = oy * outW
            for (ox in 0 until outW) {
                val refSx = ox * invScale
                val sx = refSx + dx
                val sx0 = sx.toInt()
                if (sx0 < 0 || sx0 >= srcW - 1) continue
                val fx = sx - sx0
                val p00 = (srcY[srcRow0 + sx0].toInt() and 0xFF).toFloat()
                val p10 = (srcY[srcRow0 + sx0 + 1].toInt() and 0xFF).toFloat()
                val p01 = (srcY[srcRow1 + sx0].toInt() and 0xFF).toFloat()
                val p11 = (srcY[srcRow1 + sx0 + 1].toInt() and 0xFF).toFloat()
                val sample = (p00 * (1f - fx) + p10 * fx) * (1f - fy) +
                    (p01 * (1f - fx) + p11 * fx) * fy
                val wt = if (isRef) {
                    baseWeight
                } else {
                    val rSx = refSx.toInt().coerceIn(0, srcW - 1)
                    val refVal = (refY[refRow + rSx].toInt() and 0xFF).toFloat()
                    val diff = (sample - refVal) / tau
                    baseWeight / (1f + diff * diff)
                }
                val outIdx = outRow + ox
                yAcc[outIdx] += sample * wt
                wAcc[outIdx] += wt
            }
        }

        val uvOutW = outW / 2
        val uvOutH = outH / 2
        val srcUvW = frame.uvWidth
        val srcUvH = frame.uvHeight
        val dxUv = dx * 0.5f
        val dyUv = dy * 0.5f
        val srcU = frame.u
        val srcV = frame.v
        for (oy in 0 until uvOutH) {
            val sy = oy * invScale + dyUv
            val sy0 = sy.toInt()
            if (sy0 < 0 || sy0 >= srcUvH - 1) continue
            val fy = sy - sy0
            val r0 = sy0 * srcUvW
            val r1 = (sy0 + 1) * srcUvW
            val outRow = oy * uvOutW
            for (ox in 0 until uvOutW) {
                val sx = ox * invScale + dxUv
                val sx0 = sx.toInt()
                if (sx0 < 0 || sx0 >= srcUvW - 1) continue
                val fx = sx - sx0
                val u00 = (srcU[r0 + sx0].toInt() and 0xFF).toFloat()
                val u10 = (srcU[r0 + sx0 + 1].toInt() and 0xFF).toFloat()
                val u01 = (srcU[r1 + sx0].toInt() and 0xFF).toFloat()
                val u11 = (srcU[r1 + sx0 + 1].toInt() and 0xFF).toFloat()
                val uSample = (u00 * (1f - fx) + u10 * fx) * (1f - fy) + (u01 * (1f - fx) + u11 * fx) * fy
                val v00 = (srcV[r0 + sx0].toInt() and 0xFF).toFloat()
                val v10 = (srcV[r0 + sx0 + 1].toInt() and 0xFF).toFloat()
                val v01 = (srcV[r1 + sx0].toInt() and 0xFF).toFloat()
                val v11 = (srcV[r1 + sx0 + 1].toInt() and 0xFF).toFloat()
                val vSample = (v00 * (1f - fx) + v10 * fx) * (1f - fy) + (v01 * (1f - fx) + v11 * fx) * fy
                val outIdx = outRow + ox
                uAcc[outIdx] += uSample * baseWeight
                vAcc[outIdx] += vSample * baseWeight
                uvWAcc[outIdx] += baseWeight
            }
        }
    }

    private fun applyLumaUnsharpMask(src: FloatArray, w: Int, h: Int, level: CrispLevel): FloatArray {
        val out = src.copyOf()
        val amount = level.amount
        val threshold = level.threshold
        for (y in 1 until h - 1) {
            val rPrev = (y - 1) * w
            val rCur = y * w
            val rNext = (y + 1) * w
            for (x in 1 until w - 1) {
                val center = src[rCur + x]
                val blur = (
                    src[rPrev + x - 1] + 2f * src[rPrev + x] + src[rPrev + x + 1] +
                        2f * src[rCur + x - 1] + 4f * center + 2f * src[rCur + x + 1] +
                        src[rNext + x - 1] + 2f * src[rNext + x] + src[rNext + x + 1]
                    ) * 0.0625f
                val detail = center - blur
                if (abs(detail) > threshold) {
                    val clamped = detail.coerceIn(-28f, 28f)
                    out[rCur + x] = (center + clamped * amount).coerceIn(0f, 255f)
                }
            }
        }
        return out
    }
}
