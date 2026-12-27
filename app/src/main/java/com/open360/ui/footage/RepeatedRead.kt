package com.open360.ui.footage

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Runs [read] one at a time. When it is asked for during a run, one more follows it, however often it
 * was asked for: the run under way may have passed what has changed since. To be used from one thread.
 */
internal class RepeatedRead(private val scope: CoroutineScope, private val read: suspend () -> Unit) {
    private var job: Job? = null

    /** Whether one more run follows the one under way, which may have passed what has changed since it began. */
    var isAskedAgain = false
        private set

    fun request() {
        if (job?.isActive == true) {
            isAskedAgain = true
            return
        }
        job = scope.launch {
            do {
                isAskedAgain = false
                read()
            } while (isAskedAgain)
        }
    }

    /** Drops the run under way, as what it reads is known to be out of date, and starts a new one. */
    fun restart() {
        job?.cancel()
        isAskedAgain = false
        request()
    }
}
