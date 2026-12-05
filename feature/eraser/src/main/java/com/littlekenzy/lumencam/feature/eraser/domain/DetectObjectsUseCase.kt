package com.littlekenzy.lumencam.feature.eraser.domain

import android.graphics.Bitmap
import com.littlekenzy.lumencam.feature.eraser.data.NativeEraserBridge
import com.littlekenzy.lumencam.feature.eraser.ml.LiteRtSegmenter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Automatic scene analyser run when opening a photo in Magic Eraser (Sections 5.1–5.5):
 *  - Detects people & marks the largest/sharpest/centred person as MAIN_SUBJECT (never selected by default)
 *  - Marks remaining people as BACKGROUND_PERSON (eligible for 1-tap "Remove all background people")
 *  - Detects sky power lines / wires (thin dark linear structures in upper sky regions)
 *  - Detects small distractions & sensor dust spots
 *  - Evaluates lens haze score & window reflection presence
 */
class DetectObjectsUseCase(
    private val segmenter: LiteRtSegmenter,
) {
    data class DetectionSummary(
        val regions: List<DetectedRegion>,
        val hazeScore: Float,
        val hasSignificantHaze: Boolean,
        val reflectionConfidence: Float,
        val detectionTimeMs: Long,
    )

    suspend operator fun invoke(bitmap: Bitmap): DetectionSummary = withContext(Dispatchers.Default) {
        val t0 = System.currentTimeMillis()
        val regions = mutableListOf<DetectedRegion>()
        val w = bitmap.width
        val h = bitmap.height

        // 1. People & object detection via bundled ML Kit
        val mlObjects = segmenter.detectObjects(bitmap)
        val personSeg = segmenter.segmentPeopleMask(bitmap)

        data class Candidate(
            val left: Float,
            val top: Float,
            val right: Float,
            val bottom: Float,
            val label: String,
            val isPerson: Boolean,
            val confidence: Float,
            val area: Float,
            val centerDist: Float,
        )

        val candidates = mlObjects.mapNotNull { obj ->
            val b = obj.boundingBox
            val l = (b.left.toFloat() / w).coerceIn(0f, 1f)
            val t = (b.top.toFloat() / h).coerceIn(0f, 1f)
            val r = (b.right.toFloat() / w).coerceIn(l, 1f)
            val bt = (b.bottom.toFloat() / h).coerceIn(t, 1f)
            val area = (r - l) * (bt - t)
            if (area < 0.002f) return@mapNotNull null
            val topLabel = obj.labels.maxByOrNull { it.confidence }
            val lblText = topLabel?.text ?: "Object"
            val isPerson = lblText.contains("person", true) || lblText.contains("fashion", true) ||
                (area > 0.04f && (bt - t) > (r - l) * 1.15f)
            val cx = (l + r) * 0.5f
            val cy = (t + bt) * 0.5f
            Candidate(l, t, r, bt, lblText, isPerson, topLabel?.confidence ?: 0.72f, area, hypot(cx - 0.5f, cy - 0.5f))
        }

        // Identify main subject: largest + closest to center (NEVER auto-suggested for removal)
        val mainSubject = candidates.filter { it.isPerson }
            .maxByOrNull { it.area * (1.4f - it.centerDist) }

        var bgPersonCount = 0
        var objCount = 0
        for (c in candidates) {
            if (c === mainSubject) {
                regions += DetectedRegion(
                    id = "main_subject",
                    label = "Main subject",
                    accessibilityLabel = "Main subject, protected",
                    category = DetectionCategory.MAIN_SUBJECT,
                    confidence = c.confidence,
                    left = c.left,
                    top = c.top,
                    right = c.right,
                    bottom = c.bottom,
                    selected = false,
                )
            } else if (c.isPerson) {
                bgPersonCount++
                regions += DetectedRegion(
                    id = "bg_person_$bgPersonCount",
                    label = "Person $bgPersonCount",
                    accessibilityLabel = "Person $bgPersonCount, background",
                    category = DetectionCategory.BACKGROUND_PERSON,
                    confidence = c.confidence,
                    left = c.left,
                    top = c.top,
                    right = c.right,
                    bottom = c.bottom,
                    selected = false,
                )
            } else if (c.area < 0.08f) {
                objCount++
                regions += DetectedRegion(
                    id = "distraction_$objCount",
                    label = c.label,
                    accessibilityLabel = "${c.label}, small object $objCount",
                    category = DetectionCategory.SMALL_DISTRACTION,
                    confidence = c.confidence,
                    left = c.left,
                    top = c.top,
                    right = c.right,
                    bottom = c.bottom,
                    selected = false,
                )
            }
        }

        // If ML Kit ObjectDetection found no person boxes but SelfieSegmenter found a person mask, register it
        if (mainSubject == null && personSeg != null) {
            val (pMask, pw, ph) = personSeg
            val bbox = MaskEngine.boundingBoxNormalised(pMask, pw, ph)
            if (bbox != null) {
                val area = (bbox[2] - bbox[0]) * (bbox[3] - bbox[1])
                if (area > 0.03f) {
                    regions += DetectedRegion(
                        id = "main_subject",
                        label = "Main subject",
                        accessibilityLabel = "Main subject, protected",
                        category = DetectionCategory.MAIN_SUBJECT,
                        confidence = 0.85f,
                        left = bbox[0],
                        top = bbox[1],
                        right = bbox[2],
                        bottom = bbox[3],
                        selected = false,
                        mask = pMask,
                        maskWidth = pw,
                        maskHeight = ph,
                    )
                }
            }
        }

        // 2. Fast downsampled proxy (256px) for sky wires, dust spots & haze/reflection scoring
        val pw = min(256, w)
        val ph = max(32, pw * h / w.coerceAtLeast(1))
        val proxy = Bitmap.createScaledBitmap(bitmap, pw, ph, true)
        val pixels = IntArray(pw * ph)
        proxy.getPixels(pixels, 0, pw, 0, 0, pw, ph)
        if (proxy !== bitmap) proxy.recycle()

        // 2a. Power lines / thin wires against upper sky
        regions += detectSkyWires(pixels, pw, ph)

        // 2b. Sensor dust spots (small dark circular blobs in uniform bright sky/wall areas)
        regions += detectDustSpots(pixels, pw, ph)

        // 2c. Lens smudge / haze score
        val hazeScore = NativeEraserBridge.computeHazeScore(pixels, pw, ph)

        // 2d. Quick reflection likelihood estimate (non-destructive copy)
        val reflCopy = pixels.copyOf()
        val reflConf = NativeEraserBridge.suppressReflection(reflCopy, pw, ph, 0.5f)

        DetectionSummary(
            regions = regions,
            hazeScore = hazeScore,
            hasSignificantHaze = hazeScore >= 0.52f,
            reflectionConfidence = reflConf,
            detectionTimeMs = System.currentTimeMillis() - t0,
        )
    }

    /** Detects thin dark horizontal/diagonal wires across bright sky regions (upper 60% of frame). */
    private fun detectSkyWires(pixels: IntArray, w: Int, h: Int): List<DetectedRegion> {
        val skyLimit = (h * 0.62f).toInt().coerceAtLeast(8)
        val luma = IntArray(w * h) { i ->
            val c = pixels[i]
            (((c shr 16) and 0xFF) * 54 + ((c shr 8) and 0xFF) * 183 + (c and 0xFF) * 19) shr 8
        }
        // Thin-structure response: pixel noticeably darker than both 3px above and 3px below in bright sky
        val ridgeRows = IntArray(skyLimit)
        val minCol = IntArray(skyLimit) { w }
        val maxCol = IntArray(skyLimit) { -1 }
        for (y in 4 until skyLimit - 4) {
            var rowHits = 0
            for (x in 4 until w - 4) {
                val c = luma[y * w + x]
                val above = luma[(y - 3) * w + x]
                val below = luma[(y + 3) * w + x]
                if (above > 135 && below > 135 && abs(above - below) < 28 && (min(above, below) - c) > 26) {
                    rowHits++
                    if (x < minCol[y]) minCol[y] = x
                    if (x > maxCol[y]) maxCol[y] = x
                }
            }
            ridgeRows[y] = rowHits
        }

        val wires = mutableListOf<DetectedRegion>()
        var y = 4
        var idx = 0
        while (y < skyLimit - 4 && wires.size < 6) {
            if (ridgeRows[y] >= w / 5) {
                var yEnd = y
                var lx = minCol[y]
                var rx = maxCol[y]
                while (yEnd + 1 < skyLimit - 4 && ridgeRows[yEnd + 1] >= w / 7) {
                    yEnd++
                    lx = min(lx, minCol[yEnd])
                    rx = max(rx, maxCol[yEnd])
                }
                if (rx - lx >= w / 4 && (yEnd - y) <= 10) {
                    idx++
                    val midY = ((y + yEnd) * 0.5f) / h
                    val lNorm = (lx.toFloat() / w).coerceIn(0f, 1f)
                    val rNorm = (rx.toFloat() / w).coerceIn(lNorm, 1f)
                    wires += DetectedRegion(
                        id = "wire_$idx",
                        label = "Wire $idx",
                        accessibilityLabel = "Power line $idx",
                        category = DetectionCategory.WIRE,
                        confidence = 0.82f,
                        left = lNorm,
                        top = ((y - 2).toFloat() / h).coerceIn(0f, 1f),
                        right = rNorm,
                        bottom = ((yEnd + 2).toFloat() / h).coerceIn(0f, 1f),
                        wirePoints = listOf(lNorm to midY, rNorm to midY),
                    )
                }
                y = yEnd + 4
            } else {
                y++
            }
        }
        return wires
    }

    /** Detects small isolated dark dust/sensor spots in uniform bright areas. */
    private fun detectDustSpots(pixels: IntArray, w: Int, h: Int): List<DetectedRegion> {
        val luma = IntArray(w * h) { i ->
            val c = pixels[i]
            (((c shr 16) and 0xFF) * 54 + ((c shr 8) and 0xFF) * 183 + (c and 0xFF) * 19) shr 8
        }
        val spots = mutableListOf<DetectedRegion>()
        val r = 4
        for (y in r + 2 until h - r - 2 step 3) {
            for (x in r + 2 until w - r - 2 step 3) {
                val center = luma[y * w + x]
                val ring = intArrayOf(
                    luma[(y - r) * w + x], luma[(y + r) * w + x],
                    luma[y * w + (x - r)], luma[y * w + (x + r)],
                )
                val minRing = ring.min()
                val maxRing = ring.max()
                if (minRing > 140 && (maxRing - minRing) < 16 && (minRing - center) in 22..95) {
                    val nx = x.toFloat() / w
                    val ny = y.toFloat() / h
                    val tooClose = spots.any { hypot((it.left + it.right) * 0.5f - nx, (it.top + it.bottom) * 0.5f - ny) < 0.04f }
                    if (!tooClose && spots.size < 12) {
                        val padX = 5f / w
                        val padY = 5f / h
                        spots += DetectedRegion(
                            id = "dust_${spots.size + 1}",
                            label = "Dust spot ${spots.size + 1}",
                            accessibilityLabel = "Dust spot ${spots.size + 1}",
                            category = DetectionCategory.DUST_SPOT,
                            confidence = 0.78f,
                            left = (nx - padX).coerceIn(0f, 1f),
                            top = (ny - padY).coerceIn(0f, 1f),
                            right = (nx + padX).coerceIn(0f, 1f),
                            bottom = (ny + padY).coerceIn(0f, 1f),
                        )
                    }
                }
            }
        }
        return spots
    }
}
