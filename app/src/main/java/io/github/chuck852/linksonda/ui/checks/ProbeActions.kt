package io.github.chuck852.linksonda.ui.checks

import io.github.chuck852.linksonda.domain.ProbeKey

/**
 * UI boundary for actions that need the runner and the check editor.
 *
 * Null means the network engine is not connected in this build and the action is shown disabled.
 * The details screen never starts a probe or persists an edit by itself.
 */
data class ProbeActions(
    val onRetry: ((ProbeKey) -> Unit)? = null,
    val onCancel: ((ProbeKey) -> Unit)? = null,
    val onEdit: ((ProbeKey) -> Unit)? = null,
)
