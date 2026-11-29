package io.github.chuck852.linksonda.network

import io.github.chuck852.linksonda.domain.ProbeRequest
import io.github.chuck852.linksonda.domain.ProbeRunner
import kotlin.reflect.KClass

/** Maps a request family to the runner that handles it. No reflection scanning and no fallback. */
internal class ProbeRunnerRegistry(
    private val runners: Map<KClass<out ProbeRequest>, ProbeRunner>,
) {
    fun runnerFor(request: ProbeRequest): ProbeRunner? = runners[request::class]
}
