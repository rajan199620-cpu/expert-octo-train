package com.ankiwear.mobile

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The image import, kept by the app rather than by the screen that started it. A phone turned
 * (or the app left and reopened) mid-import gets a new screen; that screen finds the import
 * still running and then hears how it went. And a second import can't start over a running
 * one, whose half-written files it would clear away.
 */
object ImageImports {
    /** How an import ended: what to tell the user. */
    class Finished(val message: String)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _running = MutableStateFlow(false)
    private val _finished = MutableStateFlow<Finished?>(null)

    val running: StateFlow<Boolean> = _running.asStateFlow()

    /** The last import's outcome, until a screen has shown it ([consume]). */
    val finished: StateFlow<Finished?> = _finished.asStateFlow()

    /**
     * Runs [work] in the background unless an import is running already (false then). What it
     * returns, or the message of what it threw, becomes [finished].
     */
    fun start(work: () -> String): Boolean {
        if (!_running.compareAndSet(false, true)) return false
        _finished.value = null
        scope.launch {
            try {
                val message = try {
                    work()
                } catch (e: Exception) {
                    e.message ?: "The import failed."
                }
                _finished.value = Finished(message)
            } finally {
                _running.value = false
            }
        }
        return true
    }

    /** Marks [done] as shown; false when a screen already showed it. */
    fun consume(done: Finished): Boolean = _finished.compareAndSet(done, null)
}
