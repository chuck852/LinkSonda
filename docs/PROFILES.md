# Monitoring profiles — public #22

Profiles are stored locally in Room and connected to the production UI. The screen-level flow is:

- **Presets tab** lists user profiles and a collapsed built-in section with the 11 approved manual presets.
- **Create** saves a new profile with no checks and the product defaults.
- **Edit** changes the name, schedule, thresholds, notifications and groups, and can add, edit or delete checks.
- **Copy** creates an independent snapshot with a new profile id and new probe ids and revisions.
- **Activate** stores the selected profile id in settings. It does not start monitoring.
- **Delete** removes the profile and its checks from this device; deleting the active profile clears the selection.

The built-in section exposes qualified `MANUAL_ONLY` presets and the editable **Russia — network status** composition. The versioned template references typed catalog entries and the local system DNS check. Selecting it opens an existing editable instance or creates one, then activates the selected instance. The name selects a set of controls. Its region does not indicate where the device or route is located. Individual presets remain available. [Catalog and qualification](ENDPOINTS.md)

Basic and extended membership is stored per check, independently of its control role and background approval. The editor recalculates coverage as enabled, exact qualifying components change. A newer template can be previewed and applied explicitly. Existing settings, edited and disabled checks, roles, removed-component decisions and history remain in the instance. Added checks start disabled.

## Defaults and inheritance

A new profile starts with:

| Setting | Value |
| --- | --- |
| Configured interval | 60 s |
| Maximum concurrent checks | 4 |
| Consecutive failures to DOWN | 3 |
| Consecutive successes to recover | 2 |
| Incident notifications | Off |
| Checks and groups | Empty |

Copying is **snapshot inheritance**, not a live link. Every copied probe receives a new `ProbeId` and revision 1, and group membership is remapped to those ids. Editing the copy never mutates the source or a future built-in original. The source must still be copied with a new id; the domain operation in `ProfileOperations.kt` owns this rule.

## Turning off an individual check

In Presets, open **Edit profile** and turn off the check in the Checks section. The setting is saved immediately for that profile. The check keeps its configuration, revision, group and history. Its details remain available, with Run again and the saved check's editor test disabled until it is turned back on.

Composite runs exclude checks that are disabled in their starting profile snapshot. Editing the instance changes the next plan. Saved retries and monitoring use the current enablement. Disabled checks are excluded from coverage totals and can be identified in a report. Profiles with all checks disabled show an explicit empty execution state.

A user profile copy starts with the source's switch settings and gets its own probe IDs. Later changes apply only to the edited profile. Built-in presets are enabled by default when copied.

## Intervals, groups and restrictions

The configured interval is a user target, not a promise of execution frequency. A future monitoring engine and the shared admission controller may run checks less often because of endpoint policies, load limits, Doze, network changes or cooldowns. The editor shows both the configured interval and this distinction.

Cycle presets are 10 s, 60 s and 300 s. A custom cycle accepts 10 to 86400 whole seconds. Target admission and cooldown still apply to every attempt. For the #27 build, the production catalog and ordinary custom targets have no background approval.

Groups are created with their first check. A group can be renamed; it disappears when its last check is removed. Existing ungrouped checks are shown in a localized "Ungrouped" group without changing the stored profile. The effective settings card shows the configured interval and concurrency limit, and states that actual execution can be less frequent.

## Empty and missing states

- With no active profile, Overview and Checks show a path to **Open profiles**; no group, check or result is invented.
- A profile with no checks keeps honest empty states in Overview, Checks and the profile editor.
- If a selected profile was deleted or is no longer present, the stale selection resolves to no active profile rather than a fabricated one.
- First run offers the composite template and stored profiles. Choosing a template creates and selects an instance. Choosing manual checks keeps the selection empty. Selecting a profile sends no traffic and starts no monitoring.
- A check editor opened from a profile targets that profile, including a profile that is not active.

Saving, copying or activating a profile starts no requests or background work. The overview shows the active profile's saved results. A manual run or an explicit editor test uses the shared admission controller.

## Persistence and tests

`RoomProfileRepository` remains the storage boundary. `MainActivity` observes `observeProfiles()` and persists edits, copies and deletes. `ProfileEditorState` validates name, interval, concurrency and thresholds before a profile is saved. Probe checks continue to use the revision rules in `STORAGE.md`.

Covered by JVM tests:

- `ProfileOperationsTest`: defaults, deep-copy independence, new probe ids/revisions, add/replace/move, empty-group removal, rename rules.
- `ProfileEditorStateTest`: round-trip, valid settings, cycle presets and custom intervals, field errors.
- `ProfileOverviewTest`: active profile projection, groups, ungrouped checks, no invented results, empty profile.
- `AppNavigationTest`: profile editor route and check editor target profile survive recreation.
- `ProbeEditorStateTest`: blank group name blocks saving.

`./gradlew testDebugUnitTest lintDebug assembleDebug assembleRelease` is the final local gate. E2E verification must use controlled fixtures and must not contact public endpoints.
