package io.github.chuck852.linksonda.ui.theme

import androidx.compose.runtime.saveable.Saver
import io.github.chuck852.linksonda.domain.AggregateStatus

/** How the app derives the root Material color scheme from the confirmed aggregate status. */
enum class ThemeMode {
    /** Backgrounds, surfaces, buttons and accents follow the confirmed aggregate status. */
    ADAPTIVE,

    /** Backgrounds and surfaces stay green-neutral; primary, secondary and tertiary accents follow status. */
    ACCENTS,

    /** The green LinkSonda scheme is used regardless of aggregate status. */
    STATIC,
}

/** User-selected brightness. [SYSTEM] follows the Android light/dark setting. */
enum class ThemeBrightness { SYSTEM, LIGHT, DARK }

/**
 * An aggregate status that has already been confirmed by the monitoring state reducer.
 *
 * The theme must not react to an individual probe failure or an in-flight manual check. Callers keep
 * the last confirmed value while a check is running and update this wrapper only after confirmation.
 */
@JvmInline
value class ConfirmedAggregateStatus(val value: AggregateStatus) {
    companion object {
        val Unknown = ConfirmedAggregateStatus(AggregateStatus.UNKNOWN)
    }
}

/** Keep the last confirmed status while a manual run is in flight. */
fun ConfirmedAggregateStatus.confirm(
    candidate: AggregateStatus,
    running: Boolean,
): ConfirmedAggregateStatus = if (running) this else ConfirmedAggregateStatus(candidate)

/**
 * Keeps the confirmed status across configuration changes, and across process recreation while
 * the execution layer still reports the run as in flight.
 *
 * Rotation during a manual run recreates the composition; without a saveable holder it would
 * initialize with the live (unconfirmed) candidate and the root theme would flash to a transient
 * status. Process recreation after the execution scope is gone has no in-flight state to restore,
 * so the caller must supply the authoritative history/running state before confirming a downgrade.
 */
val ConfirmedAggregateStatusSaver: Saver<ConfirmedAggregateStatus, String> = Saver(
    save = { status -> status.value.name },
    restore = { name ->
        ConfirmedAggregateStatus(
            AggregateStatus.entries.firstOrNull { it.name == name } ?: AggregateStatus.UNKNOWN,
        )
    },
)
