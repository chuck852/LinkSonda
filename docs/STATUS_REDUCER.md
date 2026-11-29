# Probe status reducer — #25

`reduceProbeStatus` is the per-probe domain reducer. Each call supplies the previous reduction, current `ProbeContext`, profile `AlertThresholds`, current time, freshness window, enabled flag, execution lifecycle and an optional `ProbeStatusObservation`. Calls without an observation let freshness, context, lifecycle and enablement change between runs. A status describes how the probe meets its configured expectation on the current network.

| Input | Displayed status and confirmation | Effect on evidence |
| --- | --- | --- |
| Start, or change probe key or network | `UNKNOWN` | Clear evidence and raw results for the previous context. |
| First fresh `Matched` with no confirmed `DOWN` | `UP`, confirmed `UP` | End any failure streak. |
| Fresh `Failed` below the failure threshold, without confirmed `DOWN` | `PENDING`, keep confirmed `UNKNOWN` or `UP` | Increment the failure streak. |
| Fresh `Failed` reaches the failure threshold | `DOWN`, confirmed `DOWN` | Confirm the failure streak. A further failure keeps `DOWN` and ends any recovery streak. |
| Fresh `Matched` while confirmed `DOWN`, below the success threshold | `DOWN`, confirmed `DOWN` | Increment the recovery streak. |
| Fresh `Matched` while confirmed `DOWN` reaches the success threshold | `UP`, confirmed `UP` | Emit one `ProbeRecovery` (`RECOVERED`) for this observation. |
| `Skipped`, `Restricted` or `Inconclusive` | Keep the status from any still-fresh evidence | Record the raw result. Leave streaks and evidence time as they were. |
| Latest conclusive evidence expires | `UNKNOWN` | Clear confirmation and streaks. Retain raw results. |
| Disabled, or re-enabled without fresh evidence from a new observation | `UNKNOWN` | Clear confirmation and streaks on disable. A result from an already admitted run may still update the raw result while disabled. |

`PENDING` exposes a possible failure while retaining the last confirmed status. The recovery threshold applies after confirmed `DOWN`, so a shorter successful streak leaves the incident open. Neutral outcomes preserve streaks across gaps in evidence while the freshness window limits how long gaps can carry a conclusion forward.

Freshness is inclusive from `recordedAt` through `recordedAt + freshFor`. An expired observation may be retained for display but cannot build evidence. `ProbeState` carries the latest raw `Completed` and `Skipped` results and the freshness of the latest `Completed` result. `evidenceFreshness` tracks the last conclusive observation separately, so a recent restricted response can appear in details while the previous conclusion expires. `ProbeLifecycle` is supplied independently of availability, including `RUNNING` while `UNKNOWN`, `PENDING` or `DOWN` and during an already admitted run after disable.

Deliver observations in ascending order of a stable positive sequence scoped to `ProbeKey` (ID and revision), with the same sequence for every delivery of a row. The reducer carries that cursor across network changes for the same key. It ignores observations at or below the cursor. A row for another network on that key consumes its sequence without changing the current network's evidence. Rows for another key and rows dated in the future leave the cursor untouched. Within a context, observations older than the latest accepted raw result consume their sequence without changing the result or evidence. Distinct sequences can share a timestamp. Recovery is emitted in the call that crosses the success threshold and can be identified by its context, timestamp and sequence.

## Integration points

- Feed ordered Room result rows with stable IDs and pass the original result context. Use the network session boundary from #28 to reset evidence when two sessions share a network fingerprint.
- Read probe enablement and `AlertThresholds` from the selected profile. Feed execution lifecycle separately and evaluate freshness on an explicit tick.
- Derive the relevant control-group aggregate from fresh confirmed probe statuses before supplying the status to the adaptive theme. Diagnostic hypotheses and the display of their supporting evidence are a later part of #25. Foreground monitoring and notifications have separate integration work.
