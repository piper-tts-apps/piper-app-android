package dev.ihorshevchuk.piper.tts

/**
 * Per-request generation gate for synthesis delivery.
 *
 * Each synthesis request takes a generation token from [beginRequest];
 * beginning a new request supersedes every earlier token, and
 * [requestStop] invalidates the current token. A request may deliver
 * audio only while [shouldDeliver] holds for its token.
 *
 * This replaces a single shared stop flag: with a flag, a new request
 * arriving while a stopped utterance is still synthesizing clears the
 * flag at entry, and the old utterance resumes delivering audio to its
 * callback. With generations, the new request supersedes the old one
 * instead of un-stopping it, and a stop that lands while nothing is
 * active cannot cancel a request that begins afterwards.
 *
 * Thread-safe; all state transitions are serialized on this instance.
 * Pure JVM - unit-testable.
 */
class SynthesisGate {

    private var latestGeneration = 0L
    private var currentStopped = false

    /**
     * Starts a new request generation, superseding all earlier ones,
     * and returns its token. The new generation starts un-stopped even
     * if a stop was requested before it began.
     */
    @Synchronized
    fun beginRequest(): Long {
        latestGeneration += 1
        currentStopped = false
        return latestGeneration
    }

    /**
     * Invalidates the current generation, if any. A request that begins
     * after this call is unaffected.
     */
    @Synchronized
    fun requestStop() {
        if (latestGeneration != 0L) {
            currentStopped = true
        }
    }

    /** True only while [token] is the latest generation and not stopped. */
    @Synchronized
    fun shouldDeliver(token: Long): Boolean =
        token != 0L && token == latestGeneration && !currentStopped
}
