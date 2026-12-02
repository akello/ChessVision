package dev.chessvision.app.game

internal object ObservationTiming {
    // Up to five fresh CPU classification passes measured 2.5 s on the test phone.
    // This bounds consecutive observations, not how long missing evidence is retained.
    const val MAX_FRAME_INTERVAL_MS = 3000L
}
