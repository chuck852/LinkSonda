package io.github.chuck852.linksonda.ui.theme

import androidx.compose.runtime.saveable.SaverScope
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

    @Test
    fun firstCompositionDuringARunStartsUnknownInsteadOfLiveCandidate() {
        val initial = initialConfirmedAggregateStatus(AggregateStatus.PARTIAL, running = true)

        assertEquals(AggregateStatus.UNKNOWN, initial.value)
    }

    @Test
    fun firstCompositionWhileIdleUsesTheLiveCandidate() {
        val initial = initialConfirmedAggregateStatus(AggregateStatus.AVAILABLE, running = false)

        assertEquals(AggregateStatus.AVAILABLE, initial.value)
    }

    @Test
    fun restoredStatusIsKeptWhenCompositionStartsDuringARun() {
        val scope = SaverScope { true }
        val confirmed = ConfirmedAggregateStatus(AggregateStatus.AVAILABLE)

        val saved = ConfirmedAggregateStatusSaver.run { scope.save(confirmed) }
        val restored = requireNotNull(
            ConfirmedAggregateStatusSaver.restore(requireNotNull(saved)),
        )
        val duringRun = restored.confirm(AggregateStatus.PARTIAL, running = true)

        assertEquals(AggregateStatus.AVAILABLE, duringRun.value)
    }

    @Test
    fun unknownSavedNameRestoresAsUnknownInsteadOfCrashing() {
        val restored = requireNotNull(ConfirmedAggregateStatusSaver.restore("NOT_A_STATUS"))

        assertEquals(AggregateStatus.UNKNOWN, restored.value)
    }
}
