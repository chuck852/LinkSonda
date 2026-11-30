# Control endpoint catalog

This document records the verification of candidate control endpoints for LinkSonda. It is a decision record, not a claim that any public service is available, reachable or suitable for monitoring. The machine-readable form is [catalog.json](endpoints/catalog.json) with [catalog.schema.json](endpoints/catalog.schema.json).

## Verification status

The initial review on 2026-11-28 checked documentation and terms. The `rt.ru` root redirected to a regional site and the `gosuslugi.ru` terms page returned an anti-bot shell during that review. These observations establish neither a diagnostic operation nor a provider policy.

On 2026-11-30 at 16:00 UTC, one connection per newly qualified control verified the exact transport or request contract on a development workstation with uncharacterized egress. Selectel completed a hostname- and certificate-verified TLS 1.2 handshake with no HTTP request. GitHub returned HTTP 200 and a 19-byte body for its documented public HTTPS GET, with verified TLS and no redirect. No load test or Russian physical-device measurement was performed. Regional availability requires the separately dated field procedure below.

## Rules

- Technical reachability is not permission. A successful response, the absence of a `429`, or a public "status" page does not authorize automated monitoring.
- Only official owner documentation is evidence. Third-party blogs and independent availability probes are not permission.
- #22 offers the 11 previously qualified DNS presets and the two new manual controls. A run starts on explicit user action. Quad9 remains region-gated, and `DISABLED`/`UNVERIFIED` entries remain non-runnable.
- External contract verification used only the two bounded operations above. The availability of a service from a specific network is a separate observation.
- The safe default is `DISABLED`. Unknown permission is not permission.

## Status model

| Status | Meaning | Traffic |
| --- | --- | --- |
| `UNVERIFIED` | Official terms were not found or do not settle the intended use. | None. Not eligible for a built-in profile. |
| `MANUAL_ONLY` | Ordinary, user-triggered use is consistent with the owner's documented purpose, but background or mass monitoring is not approved. | One user-initiated check, subject to the catalog interval and budget. |
| `BACKGROUND_APPROVED` | The owner explicitly permits unattended third-party monitoring at the documented rate. | Background scheduling allowed within the catalog budget. |
| `DISABLED` | OS-internal, owner-only, no third-party permission, or otherwise unsuitable. | None. |

`MANUAL_ONLY` is not a licence for a monitoring loop. The app must still use the shared admission controller, one in-flight request per target, jitter and the catalog interval. A `403`, `429`, `503` with `Retry-After`, CAPTCHA or an explicit anti-bot response stops automatic attempts for that group; it is not evidence of a network outage.

## Catalog fields

Each entry carries:

- owner/operator and `admissionGroup` (shared quota for aliases and related hosts);
- kind, protocol, exact address/port/path/method and expected response;
- regional group (`GLOBAL`, `RU`, `US`, `EU`) and any blocked regions;
- official source links and the verification date;
- allowed modes, minimum interval, daily budget and status reason;
- redirect and retry policy, limits and notes, including known aliases and caveats.

`dailyBudget` is a per-install engineering limit, not a provider quota. A zero budget means no traffic. The admission group is the unit for shared quotas; changing the hostname, port, protocol or IP address must not reset it.

## Provider summary

| Admission group | Candidates reviewed | Status | Documented basis |
| --- | --- | --- | --- |
| Android system validation | HTTP and HTTPS `generate_204` probes | `DISABLED` | AOSP OS-internal validation; use passive `NetworkCapabilities` instead. |
| Google Public DNS | UDP, DoH, DoT | `MANUAL_ONLY` | Free resolver with published per-client rate limits; no permission for background monitoring. |
| Cloudflare 1.1.1.1 | UDP, DoH, DoT | `MANUAL_ONLY` | Ordinary use is documented; security scanning may be rate-limited; no background permission. |
| Cloudflare captive portal | `cp.cloudflare.com` | `DISABLED` | Not in Cloudflare's documented captive-portal domain list. |
| Microsoft NCSI | current `connecttest.txt`, legacy `ncsi.txt`, DNS probe | `DISABLED` | Windows OS-internal, no third-party permission. |
| Quad9 | UDP, DoH, DoT | `MANUAL_ONLY` | Ordinary use is allowed; large-scale traffic requires prior contact; France is disabled. |
| AdGuard DNS | UDP, DoH, DoT | `DISABLED` | EULA prohibits automated requests/agents without written consent. |
| Cisco OpenDNS | UDP, DoH | `MANUAL_ONLY` | Cisco rate-limits at its discretion and restricts regular automated queries. |
| Yandex Public DNS | UDP, DoH, DoT (common variant) | `MANUAL_ONLY` | Personal non-commercial use only; other use needs prior written consent; automated access may be prohibited. |
| Selectel Speedtest | TLS with SNI `speedtest.selectel.ru`, port 443 | `MANUAL_ONLY` | A single user-triggered verified handshake is a narrower transport operation than the owner's advertised public HTTPS speed test. [Public speed test](https://selectel.ru/speedtest/) |
| GitHub REST meta | HTTPS GET `https://api.github.com/zen`, expect HTTP 200 | `MANUAL_ONLY` | Public unauthenticated operation, with a shared source-IP quota and API terms against excessive use. [Operation](https://docs.github.com/en/rest/meta/meta#get-the-zen-of-github) · [Rate limits](https://docs.github.com/en/rest/using-the-rest-api/rate-limits-for-the-rest-api) · [Terms](https://docs.github.com/en/site-policy/github-terms/github-terms-of-service#h-api-terms) |
| Russian public sites | `ya.ru`, `vk.com`, `mail.ru`, `gosuslugi.ru`, `ria.ru`, `rt.ru`, `sber.ru` | `DISABLED` | No monitoring permission; published terms restrict automated interaction, require consent, or no permission is published. |
| Russian carrier DNS | regional MTS, MegaFon, Beeline, T2, Rostelecom resolvers | `DISABLED` / `UNVERIFIED` (outside JSON) | Subscriber configuration data, often regional or private; no public resolver permission. |

`catalog.json` has **32 entries: 16 `MANUAL_ONLY`, 16 `DISABLED`, 0 `UNVERIFIED` and 0 `BACKGROUND_APPROVED`**. Russian carrier resolvers without usable public addresses remain outside the JSON. Android `NetworkCapabilities` provides separate passive validation.

### Composite profile coverage

The “Russia — network status” template uses system DNS, Selectel TLS and GitHub HTTPS for the basic run. The extended run includes a qualified Yandex UDP DNS check for the same question as system DNS. A qualified UDP check can also serve as a single bounded clarification after an observed system DNS failure. The profile name describes target selection. It does not describe the location of the phone, resolver or route.

Selectel measures a Russian hosting TLS endpoint. It does not read the advertised speed-test file or cover Russian public websites. GitHub measures its exact REST operation with no body read and no redirect. The report can relate that observation to the documented GitHub REST API Zen operation only. The source lists this one endpoint. Neither result describes an unrelated customer or GitHub function. Both groups have independent local ceilings of 300 seconds between series and four charged attempts per endpoint/group per day. Global application budgets still apply.

Public sites mentioned in Russian operators' published lists and other Russian public websites remain unqualified. The report shows those missing directions. The [operator material](https://media.mts.ru/internet/210833-belyj-spisok-interneta) describes a list, and does not authorize a specific endpoint operation. [T2 list](https://faces.t2.ru/promo/whitelist).

### Russian carrier DNS

MTS and MegaFon document different resolvers per federal district; some MegaFon addresses are private `10.x` addresses. Beeline, T2 and Rostelecom did not document a public recursive resolver service for third-party use in the reviewed official materials; subscriber addresses are normally assigned by DHCP. The separate Beeline DNS service is authoritative hosting, not a recursive resolver. None of these is documented for third-party use. MTS and MegaFon are therefore `DISABLED`; Beeline, T2 and Rostelecom are `UNVERIFIED` outside the JSON with no usable public address. They are deliberately not JSON catalog entries, because an entry without an approved address would invite a request that has no permission. This carrier summary is a non-authoritative exclusion note, not a catalog entry or an approval source. Do not query them.

## Passive Android validation

Android already validates the active network. LinkSonda should read `ConnectivityManager` and `NetworkCapabilities` instead of sending its own captive-portal request:

- `NET_CAPABILITY_VALIDATED` — the system completed its validation;
- `NET_CAPABILITY_CAPTIVE_PORTAL` — the system detected a captive portal;
- no validated capability — unknown or unvalidated, not automatically "down".

Official references: [NetworkCapabilities](https://developer.android.com/reference/android/net/NetworkCapabilities) and [Android network validation](https://source.android.com/docs/core/ota/modular-system/networking). This signal is passive from the app's point of view: the OS performs the traffic, it is not attributable to LinkSonda, and it does not prove that an arbitrary service, DNS resolver or region is reachable. It is not a catalog entry and costs zero app-originated requests, so it is not a `BACKGROUND_APPROVED` network target. It must not be used as a substitute for a verified control endpoint, and the app must not call hidden validation APIs or force a captive-portal login.

## Load model

The local model uses a 300-second minimum between manual series per install and infrastructure group. One bounded series can send comparable DNS operations to the same group. DNS group caps are at most 288 attempts/day, with lower caps of 120 for Google and 12 for Yandex. The two new web transport groups each allow four attempts/day. The shared installation budget is binding across groups. No catalog entry has background approval. [Series and budgets](PROBE_POLICY.md#планировщик-и-общий-бюджет).

| Installs | Requests/day per group | Average requests/s if spread evenly | Synchronized burst |
| ---: | ---: | ---: | ---: |
| 100 | 28,800 | 0.33 | 600 |
| 1,000 | 288,000 | 3.33 | 6,000 |
| 10,000 | 2,880,000 | 33.3 | 60,000 |

The burst column uses a conservative upper bound of six attempts in a synchronized installation series. A typical four-transport DNS comparison spends four of those attempts on the provider and two on system bootstrap. The policy's global ceiling of 6 attempts/minute and 1,000/24 h per install remains binding across groups. A local scheduler can spread requests within each installation. A shared public egress may still exceed a provider's limits when many installations start together. At the global cap, 10,000 installations can average about 116 attempts/s across groups.

### Shared CGNAT and VPN egress

If all installs share one public address (carrier CGNAT or a VPN exit), the provider sees the aggregate, not the per-install budget:

| Installs behind one egress | Shared-IP requests/s | Shared-IP burst |
| ---: | ---: | ---: |
| 100 | 0.33 | 600 |
| 1,000 | 3.33 | 6,000 |
| 10,000 | 33.3 | 60,000 |

A public resolver or captive-portal endpoint may rate-limit or block that address even when each individual installation follows its local interval. The app cannot enforce a global quota without a backend, so public targets must not be used for background monitoring and manual checks need jitter and a persistent limiter.

### Traffic estimate

Conservative per-exchange assumptions in decimal units (MB = 10^6 bytes): DoH/DoT 5 KB including TCP/TLS overhead, DNS over UDP/TCP 0.5 KB, HTTPS 204 2 KB assuming a reused connection. A cold HTTPS TLS handshake can be 5 KB or more, so the HTTPS column is a lower bound. The table is per admission group and per day.

| Installs | DoH/DoT at 288/day | DNS at 288/day | HTTPS at 288/day |
| ---: | ---: | ---: | ---: |
| 100 | 144 MB | 14.4 MB | 57.6 MB |
| 1,000 | 1.44 GB | 144 MB | 576 MB |
| 10,000 | 14.4 GB | 1.44 GB | 5.76 GB |

These estimates exclude retries, redirects, TLS session resumption and OS-level validation. They are another reason to keep the default budget small and to measure real traffic in #26.

## Russian manual verification scenario

Use the ordinary app and its explicit manual action. This is a low-volume owner-run measurement on physical Android.

1. Record device, OS, build commit, catalog version, local/UTC time, provider and connection type. Record the VPN, Private DNS, IP-family and NAT64 state when observable. Keep Russian Wi-Fi, Russian mobile and an optional VPN check as separate sessions. Allow the network and its context to settle after switching.
2. Use the “Russia — network status” profile and confirm the displayed target list and coverage. Start one basic run from Overview while foreground monitoring is stopped. Use the extended option for a separately planned session when the DNS comparison is needed. Respect the per-install and endpoint cooldown. Do not repeat solely to obtain a different outcome.
3. Open the saved report and record the session's context, coverage, protocol, observed stage, response code, available DNS facts, timing, and observed payload. Retain reasons for skipped steps and partial sessions. The app uses the shared execution gateway, admission ledger and the production runner path for every operation.
4. Stop on rate limits, explicit anti-bot or access-denied responses. Preserve the observed status and known server retry deadline, and apply the ledger's cooldown. Do not follow unqualified redirects or probe disabled targets. Keep response bodies, certificates, cookies, account information and credentials out of the evidence.

The run uses the normal bounded series. A contract check on a workstation, an AVD or a VPN exit does not fill a Russian physical-network row. An observed DNS answer or successful TLS handshake says only what that stage measured.

## Decisions and maintenance

- A catalog entry changes status only with a dated official source and a recorded decision. The verification date is not an expiry date; re-check terms before each release.
- The catalog is versioned with the app. A problematic target can be disabled by an app update; there is no remote configuration or backend.
- Promotion to `BACKGROUND_APPROVED` requires an explicit owner statement or an official terms page that clearly permits unattended third-party monitoring at the proposed rate. Technical availability alone is never enough.
- The app exposes the approved manual subset (Cloudflare, OpenDNS, Google and Yandex DNS, Selectel TLS and GitHub HTTPS). Quad9 stays region-gated. `DISABLED` and `UNVERIFIED` entries remain non-runnable.
