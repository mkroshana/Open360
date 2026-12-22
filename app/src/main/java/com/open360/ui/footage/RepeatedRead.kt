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
    private var askedAgain = false

    fun request() {
        if (job?.isActive == true) {
            askedAgain = true
            return
        }
        job = scope.launch {
            do {
                askedAgain = false
                read()
            } while (askedAgain)
        }
    }

    /** Drops the run under way, as what it reads is known to be out of date, and starts a new one. */
    fun restart() {
        job?.cancel()
        askedAgain = false
        request()
    }
}
