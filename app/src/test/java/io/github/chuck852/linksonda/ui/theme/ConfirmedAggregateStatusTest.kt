package io.github.chuck852.linksonda.ui.theme

import io.github.chuck852.linksonda.domain.AggregateStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class ConfirmedAggregateStatusTest {
    @Test
    fun keepsPreviousStatusWhileARunIsInFlight() {
        val previous = ConfirmedAggregateStatus(AggregateStatus.AVAILABLE)

        val result = previous.confirm(AggregateStatus.UNAVAILABLE, running = true)

        assertEquals(previous, result)
    }

    @Test
    fun confirmsCandidateAfterTheRunCompletes() {
        val previous = ConfirmedAggregateStatus(AggregateStatus.AVAILABLE)

        val result = previous.confirm(AggregateStatus.PARTIAL, running = false)

        assertEquals(AggregateStatus.PARTIAL, result.value)
    }
}
