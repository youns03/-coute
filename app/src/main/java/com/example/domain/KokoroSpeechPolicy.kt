package com.example.domain

/**
 * Shared speech-rate policy for the educational reading experience.
 *
 * The model and AudioTrack still receive the user-selected value; this object
 * only centralizes the safe range and the reader presets so the UI and stored
 * defaults cannot silently drift apart.
 */
object KokoroSpeechPolicy {
    const val EDUCATIONAL_DEFAULT_SPEED = 0.92f
    const val MIN_SPEED = 0.65f
    const val MAX_SPEED = 2.0f

    val readerPresets: List<Float> = listOf(
        0.75f,
        EDUCATIONAL_DEFAULT_SPEED,
        1.0f,
        1.15f,
        1.35f,
        1.5f
    )

    fun clamp(speed: Float): Float = speed.coerceIn(MIN_SPEED, MAX_SPEED)
}
