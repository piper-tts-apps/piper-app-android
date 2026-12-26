package dev.ihorshevchuk.piper.tts

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SynthesisGateTest {

    @Test
    fun currentRequestDelivers() {
        val gate = SynthesisGate()
        val token = gate.beginRequest()
        assertTrue(gate.shouldDeliver(token))
    }

    @Test
    fun stopInvalidatesCurrentRequest() {
        val gate = SynthesisGate()
        val token = gate.beginRequest()
        gate.requestStop()
        assertFalse(gate.shouldDeliver(token))
    }

    @Test
    fun newRequestSupersedesOld() {
        val gate = SynthesisGate()
        val old = gate.beginRequest()
        val current = gate.beginRequest()
        assertNotEquals(old, current)
        assertFalse(gate.shouldDeliver(old))
        assertTrue(gate.shouldDeliver(current))
    }

    @Test
    fun newRequestAfterStopDeliversAndOldStaysStopped() {
        // The stale-audio race: an utterance is stopped, then a new
        // request begins while the old one is still synthesizing. The
        // new request must deliver; the old one must not resume.
        val gate = SynthesisGate()
        val old = gate.beginRequest()
        gate.requestStop()
        val current = gate.beginRequest()
        assertFalse(gate.shouldDeliver(old))
        assertTrue(gate.shouldDeliver(current))
    }

    @Test
    fun idleStopDoesNotPoisonNextRequest() {
        val gate = SynthesisGate()
        gate.requestStop()
        val token = gate.beginRequest()
        assertTrue(gate.shouldDeliver(token))
    }

    @Test
    fun stopAfterCompletionDoesNotPoisonNextRequest() {
        val gate = SynthesisGate()
        gate.beginRequest()
        gate.requestStop()
        val token = gate.beginRequest()
        assertTrue(gate.shouldDeliver(token))
    }

    @Test
    fun unknownTokenNeverDelivers() {
        val gate = SynthesisGate()
        assertFalse(gate.shouldDeliver(0L))
        gate.beginRequest()
        assertFalse(gate.shouldDeliver(0L))
    }
}
