# Roadmap

The current foundation contains the Material 3 design system, the four-tab navigation shell, the overview, the domain-backed checks list and details, the universal check editor for all P0 protocols, localized settings with a first-run flow, internal TCP Connect, TLS, system/direct DNS, HTTP/HTTPS, ICMP Echo, DoH and DoT probe runners tested with controlled fakes, local servers and local child processes, a Gradle Wrapper build, JVM tests, and CI-generated debug APKs.

## Product priorities

- **P0 — Check the current network.** Run a small, editable profile from the phone and see which resources responded, returned an error, did not respond at a recorded stage, or were not checked. Use comparable history before reporting a change. Report possible impact on a service only when an explicit dependency links it to the measured resource. [Product scope](https://github.com/chuck852/LinkSonda/issues/85)
- **P0 — Monitor your own sites and servers.** Use an explicit monitoring session, resource-specific results, and confirmed status with thresholds. A profile can designate a resource as a network control. [Monitoring](https://github.com/chuck852/LinkSonda/issues/27)
- **P1 — Check a server or VPS over SSH.** Run bounded diagnostics from the selected host and keep its measurements separate from the phone's. [SSH connections](https://github.com/chuck852/LinkSonda/issues/93) · [Remote checks](https://github.com/chuck852/LinkSonda/issues/94)

The next work covers [session facts](https://github.com/chuck852/LinkSonda/issues/86), [operation admission and budgets](https://github.com/chuck852/LinkSonda/issues/87), and [simpler screens](https://github.com/chuck852/LinkSonda/issues/92). An editable [composite profile](https://github.com/chuck852/LinkSonda/issues/22) uses a small baseline and optional advanced checks from the [qualified catalog](https://github.com/chuck852/LinkSonda/issues/20). The [run plan](https://github.com/chuck852/LinkSonda/issues/88) and [availability report](https://github.com/chuck852/LinkSonda/issues/89) build on those contracts. Cause inference is tracked separately in [#81](https://github.com/chuck852/LinkSonda/issues/81).

Follow issue status on [LinkSonda Development, Project #5](https://github.com/users/chuck852/projects/5).

| Milestone | Planned work |
| --- | --- |
| [Technical Preview v0.1.0-dev.1](https://github.com/chuck852/LinkSonda/issues?q=is%3Aissue+milestone%3Av0.1.0-dev.1) | Published starter-screen APK for development testing, with a debug signature and no network functionality. |
| [Developer Preview v0.2.0](https://github.com/chuck852/LinkSonda/issues?q=is%3Aissue+milestone%3Av0.2.0) | Published debug-signed UI preview with the Material 3 design system, four-tab navigation, domain-backed checks and details, universal check editor, localized settings and first-run flow. No network functionality. |
| [Alpha](https://github.com/chuck852/LinkSonda/issues?q=is%3Aissue+milestone%3Av0.3.0) | Manual probes against verified targets, configurations, and a signed installable APK |
| [Beta](https://github.com/chuck852/LinkSonda/issues?q=is%3Aissue+milestone%3Av0.4.0) | Explicit background sessions, local monitoring history, and device sleep testing |
| [Release candidate](https://github.com/chuck852/LinkSonda/issues?q=is%3Aissue+milestone%3Av1.0.0) | Device coverage, battery and traffic measurements, and upgrade testing |
| [Stable](https://github.com/chuck852/LinkSonda/issues?q=is%3Aissue+milestone%3Av1.0.0) | Signed distribution after regression testing |
| [v1.1.0](https://github.com/chuck852/LinkSonda/issues?q=is%3Aissue+milestone%3Av1.1.0) | Advanced protocols, graphs, presets and diagnostics |
| [v1.2.0](https://github.com/chuck852/LinkSonda/issues?q=is%3Aissue+milestone%3Av1.2.0) | Android widgets, Quick Settings and protocol research |

Scope and release timing depend on verification and maintainer review. Approved APKs are distributed through [GitHub Releases](https://github.com/chuck852/LinkSonda/releases). F-Droid is deferred. Public probes follow the [probe policy](docs/PROBE_POLICY.md).
