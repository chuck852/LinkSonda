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

## Room and network sessions

The result row and its status checkpoint commit in one transaction. Room's positive result ID establishes order. The fold uses the observation's own time for each row, then the view applies the current time once to age the checkpoint. For example, three failures at 0, 50 and 100 seconds with a 60-second freshness window confirm `DOWN` at 101 seconds. Keeping only the newest 60 seconds of rows would lose the first failure. Equal timestamps follow result IDs. A new row with a regressed timestamp stays in recent history and advances the cursor while leaving the last accepted outcome and streak unchanged. A clock earlier than the latest observation makes that observation stale in the view while the clock is behind.

A checkpoint is stored per profile membership for its current probe revision, policy epoch and network session. The admission boundary captures the membership before execution. Disable, re-enable, revision change, interval change and threshold change invalidate the epoch. A run finishing under an obsolete epoch or session keeps its raw row. It contributes no evidence to the new scope. Selecting another profile uses that profile's own independent memberships. Returning to it can show its own still-fresh checkpoint for the same scope.

The network session rotates on observed default-network transitions and fingerprint changes, including a return to the same fingerprint. Within the same Android boot, a process restart can restore the session when the default network handle and fingerprint still agree with the stored identity. A transition away and back to the very same handle while the process is stopped is outside the observations available to the app. When the boot count is unavailable, identity stays process-local.

The checkpoint retains counters, confirmation, evidence time and references to at most two raw rows. Room invalidations or new UI collectors read that bounded view and cannot emit `RECOVERED`. Only folding a newly inserted observation can create a recovery transition. The app currently projects the new status and has no recovery notification or incident consumer. A presentation tick evaluates age without writing a checkpoint. History retention and clearing still apply to the original rows. Schema 3 preserves all legacy rows for factual display and starts status evidence with new, scoped runs because legacy rows have no reliable session or policy epoch.

## Profile and group summary

Only enabled probes with fresh evidence and a confirmed `UP` or `DOWN` count as known. The same rule is applied to a whole selected profile, each group and each protocol.

| Enabled checks | Summary |
| --- | --- |
| All confirmed `UP` | `AVAILABLE` |
| All confirmed `DOWN` | `UNAVAILABLE` |
| Both `UP` and `DOWN`, or at least one known and one unknown | `PARTIAL` |
| All unknown, stale or unconfirmed, or zero enabled | `UNKNOWN` |
| `PENDING` with a fresh prior confirmation | Count the confirmation. The probe still shows pending and its factual latest outcome separately. |
| Disabled | Exclude from the summary and its denominator. |

The adaptive theme uses this confirmed profile summary. The status applies to the selected checks and their configured expectations. A profile can contain a single private service and its failure says nothing about general internet access.

## Diagnostic evidence

| Explanation | Supported input and limits |
| --- | --- |
| System DNS | Confirmed system DNS failure and a successful alternate DNS check for the same question and expectation. Resolver policy, caches and paths can differ. |
| Protocol filtering | A successful TCP check and a confirmed TLS failure at the same configured host and port and observed IP family. This supports a phase-specific difference. Endpoint addresses, certificate, TLS configuration and policy can differ. |
| Captive portal | Current Android network validation reports a captive portal. Android is the source of that observation. |
| Regional restrictions | Always returns `INSUFFICIENT`. [#81](https://github.com/chuck852/LinkSonda/issues/81) needs comparable observations and a separate interpretation contract and rule. [#20](https://github.com/chuck852/LinkSonda/issues/20) supplies measurement evidence. Editable group names have no geographic authority. |
| Service error | Observed HTTP 5xx with an unexpected-status outcome. A server or intermediary returned HTTP and the check's expectation was unmet. |

The UI shows the related checks and facts, their evaluation time and network, and the limits of each inference. Restricted responses and policy skips give no outage evidence. No diagnostic rule issues requests. Foreground monitoring, incident history and notifications have separate integration work.
