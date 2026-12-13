# GitLab CI Usage

Onionroute-Lite uses GitLab as its canonical source repository. The pipeline is intentionally **manual-only**: GitLab creates it only when an owner selects **Build → Pipelines → Run pipeline** in the GitLab interface. Pushes, merge requests, tags, schedules, triggers, and API events do not create a pipeline.

| Manual job | Purpose | Output | Important limit |
| --- | --- | --- | --- |
| `android_verify` | Validates F-Droid/Fastlane metadata, builds all native binaries, and builds the debug and ARM release APKs with Java 17, Go 1.21.13, Android API 34, and NDK r26d. | Debug APK, release APK, and lint report. | A metadata, native-build, lint, or release-validation failure fails this one combined job; it creates no GitLab release or tag and commits nothing. |

`android_verify` replaces the former separate metadata, debug-build, and release-build jobs so maintainers choose one Android validation action instead of three. The optional emulator test was removed because it required a specialized KVM runner and was not part of the required release-validation path.

There is no scheduled or automated bridge-health job: the former Bridge Health system (bridge tests, candidate fetching, and the runtime `alive_bridges.json` fetch in the app) was removed. Built-in bridges live in `Constants.kt` and change only through reviewed source commits; users can also import custom bridges via QR code or paste.
