# LinkSonda

<img src="docs/branding/logo.png" alt="LinkSonda logo: a globe with a monitoring pulse" width="120">

[На русском](docs/README.ru.md)

LinkSonda is an Android project for diagnosing network and service availability. The published UI Developer Preview [`0.2.0`](https://github.com/chuck852/LinkSonda/releases/tag/v0.2.0) has the approved Material 3 design system, a four-tab navigation shell, a domain-backed checks list and details screen, a universal check editor for all P0 protocols, and localized settings with a first-run flow. The production overview starts empty and shows real results after a manual check; latest results and recent history are read from local Room storage and survive restart. Internal TCP Connect, TLS, system/direct DNS, HTTP/HTTPS, ICMP Echo, DoH and DoT transports are implemented and tested with controlled fakes, local servers and local child processes. A Room/DataStore storage layer stores profiles, results, network context and incidents locally; profiles and their checks are connected to the production UI, the endpoint catalog verification is documented separately, and built-in catalog activation remains gated by #20. The built-in updater uses `INTERNET` for GitHub Releases and `REQUEST_INSTALL_PACKAGES` only for a user-confirmed update; manual execution uses `INTERNET` for explicit checks through the shared admission controller. Background monitoring and visible incident history remain future work.

The [UI Developer Preview v0.2.0](https://github.com/chuck852/LinkSonda/releases/tag/v0.2.0) is the current published preview. The earlier [technical Developer Preview v0.1.0-dev.1](https://github.com/chuck852/LinkSonda/releases/tag/v0.1.0-dev.1) remains available. See the [v0.2.0 release notes](docs/releases/v0.2.0.md) for scope, signature and limitations.

## Build and install

Use JDK 25, Android SDK Platform 37.0, Build-Tools 36.0.0, and ADB. Set `JAVA_HOME` and `ANDROID_HOME` before running the Gradle Wrapper.

```bash
./gradlew testDebugUnitTest lintDebug assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -W -n io.github.chuck852.linksonda/.MainActivity
```

The APK supports Android 8.0 and later (min API 26, target API 37). Choose a device with `adb -s SERIAL` when several are connected. See the [build guide](docs/BUILDING.md) for SDK and CI commands.

[GitHub Releases](https://github.com/chuck852/LinkSonda/releases) is the distribution channel for approved builds. GitHub Actions builds a debug APK for pull requests and pushes to `main`. Download the `LinkSonda-debug` artifact from a successful run. CI uses a debug signing key and provides a build for development and testing.

## Project resources

- [Roadmap](ROADMAP.md) and [changelog](CHANGELOG.md)
- [Architecture](docs/ARCHITECTURE.md), [network transports](docs/NETWORK.md), [endpoint catalog](docs/ENDPOINTS.md), [in-app updates](docs/UPDATER.md), [navigation and overview](docs/NAVIGATION.md), [checks and details](docs/CHECKS.md), [check editor](docs/CHECK_EDITOR.md), [settings, localization and first run](docs/SETTINGS.md), [theme and design system](docs/THEME.md), and [contributing guide](CONTRIBUTING.md)
- [Security policy](SECURITY.md) and [code of conduct](CODE_OF_CONDUCT.md)

LinkSonda is licensed under the [Apache License 2.0](LICENSE). See [third-party notices](THIRD_PARTY_NOTICES.md) for dependencies and distributed build tooling.
