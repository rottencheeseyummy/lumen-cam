package com.littlekenzy.lumencam.designsystem.glass

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Analytical closed-form damped harmonic spring, ported verbatim from
 * `bilalgursen/liquid-glass` v3.2 (`engine.ts` / `controls/glass/physics.ts`, MIT).
 *
 * Frame-rate independent (60 / 90 / 120 Hz) with zero Euler drift and target-scaled settle
 * thresholds so idle animations consume 0% CPU.
 */
class GlassSpring(var x: Float = 0f, var v: Float = 0f) {
    fun snap(value: Float) {
        x = value
        v = 0f
    }
}

/** Spring tuning pair: `omega` = angular frequency (rad/s), `zeta` = damping ratio (< 1 bounces). */
data class SpringSpec(val omega: Float, val zeta: Float)

/** Exact spring constants from `bilalgursen/liquid-glass` v3.2 (`SPRINGS`, `PULL`, `LIGHT`, `Switch`, `RangeSlider`). */
object GlassSprings {
    /** Press morph (pill <-> clear glass lens, button press swell). */
    val PRESS = SpringSpec(omega = 16f, zeta = 0.6f)

    /** Hover width/height wobble (out-of-phase organic drop feel). */
    val HOVER_X = SpringSpec(omega = 17f, zeta = 0.42f)
    val HOVER_Y = SpringSpec(omega = 12f, zeta = 0.34f)

    /** Segmented control / tab lens gliding between options. */
    val SLIDE = SpringSpec(omega = 14f, zeta = 0.75f)

    /** Dragged glass lens tracking the finger tightly with zero lag jitter. */
    val DRAG = SpringSpec(omega = 40f, zeta = 0.999f)

    /** Ultra-responsive segmented-nav lens drag tracking (~1 frame catch-up at 60/120 Hz, zero overshoot). */
    val LENS_DRAG = SpringSpec(omega = 120f, zeta = 1f)

    /** Smooth tab-width morph while scrubbing across narrow/wide mode labels. */
    val LENS_WIDTH = SpringSpec(omega = 38f, zeta = 0.85f)

    /** Brisk lens swell/collapse when pressing or releasing the active nav pill (~110 ms peak). */
    val LENS_PRESS = SpringSpec(omega = 28f, zeta = 0.68f)

    /** Switch knob crossing the track (`omega = 15, knobBounce = 0.3 -> zeta = 0.7`). */
    val SWITCH_TRAVEL = SpringSpec(omega = 15f, zeta = 0.70f)

    /** Slider value smoothing (`motionSmoothing = 30, critical damping`). */
    val SLIDER_VALUE = SpringSpec(omega = 30f, zeta = 1f)

    /** Pull follow spring (critically damped; larger controls feel slightly heavier). */
    fun pullFollow(sizeDp: Float): SpringSpec {
        val period = 0.18f + 5e-4f * sizeDp.coerceAtLeast(1f)
        return SpringSpec(omega = (2f * PI.toFloat()) / period, zeta = 1f)
    }

    /** Pull release gel spring (`release = 0.5s, releaseBounce = 0.42 -> zeta = 0.58`). */
    val PULL_RELEASE = SpringSpec(omega = (2f * PI.toFloat()) / 0.5f, zeta = 1f - 0.42f)

    /** Press internal light rise (`rise = 0.24s, riseBounce = 0.2 -> zeta = 0.8`). */
    val LIGHT_RISE = SpringSpec(omega = (2f * PI.toFloat()) / 0.24f, zeta = 0.8f)

    /** Press internal light fade (`fade = 0.42s, critical damping`). */
    val LIGHT_FADE = SpringSpec(omega = (2f * PI.toFloat()) / 0.42f, zeta = 1f)

    /** Brief landing glow (`GLOW_BRIEF`: fast peak, quick smooth fade). */
    val GLOW_BRIEF_RISE = SpringSpec(omega = 90f, zeta = 1f)
    val GLOW_BRIEF_FADE = SpringSpec(omega = 11f, zeta = 1f)
}

/** Exact `PULL` constants from `bilalgursen/liquid-glass` v3.2 (`engine.ts`). */
object GlassPullConstants {
    const val SMALL_UNTIL_DP = 72f
    const val SMALL_REACH_DP = 4f
    const val SMALL_REACH_PER_DP = 0.15f
    const val REACH_DP = 3f
    const val REACH_PER_DP = 0.04f
    const val REACH_MAX_DP = 10f
    const val RESISTANCE = 0.55f
    const val STRETCH = 0.5f
    const val STRETCH_PER_SPEED = 7e-5f
    const val SMALL_STRETCH_MAX = 0.20f
    const val STRETCH_MAX = 0.12f
}

/** Exact `LIGHT` constants from `bilalgursen/liquid-glass` v3.2 (`engine.ts`). */
object GlassLightConstants {
    const val STRENGTH_LIGHT = 0.30f
    const val STRENGTH_DARK = 0.16f
    const val SIZE_RATIO = 0.90f
    const val SIZE_MIN_DP = 36f
    const val SIZE_MAX_DP = 180f
}

/** Exact `GlassLens` constants from `bilalgursen/liquid-glass` v3.2 (`glass-lens.tsx`). */
object GlassLensConstants {
    const val OPTION_UNITS = 80f
    const val DESIGN_HEIGHT = 120f
    const val OPTICS_SCALE = (OPTION_UNITS * 1.35f) / DESIGN_HEIGHT
    const val TRAVEL_W = 0.12f
    const val TRAVEL_H = 0.35f
    const val HOLD_MS = 100L
    const val GRACE_MS = 80L
    const val ARRIVAL_THRESHOLD_RATIO = 0.06f
    const val BRIEF_HOLD_SEC = 0.05f
}

/**
 * Advances [s] toward [target] over [dt] seconds using the exact analytical damped-spring
 * formula from `bilalgursen/liquid-glass` (`engine.ts`).
 *
 * Returns `true` while the spring is still moving, `false` once settled at [target].
 */
fun stepSpring(s: GlassSpring, target: Float, spec: SpringSpec, dt: Float): Boolean =
    stepSpring(s, target, spec.omega, spec.zeta, dt)

fun stepSpring(s: GlassSpring, target: Float, omega: Float, zeta: Float, dt: Float): Boolean {
    val safeDt = dt.coerceIn(0f, 0.05f)
    val d = s.x - target
    if (zeta > 0.9995f) {
        val b = s.v + omega * d
        val e = exp(-omega * safeDt)
        s.x = target + (d + b * safeDt) * e
        s.v = (s.v - omega * b * safeDt) * e
    } else {
        val wd = omega * sqrt((1f - zeta * zeta).coerceAtLeast(1e-6f))
        val b = (s.v + zeta * omega * d) / wd
        val e = exp(-zeta * omega * safeDt)
        val c = cos(wd * safeDt)
        val sn = sin(wd * safeDt)
        val x = (d * c + b * sn) * e
        s.x = target + x
        s.v = e * wd * (b * c - d * sn) - zeta * omega * x
    }
    val scale = max(1f, abs(target))
    val settled = abs(s.x - target) < 5e-4f * scale && abs(s.v) < 5e-3f * scale
    if (settled) {
        s.x = target
        s.v = 0f
    }
    return !settled
}

/**
 * Apple scroll-view rubber band, verbatim from `bilalgursen/liquid-glass` (`engine.ts`):
 * short pulls follow almost 1:1; long pulls approach [limit] asymptotically and never exceed it.
 */
fun rubberBand(offset: Float, limit: Float, resistance: Float = GlassPullConstants.RESISTANCE): Float {
    if (limit <= 0f) return 0f
    return sign(offset) * limit * (1f - 1f / ((abs(offset) * resistance) / limit + 1f))
}

/**
 * Computes volume-preserving anisotropic gel stretch `(scaleX, scaleY)` from pull displacement
 * and velocity, matching `PULL` in `bilalgursen/liquid-glass` (`engine.ts`).
 */
fun computePullScale(
    pullX: Float,
    velX: Float,
    pullY: Float,
    velY: Float,
    widthPx: Float,
    heightPx: Float,
    density: Float,
    maxScaleDeltaCap: Float = 1f,
): Pair<Float, Float> {
    val w = max(widthPx, 1f)
    val h = max(heightPx, 1f)
    val sizeDp = max(w, h) / max(density, 1f)
    val baseCap = if (sizeDp <= GlassPullConstants.SMALL_UNTIL_DP) {
        GlassPullConstants.SMALL_STRETCH_MAX
    } else {
        GlassPullConstants.STRETCH_MAX
    }
    val most = min(baseCap, maxScaleDeltaCap)
    val kx = min(
        most,
        (GlassPullConstants.STRETCH * abs(pullX)) / w +
            GlassPullConstants.STRETCH_PER_SPEED * abs(velX) / max(density, 1f),
    )
    val ky = min(
        most,
        (GlassPullConstants.STRETCH * abs(pullY)) / h +
            GlassPullConstants.STRETCH_PER_SPEED * abs(velY) / max(density, 1f),
    )
    val sx = (1f + kx) / sqrt(1f + ky)
    val sy = (1f + ky) / sqrt(1f + kx)
    return sx to sy
}

/**
 * Computes the optical morph state between a resting flat pill (`press = 0`) and an inflated
 * clear refracting glass lens (`press = 1`), ported verbatim from `pressedLens()` in
 * `bilalgursen/liquid-glass` (`controls/glass/physics.ts`).
 */
data class PressedLensState(
    val halfW: Float,
    val halfH: Float,
    val cornerRadius: Float,
    val frost: Float,
    val clear: Float,
    val rimIntensity: Float,
    val innerShading: Float,
    val topReflection: Float,
    val causticStrength: Float,
    val shadowOpacity: Float,
    val dispersion: Float,
)

fun computePressedLens(
    press: Float,
    restW: Float,
    restH: Float,
    lensW: Float,
    lensH: Float,
    frostAtRest: Float = 1f,
): PressedLensState {
    val p = press.coerceIn(-0.12f, 1.15f)
    val pc = press.coerceIn(0f, 1f)
    val hx = lerpFloat(restW * 0.5f, lensW * 0.5f, p).coerceAtLeast(1f)
    val hy = lerpFloat(restH * 0.5f, lensH * 0.5f, p).coerceAtLeast(1f)
    val frost = (frostAtRest * (1f - pc)).coerceIn(0f, 1f)
    val clear = 1f - frost
    return PressedLensState(
        halfW = hx,
        halfH = hy,
        cornerRadius = min(hx, hy),
        frost = frost,
        clear = clear,
        rimIntensity = 0.55f * lerpFloat(0.04f, 1f, clear),
        innerShading = 0.10f * clear,
        topReflection = 0.30f * clear,
        causticStrength = 0.08f * clear,
        shadowOpacity = 0.12f * lerpFloat(0.55f, 1f, pc) * clear,
        dispersion = 0.12f * clear,
    )
}

/** Snaps a normalized slider fraction `[0..1]` to Material-style intermediate `steps` (0 = continuous). */
internal fun snapSliderFraction(fraction: Float, steps: Int): Float {
    val f = fraction.coerceIn(0f, 1f)
    if (steps <= 0) return f
    val segments = steps + 1
    return (f * segments).roundToInt().coerceIn(0, segments).toFloat() / segments
}

internal fun lerpFloat(a: Float, b: Float, t: Float): Float = a + (b - a) * t
