package dev.chessvision.app.vision

import android.graphics.Bitmap

data class PositionCandidate(val squaresFenOrder: String, val piecePlacement: String)
data class VisionFrameResult(
    val candidate: PositionCandidate?,
    val fit: BoardFit?,
    val cropActive: Boolean,
    val inferenceCount: Int,
    val inferenceMs: Double,
    val probabilities: FloatArray?,
    val observation: ChessQObservation? = null,
    val alternativeAttempted: Boolean = false,
    // A legal endpoint has distinct measured input support on one image or two recent images.
    val twoPlyCorroborated: Boolean = false,
    val temporalRecoveryCorroborated: Boolean = false,
)

/**
 * Uses ChessCamRecorder v0.4.2 geometry and crop search.
 * Android policy: prefer a good full-frame reading; try tight then wide ROI for acquisition.
 * MIT, Copyright (c) 2026 ChessCam.
 */
class VisionPipeline(private val classifier: FrameClassifier, roiScale: Double = 1.4,
    private val preferFullFrame: Boolean = true) {
    private val autoCrop = AutoCrop(roiScale)
    // Remember an input choice, never an image, geometry or probabilities. Once it recovers
    // a consistent board, prefer its fresh result to avoid mixing conflicting views.
    private var preferredAlternative: AlternativePieceInput? = null
    private var corroboratingAlternative: AlternativePieceInput? = null
    private var searchCursor = 0
    private var retryInputs: List<AlternativePieceInput>? = null
    private var journalAlternative: AlternativePieceInput? = null
    private var journalCursor = 0
    private val temporalRecovery = TemporalRecoveryWitness()

    fun analyze(bitmap: Bitmap, rotationDegrees: Int, nowMs: Long,
        onMeasured: ((String, ChessQObservation) -> Unit)? = null,
        recoveryKey: ((FloatArray) -> String?)? = null,
        journalKey: ((FloatArray) -> String?)? = null,
        acceptsObservation: ((FloatArray) -> Boolean)? = null): VisionFrameResult {
        val primary = analyzePrimary(bitmap, rotationDegrees, nowMs, onMeasured)
        val p = primary.probabilities ?: run { retryInputs=null;temporalRecovery.clear();return primary }
        val observation = primary.observation ?: return primary
        if (!preferFullFrame || acceptsObservation == null || !BoardGeometry.goodFit(primary.fit)) {
            temporalRecovery.clear();return primary
        }
        val started = System.nanoTime()
        val primaryAccepted = acceptsObservation(p)
        val primaryRecovery = if (primaryAccepted) recoveryKey?.invoke(p) else null
        val primaryTemporal = primaryRecovery?.let {
            temporalRecovery.observe(it, observation.pieceInput, nowMs, requireNotNull(primary.fit))
        } == true
        if (primaryTemporal) return primary.copy(twoPlyCorroborated = true, temporalRecoveryCorroborated = true)
        val witnesses = mutableMapOf<String, AlternativePieceInput?>()
        primaryRecovery?.let { witnesses[it] = null }
        if (preferredAlternative == null && primaryAccepted && primaryRecovery == null) {
            temporalRecovery.clear()
            // A consistent live frame normally needs no alternative. An open historical
            // dispute does: retain one extra SAME-frame measurement in the journal only.
            // This does not choose the live reading or preserve any tensor across frames.
            var attempts = 0
            val key = journalKey?.invoke(p)
            val available = classifier.alternativeInputs.filter { it.label != observation.pieceInput }
            if (key != null && available.isNotEmpty()) {
                val input = journalAlternative?.takeIf { it in available } ?: available[journalCursor % available.size]
                journalCursor = (available.indexOf(input) + 1) % available.size
                journalAlternative = null
                attempts++
                classifier.classifyAlternative(bitmap, rotationDegrees, observation, input)?.let { candidate ->
                    onMeasured?.invoke("journal:${input.name}", candidate)
                    if (BoardGeometry.goodFit(candidate.effectiveFit) && journalKey.invoke(candidate.classes) == key)
                        journalAlternative = input
                }
            }
            return primary.copy(inferenceMs = primary.inferenceMs + (System.nanoTime() - started) / 1e6,
                inferenceCount = primary.inferenceCount + attempts, alternativeAttempted = attempts > 0)
        }
        var alternative: ChessQObservation? = null
        var temporalCorroborated = false
        var attempts = 0
        // Bound CPU work per frame. Continue unsuccessful searches on the NEXT fresh
        // frame; do not carry image evidence across frames. Prefer the last accepted input.
        val available = classifier.alternativeInputs
        val retry=retryInputs?.takeIf { batch -> batch.all { it in available } }
        retryInputs=null
        val inputs = retry ?: buildList {
            preferredAlternative?.takeIf { it in available }?.let(::add)
            corroboratingAlternative?.takeIf { it in available && it !in this }?.let(::add)
            for (offset in available.indices) {
                val input = available[(searchCursor + offset) % available.size]
                if (input !in this) add(input)
            }
        // A stabilized camera run should keep sampling new images. Two alternate
        // piece inputs on one frame still permit same-frame corroboration when
        // the primary is unusable, while bounding the conflict path to three
        // Nano calls total. Remaining variants rotate over later fresh frames.
        }.take(2)
        for (input in inputs) {
            searchCursor = (available.indexOf(input) + 1) % available.size
            val candidate = classifier.classifyAlternative(bitmap, rotationDegrees, observation, input) ?: continue
            onMeasured?.invoke("alternative:${input.name}", candidate)
            attempts++
            if (BoardGeometry.goodFit(candidate.effectiveFit) && acceptsObservation(candidate.classes)) {
                val key = recoveryKey?.invoke(candidate.classes)
                if (key != null && !witnesses.containsKey(key)) {
                    if (temporalRecovery.observe(key,input.label,nowMs,requireNotNull(candidate.effectiveFit))) {
                        alternative = candidate
                        temporalCorroborated = true
                        preferredAlternative = input
                        break
                    }
                    witnesses[key] = input
                    // Remember only an input to retry, never its witness on a later frame.
                    if (preferredAlternative == null) preferredAlternative = input
                    continue
                }
                alternative = candidate
                if (key == null) temporalRecovery.clear()
                corroboratingAlternative = key?.let { witnesses[it] }
                preferredAlternative = input
                break
            }
        }
        // Try the same bounded input choices once on the NEXT independent image.
        // Cycling every frame can make the only unambiguous crop recur every third
        // frame, preventing the two consecutive witnesses required by recovery.
        // No image, geometry, probability or vote is retained here.
        if(retry==null && alternative==null && preferredAlternative==null) retryInputs=inputs
        // A lone legal-looking two-ply observation is not enough to recover history.
        // Only its endpoint key and input identity can support a second fresh image.
        if (alternative == null && primaryRecovery != null) return primary.copy(
            candidate = null, probabilities = null,
            inferenceMs = primary.inferenceMs + (System.nanoTime() - started) / 1e6,
            inferenceCount = primary.inferenceCount + attempts, alternativeAttempted = attempts > 0)
        // Publish one whole measured observation, never stitch expected labels into the image.
        return primary.copy(
            candidate = alternative?.let { decodeCandidate(it.classes) } ?: primary.candidate,
            probabilities = alternative?.classes ?: p,
            observation = alternative ?: observation,
            twoPlyCorroborated = temporalCorroborated ||
                alternative?.let { recoveryKey?.invoke(it.classes) }?.let { it in witnesses } == true,
            temporalRecoveryCorroborated = temporalCorroborated,
            inferenceMs = primary.inferenceMs + (System.nanoTime() - started) / 1e6,
            inferenceCount = primary.inferenceCount + attempts,
            alternativeAttempted = attempts > 0,
        )
    }

    private fun analyzePrimary(bitmap: Bitmap, rotationDegrees: Int, nowMs: Long, onMeasured: ((String, ChessQObservation) -> Unit)?): VisionFrameResult {
        var observation = classifier.classify(bitmap, rotationDegrees, if (preferFullFrame) null else autoCrop.readRoi)
        onMeasured?.invoke("primary", observation)
        var inferenceCount = 1
        var elapsedMs = observation.inferenceMs
        var fit = observation.effectiveFit ?: BoardGeometry.fitBoard(observation.positions, observation.readRect)
        if (preferFullFrame && BoardGeometry.goodFit(fit) && observation.classes.all { it.isFinite() }) {
            autoCrop.update(fit, observation.frameWidth, observation.frameHeight, nowMs)
            return VisionFrameResult(decodeCandidate(observation.classes), fit, autoCrop.roi != null,
                inferenceCount, elapsedMs, observation.classes, observation)
        }
        // Keep the tested wide crop as fallback when full-frame localization is uncertain.
        if (preferFullFrame && autoCrop.readRoi != null) {
            observation = classifier.classify(bitmap, rotationDegrees, autoCrop.readRoi)
            onMeasured?.invoke("fallback-roi", observation)
            inferenceCount++
            elapsedMs += observation.inferenceMs
            fit = observation.effectiveFit ?: BoardGeometry.fitBoard(observation.positions, observation.readRect)
        }
        // Preserve the original wide search and raw-recorder mode. Only acquisition in the
        // Android full-frame policy also tries a tighter localization rectangle first.
        val proposals = buildList {
            if (preferFullFrame) autoCrop.proposeTight(fit, observation.frameWidth, observation.frameHeight)?.let(::add)
            autoCrop.propose(fit, observation.frameWidth, observation.frameHeight)?.let(::add)
        }
        for (proposed in proposals) {
            observation = classifier.classify(bitmap, rotationDegrees, proposed)
            onMeasured?.invoke("proposal", observation)
            inferenceCount++
            elapsedMs += observation.inferenceMs
            fit = observation.effectiveFit ?: BoardGeometry.fitBoard(observation.positions, observation.readRect)
            if (BoardGeometry.goodFit(fit) && observation.classes.all { it.isFinite() }) break
        }
        if (observation.classes.any { !it.isFinite() }) {
            // Expire the search ROI even when Nano skipped a rejected geometry observation.
            autoCrop.update(null, observation.frameWidth, observation.frameHeight, nowMs)
            return VisionFrameResult(null, fit, autoCrop.roi != null, inferenceCount, elapsedMs, null, observation)
        }
        val useRead = autoCrop.update(fit, observation.frameWidth, observation.frameHeight, nowMs)
        val candidate = if (useRead) decodeCandidate(observation.classes) else null
        return VisionFrameResult(candidate, fit, autoCrop.roi != null, inferenceCount, elapsedMs,
            if (useRead) observation.classes else null, observation)
    }

    companion object {
        private val symbols = charArrayOf('.', 'P', 'N', 'B', 'R', 'Q', 'K', 'p', 'n', 'b', 'r', 'q', 'k')

        /** Model classes are already in FEN order a8…h1. Side to move and legal history are unknown. */
        fun decodeCandidate(classes: FloatArray): PositionCandidate {
            require(classes.size == 64 * 13)
            val squares = CharArray(64) { square ->
                val start = square * 13
                var best = 0
                for (label in 1 until 13) if (classes[start + label] > classes[start + best]) best = label
                symbols[best]
            }
            val placement = buildString {
                for (rank in 0 until 8) {
                    if (rank > 0) append('/')
                    var empty = 0
                    for (file in 0 until 8) {
                        val piece = squares[rank * 8 + file]
                        if (piece == '.') empty++ else {
                            if (empty > 0) append(empty)
                            empty = 0
                            append(piece)
                        }
                    }
                    if (empty > 0) append(empty)
                }
            }
            return PositionCandidate(String(squares), placement)
        }
    }
}
