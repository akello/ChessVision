package dev.chessvision.app.camera

import dev.chessvision.app.vision.BoardFit
import dev.chessvision.app.vision.BoardGeometry
import dev.chessvision.app.vision.Point
import kotlin.math.abs
import kotlin.math.hypot

/** Preparation only. Measures fresh observations; never grants permission to reuse a ROI. */
class BoardSetupCheck {
    enum class Stage { STABILIZING, AWAIT_OCCLUSION, COVER, UNCOVER, RECOVERING, READY }
    enum class Problem { NO_BOARD, EDGE, TOO_SMALL, PERSPECTIVE, POSITION, MOVING, FRAME_GAP }
    data class State(
        val stage: Stage = Stage.STABILIZING,
        val problem: Problem? = null,
        val seconds: Int = 0,
        val frames: Int = 0,
        val observedAtMs: Long = -1,
        val losses: Int = 0,
    ) {
        fun canStart(nowMs: Long) = stage == Stage.READY && problem == null &&
            nowMs - observedAtMs in 0..MAX_GAP_MS
    }
    companion object {
        const val STABLE_MS = 10_000L
        const val MAX_GAP_MS = 3_000L
        private const val COVER_MS = 2_000L
        private const val MIN_FRAMES = 12
    }
    var state = State(); private set
    private var lastTimestamp = -1L
    private var since = -1L
    private var missingSince = -1L
    private var reference: List<Point>? = null
    private var referenceWidth = 0
    private var referenceHeight = 0

    fun beginOcclusion(nowMs: Long): State {
        if (state.stage == Stage.AWAIT_OCCLUSION && state.problem == null &&
            nowMs - state.observedAtMs in 0..MAX_GAP_MS) {
            state = state.copy(stage = Stage.COVER, seconds = 0)
            missingSince = -1
        }
        return state
    }

    fun observe(nowMs: Long, timestampNs: Long, fit: BoardFit?, width: Int, height: Int,
        positionMatches: Boolean): State {
        val previous = state.observedAtMs
        val gap = previous >= 0 && (nowMs <= previous || nowMs - previous > MAX_GAP_MS || timestampNs <= lastTimestamp)
        lastTimestamp = timestampNs
        if (gap) { reset(Problem.FRAME_GAP, nowMs); return state }
        val problem = quality(fit, width, height, positionMatches)
        // A sustained fresh loss AFTER the prompt is the deliberate occlusion test.
        if (state.stage == Stage.COVER && problem == Problem.NO_BOARD && !gap) {
            if (missingSince < 0) missingSince = nowMs
            if (nowMs - missingSince >= COVER_MS) {
                since = -1
                state = state.copy(stage = Stage.UNCOVER, seconds = 0, frames = 0, observedAtMs = nowMs)
            } else state = state.copy(seconds = ((nowMs - missingSince) / 1000).toInt(), observedAtMs = nowMs)
            return state
        }
        if (state.stage == Stage.UNCOVER && problem == Problem.NO_BOARD && !gap) {
            state = state.copy(observedAtMs = nowMs)
            return state
        }
        missingSince = -1
        if (problem != null) {
            reset(problem, nowMs)
            return state
        }
        val corners = requireNotNull(fit).corners
        val old = reference
        if (old != null && (referenceWidth != width || referenceHeight != height ||
                old.indices.any { hypot(old[it].x - corners[it].x, old[it].y - corners[it].y) > minOf(width, height) * .025 })) {
            reset(Problem.MOVING, nowMs)
            return state
        }
        if (reference == null) {
            reference = corners.toList(); referenceWidth = width; referenceHeight = height
        }
        if (state.stage == Stage.UNCOVER) {
            state = state.copy(stage = Stage.RECOVERING, frames = 0)
            since = -1
        }
        if (state.stage in setOf(Stage.AWAIT_OCCLUSION, Stage.COVER, Stage.READY)) {
            state = state.copy(problem = null, observedAtMs = nowMs)
            return state
        }
        if (since < 0) since = nowMs
        val frames = state.frames + 1
        val elapsed = nowMs - since
        val complete = elapsed >= STABLE_MS && frames >= MIN_FRAMES
        state = state.copy(
            stage = if (!complete) state.stage else if (state.stage == Stage.RECOVERING) Stage.READY else Stage.AWAIT_OCCLUSION,
            problem = null, seconds = (elapsed / 1000).toInt().coerceAtMost(10), frames = frames, observedAtMs = nowMs,
        )
        return state
    }

    private fun reset(problem: Problem, nowMs: Long) {
        val loss = if (state.problem == null && state.frames > 0) 1 else 0
        state = State(problem = problem, observedAtMs = nowMs, losses = state.losses + loss)
        since = -1; missingSince = -1; reference = null
    }

    private fun quality(fit: BoardFit?, width: Int, height: Int, matches: Boolean): Problem? {
        if (width <= 0 || height <= 0 || !BoardGeometry.goodFit(fit)) return Problem.NO_BOARD
        val corners = requireNotNull(fit).corners
        val margin = minOf(width, height) * .015
        if (!BoardGeometry.inFrame(fit, width, height) || corners.any {
                it.x < margin || it.y < margin || it.x > width - 1 - margin || it.y > height - 1 - margin
            }) return Problem.EDGE
        val sides = corners.indices.map { i ->
            val next = corners[(i + 1) % 4]
            hypot(corners[i].x - next.x, corners[i].y - next.y)
        }
        val area = abs(corners.indices.sumOf { i ->
            val next = corners[(i + 1) % 4]
            corners[i].x * next.y - next.x * corners[i].y
        }) / 2
        if (area < width.toDouble() * height * .15 || sides.min() < minOf(width, height) * .25) return Problem.TOO_SMALL
        if (sides.min() / sides.max() < .35) return Problem.PERSPECTIVE
        if (!matches) return Problem.POSITION
        return null
    }
}
