package com.bfr.buddyxbox

import kotlin.random.Random

/**
 * Supervised autonomous roaming. Pure logic: [step] takes the sensor picture and returns wheel speeds
 * plus events; [MainActivity] does the I/O. A handler with the controller must supervise; any input
 * takes control back.
 *
 *   FORWARD  drive slowly with a gentle random curve; occasionally PAUSE to look around
 *   TURN     rotate in place away from an obstacle until the front is clear
 *   BACKUP   reverse briefly when something is very close in front (and the back is clear)
 *   ENGAGE   someone was seen: stop, greet, let the head track them, then turn away
 */
class Wanderer(private val random: Random = Random.Default) {

    enum class State { FORWARD, TURN, BACKUP, PAUSE, ENGAGE }

    data class Params(
        val speed: Float,           // m/s
        val turnRate: Float,        // deg/s
        val avoidMm: Int,
        val backStopMm: Int,
        val maxMs: Long,
        val engageMs: Long,
        val reengageMs: Long,
    )

    data class Step(
        val linear: Float,
        val angular: Float,
        val engageStarted: Boolean = false,
        val timedOut: Boolean = false,
    )

    var state = State.FORWARD
        private set
    var active = false
        private set

    private var startedMs = 0L
    private var stateUntil = 0L
    private var nextCurveMs = 0L
    private var curve = 0f
    private var turnDir = 1f
    private var lastEngageEndMs = Long.MIN_VALUE / 2

    fun start(now: Long) {
        active = true
        startedMs = now
        lastEngageEndMs = Long.MIN_VALUE / 2
        enter(State.FORWARD, now, 0)
        nextCurveMs = now
    }

    fun stop() { active = false }

    /**
     * @param front nearest obstacle ahead in mm, or null if nothing in range
     * @param back  nearest obstacle behind in mm, or null
     * @param personSeen a face/person is currently detected
     * @param busy  talking/listening: keep engaging and don't move
     */
    fun step(now: Long, p: Params, front: Int?, back: Int?, personSeen: Boolean, busy: Boolean): Step {
        if (!active) return Step(0f, 0f)
        if (now - startedMs >= p.maxMs) { active = false; return Step(0f, 0f, timedOut = true) }

        val frontBlocked = front != null && front < p.avoidMm
        val frontVeryClose = front != null && front < p.avoidMm / 2
        val backClear = back == null || back > p.backStopMm

        // A person takes priority over roaming (but not over backing away from something very close).
        if (state != State.ENGAGE && state != State.BACKUP && personSeen && now - lastEngageEndMs >= p.reengageMs) {
            enter(State.ENGAGE, now, p.engageMs)
            return Step(0f, 0f, engageStarted = true)
        }

        return when (state) {
            State.ENGAGE -> {
                if (busy) stateUntil = maxOf(stateUntil, now + 1000)
                if (now >= stateUntil) {
                    lastEngageEndMs = now
                    startTurn(now, p, minMs = 1500, maxMs = 3000)
                }
                Step(0f, 0f)
            }
            State.PAUSE -> {
                if (now >= stateUntil) enter(State.FORWARD, now, 0)
                Step(0f, 0f)
            }
            State.BACKUP -> {
                if (now >= stateUntil || !backClear) { startTurn(now, p, 1200, 2500); Step(0f, 0f) }
                else Step(-p.speed * 0.8f, 0f)
            }
            State.TURN -> {
                if (now >= stateUntil) {
                    if (frontBlocked) stateUntil = now + 800 else enter(State.FORWARD, now, 0)
                }
                if (state == State.TURN) Step(0f, turnDir * p.turnRate) else Step(0f, 0f)
            }
            State.FORWARD -> when {
                frontVeryClose && backClear -> { enter(State.BACKUP, now, 1000); Step(0f, 0f) }
                frontBlocked -> { startTurn(now, p, 1000, 2500); Step(0f, turnDir * p.turnRate) }
                else -> {
                    if (now >= nextCurveMs) {
                        curve = (random.nextFloat() * 2f - 1f) * 15f
                        nextCurveMs = now + 3000 + random.nextLong(3000)
                        if (random.nextFloat() < PAUSE_CHANCE) { enter(State.PAUSE, now, 2000); return Step(0f, 0f) }
                    }
                    Step(p.speed, curve)
                }
            }
        }
    }

    private fun startTurn(now: Long, p: Params, minMs: Long, maxMs: Long) {
        turnDir = if (random.nextBoolean()) 1f else -1f
        enter(State.TURN, now, minMs + random.nextLong(maxMs - minMs + 1))
    }

    private fun enter(s: State, now: Long, durationMs: Long) {
        state = s
        stateUntil = now + durationMs
    }

    companion object {
        private const val PAUSE_CHANCE = 0.15f
    }
}
