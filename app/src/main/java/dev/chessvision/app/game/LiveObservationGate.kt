package dev.chessvision.app.game

/** Camera-only guard. Keep inconsistent measurements in the journal, outside the live beam. */
object LiveObservationGate {
    fun update(tracker: BeamMoveTracker, filter: ProvisionalMoveFilter, matcher: LegalObservationMatcher,
        probabilities: FloatArray?, now: Long, corroborated: Boolean = false,
        temporalCorroborated: Boolean = false): BayesianMoveTracker.Snapshot {
        tracker.observeSequence(probabilities, now, corroborated, temporalCorroborated)
        val before = tracker.snapshot()
        if (probabilities == null) return filter.missing(before, now)
        if (!matcher.matches(before.fen, probabilities)) {
            // A coherent contradiction is not a missing frame: revoke the hint immediately.
            filter.reset()
            return before.copy(provisionalSan = null)
        }
        return filter.apply(tracker.update(probabilities, now), probabilities, now)
    }
}
