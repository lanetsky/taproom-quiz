package ru.quiztv.app

import ru.quiztv.core.GameStateSnapshot
import ru.quiztv.core.Phase

/** Sounds the TV can play. */
enum class QuizSound {
    QUESTION_START,
    TICK,
    TIME_UP,
    ROUND_RESULT,
    FINAL
}

/**
 * One sound to play. [rate] is the SoundPool playback rate (1.0 = sample as
 * recorded, 2.0 = one octave up and twice as fast).
 */
data class SoundCue(val sound: QuizSound, val rate: Float = 1f)

/** What the background music should do for the current state. */
enum class BackgroundMusicAction { START, PAUSE, STOP }

/**
 * Decides which TV sounds follow from state changes and countdown samples.
 * Pure Kotlin (no Android audio APIs) so the whole timing policy is covered
 * by plain unit tests.
 *
 * Rules:
 *  - a question start chime plays once when a new question becomes active;
 *    pausing, resuming or re-rendering the same question never replays it;
 *  - the last ten seconds tick once per second (10..6 s) and then twice per
 *    second (5..0.5 s) with a rising pitch; the ticks stop while paused and
 *    after the question closes;
 *  - a final "time is up" signal plays once when the timer actually runs out
 *    (not when everyone answered early);
 *  - round results and final results each get a fanfare once per screen.
 */
class SoundPolicy {
    private var lastEventKey: String? = null
    private var tickKey: String? = null
    private var nextTick: Int = 0
    private var timeUpPlayed: Boolean = false
    private var lastRemainingMs: Long = -1L

    /** Feed every state snapshot from the server, in order. */
    fun onState(state: GameStateSnapshot): List<SoundCue> {
        // Paused snapshots are ignored completely: the question keeps its key
        // and tick cursor, so resuming never replays the start chime or ticks
        // that were already played.
        if (state.paused) return emptyList()
        val key = when (state.phase) {
            Phase.QUESTION -> "Q:${state.roundIndex}:${state.questionIndex}"
            Phase.ROUND_RESULT -> "RR:${state.roundIndex}"
            Phase.FINAL -> "FINAL"
            else -> null
        }
        if (key == lastEventKey) return emptyList()

        val leavingQuestion = tickKey != null
        val cues = ArrayList<SoundCue>(2)
        if (state.phase == Phase.REVEAL && leavingQuestion && !timeUpPlayed &&
            lastRemainingMs in 0..TIME_UP_WINDOW_MS
        ) {
            // The timer ran out just before the reveal snapshot arrived;
            // the 100 ms ticker may not have sampled remaining <= 0 yet.
            timeUpPlayed = true
            cues += SoundCue(QuizSound.TIME_UP)
        }
        lastEventKey = key
        when (state.phase) {
            Phase.QUESTION -> {
                tickKey = key
                nextTick = 0
                timeUpPlayed = false
                lastRemainingMs = -1L
                cues += SoundCue(QuizSound.QUESTION_START)
            }

            Phase.ROUND_RESULT -> {
                tickKey = null
                cues += SoundCue(QuizSound.ROUND_RESULT)
            }

            Phase.FINAL -> {
                tickKey = null
                cues += SoundCue(QuizSound.FINAL)
            }

            else -> tickKey = null
        }
        return cues
    }

    /**
     * Background music plays only while a question is active: it keeps
     * playing through the answer updates of the same question, pauses with
     * the pause screen (resuming in place) and rewinds for everything else.
     */
    fun backgroundAction(state: GameStateSnapshot?): BackgroundMusicAction = when {
        state == null -> BackgroundMusicAction.STOP
        state.phase != Phase.QUESTION -> BackgroundMusicAction.STOP
        state.paused -> BackgroundMusicAction.PAUSE
        else -> BackgroundMusicAction.START
    }

    /**
     * Feed the remaining question time from the TV countdown ticker. Returns
     * ticks as thresholds are crossed plus the final signal at zero.
     */
    fun onCountdown(remainingMs: Long): List<SoundCue> {
        if (tickKey == null) return emptyList()
        lastRemainingMs = remainingMs
        var cues: ArrayList<SoundCue>? = null
        while (nextTick < TICK_THRESHOLDS_MS.size && remainingMs <= TICK_THRESHOLDS_MS[nextTick]) {
            if (cues == null) cues = ArrayList(2)
            cues += SoundCue(
                QuizSound.TICK,
                TICK_BASE_RATE + TICK_RATE_STEP * nextTick
            )
            nextTick++
        }
        if (remainingMs <= 0L && !timeUpPlayed) {
            timeUpPlayed = true
            if (cues == null) cues = ArrayList(1)
            cues += SoundCue(QuizSound.TIME_UP)
        }
        return cues ?: emptyList()
    }

    companion object {
        /**
         * Tick moments (remaining ms): every second from 10 s to 6 s, then
         * every half second from 5 s down to 0.5 s. 15 ticks in total.
         */
        val TICK_THRESHOLDS_MS: LongArray = longArrayOf(
            10_000, 9_000, 8_000, 7_000, 6_000,
            5_000, 4_500, 4_000, 3_500, 3_000, 2_500, 2_000, 1_500, 1_000, 500
        )
        const val TICK_BASE_RATE: Float = 1.0f
        const val TICK_RATE_STEP: Float = 0.07f
        private const val TIME_UP_WINDOW_MS: Long = 500L
    }
}
