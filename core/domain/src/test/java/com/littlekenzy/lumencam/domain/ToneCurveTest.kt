package com.littlekenzy.lumencam.domain

import com.littlekenzy.lumencam.domain.model.CurvePoint
import com.littlekenzy.lumencam.domain.model.MonotoneSpline
import com.littlekenzy.lumencam.domain.model.ToneCurve
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ToneCurveTest {

    @Test
    fun identityCurveBakesToIdentityTable() {
        val table = ToneCurve.IDENTITY.bakeRgba()
        for (i in 0 until 256) {
            assertEquals(i, table[i * 4].toInt() and 0xFF)
            assertEquals(i, table[i * 4 + 1].toInt() and 0xFF)
            assertEquals(i, table[i * 4 + 2].toInt() and 0xFF)
            assertEquals(255, table[i * 4 + 3].toInt() and 0xFF)
        }
        assertTrue(ToneCurve.IDENTITY.isIdentity)
    }

    @Test
    fun monotoneSplineNeverOvershoots() {
        val spline = MonotoneSpline(listOf(CurvePoint(0f, 0f), CurvePoint(0.3f, 0.6f), CurvePoint(0.35f, 0.62f), CurvePoint(1f, 1f)))
        var prev = -1f
        for (i in 0..1000) {
            val y = spline.eval(i / 1000f)
            assertTrue("curve must be monotone", y >= prev - 1e-6f)
            assertTrue(y in 0f..1f)
            prev = y
        }
    }

    @Test
    fun splinePassesThroughControlPoints() {
        val pts = listOf(CurvePoint(0f, 0.1f), CurvePoint(0.5f, 0.7f), CurvePoint(1f, 0.9f))
        val spline = MonotoneSpline(pts)
        pts.forEach { assertEquals(it.y, spline.eval(it.x), 1e-4f) }
    }

    @Test
    fun normalizeDropsDuplicatesAndClamps() {
        val n = ToneCurve.normalize(listOf(CurvePoint(1.4f, 2f), CurvePoint(0f, 0f), CurvePoint(0.0001f, 0.5f)))
        assertEquals(2, n.size)
        assertEquals(1f, n.last().x)
        assertEquals(1f, n.last().y)
    }
}
