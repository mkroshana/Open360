package com.open360.core.control

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The self-timer. It is counted down by the app, which sends the photo command at the end: the
 * camera's own self-timer setting does not delay a photo taken by command (a GO 3S answered the
 * command in 3.1 s with and without a 3 s timer set).
 */
object SelfTimer {
    /** Seconds, 0 for off. */
    val choices: List<Int> = listOf(0, 3, 5, 10)

    fun label(seconds: Int): String = if (seconds <= 0) "Off" else "$seconds s"
}

/** Counts whole seconds down to a capture. One countdown at a time. */
class ShutterCountdown(private val scope: CoroutineScope) {
    private val _secondsLeft = MutableStateFlow<Int?>(null)

    /** The seconds still to go, or null when nothing is counting. */
    val secondsLeft: StateFlow<Int?> = _secondsLeft.asStateFlow()

    private var job: Job? = null

    val isCounting: Boolean get() = _secondsLeft.value != null

    /**
     * Counts [seconds] down and then calls [onDone] once. With nothing to count it is called at
     * once. Ignored while a countdown is already running.
     */
    fun start(seconds: Int, onDone: () -> Unit) {
        if (isCounting) return
        if (seconds <= 0) {
            onDone()
            return
        }
        _secondsLeft.value = seconds
        job = scope.launch {
            var left = seconds
            while (left > 0) {
                delay(1000)
                left--
                _secondsLeft.value = left.takeIf { it > 0 }
            }
            onDone()
        }
    }

    /** Stops the countdown without the capture. */
    fun cancel() {
        job?.cancel()
        job = null
        _secondsLeft.value = null
    }
}
