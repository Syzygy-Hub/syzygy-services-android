# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [3.5.7] - 2026-12-31

### Added
- `AndroidConnectivityProvider`, the Foundation `ConnectivityProvider`; the manifest adds `ACCESS_NETWORK_STATE`
- More keys are redacted, such as `passwd`, `otp`, `private_key`, `signature`, `x-goog-api-key` and `card_number`; `key` and `sig` in URL parameters
- `JWTAuthProvider`, `AuthenticatedNetworkClient`, `OkHttpNetworkClient`, `NetworkRemoteConfigProvider` and `ConsoleAnalyticsProvider` accept a Foundation `TimeProvider`
- The limits of the biometric check are documented

### Changed
- Requires Foundation 3.5.7.
- Built with Kotlin 2.4.21; apps on Kotlin 2.2 or later still compile
- Minimum Android raised from API 26 to 29. Android 8 and 9 apps must stay on 3.5.0.
- A redirect to another origin drops every header with a sensitive name, not only `Authorization`
- A sign-in during a refresh returns the newer token, also after a sign-out or while a rejected token is being removed, and a second `refresh()` at that moment joins the running one
- A token refresh to an `http` address fails with code `insecure_url` and sends nothing, except to `localhost` or `127.0.0.1`
- `ConsoleCrashReporter` stores breadcrumbs and custom keys already redacted, so `getBreadcrumbs()` and `getCustomKeys()` return them redacted

### Fixed
- `refresh()` returns only after the new token is stored, and a rejected refresh only after the old one is removed
- Redaction gives the same output on every platform: the whole URL fragment is hidden, a parameter name may also follow `;` or `?`, and URLs inside logged text, values, error messages, stack traces and breadcrumbs are redacted
- A logged string that starts with a URL is first redacted as one URL, so the rest of a secret with a space or a quote in it is no longer logged
- `AndroidDeviceProvider.isEmulator` recognises current emulators
- Redacting a string that already holds `<redacted>` leaves it as it is and still redacts the rest of the URL

## [3.5.0] - 2026-12-25

### Added
- `AuthenticatedNetworkClient`: bearer token for allowed `https` hosts, one refresh and resend on 401
- `TokenRefreshConfig` (form or JSON), single-flight refresh, `restore()`, `awaitPendingWrites()`
- `SecureStorageProvider`: AES-256-GCM with an Android Keystore key
- `BiometricAuthenticator` and `AndroidBiometricAuthenticator`
- Vendor-independent push: `DefaultPushProvider`, `PushAdapter`, received and tap listeners, `NotificationPayload.route`, optional token persistence
- `com.syzygy.services.testing` package
- WebSocket handshake headers and heartbeat; an app-supplied `OkHttpClient` for HTTP and WebSocket
- `jitpack.yml`

### Changed (breaking)
| Change | Migration |
|--------|-----------|
| Android Services is now Android-only: an AAR with `minSdk` 26, no longer a JVM jar. Same coordinates | Depend on it from an Android application or library module |
| Foundation 3.5.0 is required: storage is `suspend`, keys carry codecs, analytics values are `AnalyticsValue` | Use `StorageKey.string(..)` etc.; call storage from a coroutine; wrap values with `AnalyticsValue.of` |
| `JWTAuthProvider(storage, networkClient, refreshUrl)` | `JWTAuthProvider(context, TokenRefreshConfig(url))`. The body is now form encoded; use `TokenRefreshEncoding.JSON` to send JSON |
| `AuthError` cases | Now `RefreshNotConfigured`, `RefreshRejected`, `RefreshFailed`, `RefreshResponseInvalid`, `RefreshCancelled` |
| A failed refresh no longer signs out, except on 400 or 401 | Handle `AuthError.RefreshFailed` and retry later |
| `EncryptedStorageProvider` removed | `SecureStorageProvider(context)` |
| `SharedPreferencesStorageProvider()` was memory only | `SharedPreferencesStorageProvider(context)` persists; tests use `testing.InMemoryStorageProvider` |
| `ConsoleAnalyticsProvider`, `ConsoleCrashReporter`, `Breadcrumb`, `StubPushProvider` moved | Import from `com.syzygy.services.testing` |
| `ConsoleAnalyticsProvider` prints nothing by default | `ConsoleAnalyticsProvider(context)` (debuggable builds) or `debugLogging = true` |
| `BuildDeviceProvider` | `AndroidDeviceProvider(context)` |
| `PushProvider.unregisterToken()`, `handlePayload(String)` | `unregister()`, `handleNotification(map or JSON)`; `key=value` strings are no longer parsed |
| Services `WebSocketProvider` and `WebSocketConnectionState` removed | Use Foundation's: `connectionState` is a `StateFlow`, `messages` carries `WebSocketMessage` (no `binaryMessages`), send errors are `WebSocketError` |
| `connect(url, maxReconnectAttempts)` retried the first handshake | `connect(url)` throws at once; `maxReconnectAttempts` is a constructor parameter |
| POST and PATCH are no longer retried; 501 and 505 are not retried | Add an `Idempotency-Key` header to make a POST retryable |
| `maxRetries` now counts retries (default 3 = up to 4 attempts) | Lower it by one to keep the old number of attempts |
| `NetworkError` message is `HTTP <status>`; codes `client_error_<n>`, `server_error_<n>` | Read `statusCode` and `body` |
| Requests after `close()` throw `NetworkError(cancelled)`, not `IllegalStateException` | Catch `NetworkError` |
| Remote config no longer converts strings; `setValue` and `defaults` take `Any` | Send JSON numbers and booleans |
| A successful remote config fetch replaces earlier values: only defaults plus that response remain | Put fallback values in `defaults` |

### Fixed
- Requests no longer hang when the connection drops while the body is read
- WebSocket reconnects after a drop; binary frames are no longer duplicated as text
- Remote config reads numbers and booleans; a real JSON parser is used for config, tokens and payloads
- `maxRetries = 0` sends the request once
- Coroutine cancellation is rethrown
- `appVersion` is the app's version; one redaction list for headers, URLs, analytics and crash data

## [3.0.0] - 2026-10-06

### Changed
- CI migrated from inline workflow to Syzygy-Hub reusable workflow (`android-ci.yml`)
- Foundation dependency constraint updated to `>=3.0.0`

### Fixed
- Biometric TODO comments re-tagged to `TODO(Foundation-future)`
- Stale AGP migration comment removed
- `BackoffStrategy.kt` deprecated typealiases removed

---

## [1.2.0] - 2026-09-19

### Fixed
- `WebSocketProvider`: channels recreated on `connect()` — fixes non-functional channels after disconnect
- `WebSocketProvider`: `activeSocket` changed to `AtomicReference` — eliminates data race on concurrent access
- `ContractComplianceTest`: redundant `is` check removed — compiler warning eliminated
- Biometric KDoc comments added to stub methods

### Changed
- `TestBackoffClock` moved to test source — no longer ships in production artifact
- `DeviceProvider`: UUID falls back to exception on storage failure — no more silent in-memory fallback
- Foundation declared as `api` dependency — consumers no longer need separate Foundation declaration
- `RemoteConfigProvider`: logs warn on fetch failure, info on recovery
- PII redaction via `RedactionPolicy` — sensitive keys redacted at sink
- Canonical backoff policy: 500ms base, 2.0× multiplier, full jitter, 8 000ms cap, max 3 retries
- Foundation dependency updated to 1.2.0

## [1.1.0] - 2026-09-13

### Added

- Networking retry integration tests using MockWebServer (RetryIntegrationTest) — covers retry count, exponential backoff, recovery on Nth attempt, max retry ceiling
- Auth: Real token-refresh flow — HTTP POST to configurable `refreshUrl`, auto-refresh on expired JWT `exp` claim, refresh result updates stored token, failure clears tokens and emits `AuthState.Unauthenticated`
- RemoteConfig: Cache TTL — `cacheTtlSeconds` parameter (default 3600) on `NetworkRemoteConfigProvider`; `fetch()` returns cached data within TTL, hits network only when stale or empty
- WebSocket binary send tests — send `ByteArray` binary, receive binary via callback, mixed text+binary scenarios; `binaryMessages` Flow exposed on `WebSocketProvider` for reactive binary frame consumption
- BackoffClock interface added to main source; OkHttpNetworkClient constructor accepts optional `backoffClock` parameter for deterministic retry testing
- PushNotifications documentation — KDoc explaining real FCM integration steps; `NotificationPayload` builder/factory helper
- AGP migration path documentation — KDoc block in `build.gradle.kts` explaining why AGP is not used and what changes when migrating (tracked for v1.2.0)
- Contract compliance tests (`ContractComplianceTest`) — verifies every service implements the correct Foundation interface, can be instantiated, and primary method returns the expected type
- **DeviceServices (Item 1)**: `BuildDeviceProvider` now stores the device UUID under canonical key `"syzygy.device.uuid"` via `SharedPreferencesStorageProvider`; UUID is generated once on first access and retrieved on all subsequent calls — never regenerated when already stored (requires injecting a persistent StorageProvider; defaults to in-memory if not provided)
- **Persistence (Item 2)**: `SharedPreferencesStorageProvider.get()` and `EncryptedStorageProvider.get()` now throw `StorageTypeMismatchError` (a `SyzygyError` with code `decoding_failed`) when the deserializer throws, instead of silently swallowing the error; error message includes the key name and cause
- **NetworkClient (Item 3)**: `OkHttpNetworkClient` accepts an optional `logger: LoggerProtocol?` parameter (defaults to `null`, zero overhead when absent); logs request method, URL, headers minus `Authorization`, and body size at DEBUG; logs response status, elapsed time, and body size at DEBUG; logs HTTP errors at ERROR and transport errors at WARNING
- **Analytics (Item 4)**: `ConsoleAnalyticsProvider.sessionId` resets to a fresh UUID on every `reset()` call; `sessionId` is injected into every tracked event's properties under `"session_id"` key
- **CrashReporting (Item 5)**: `CrashReporter` interface gains `leaveBreadcrumb(message, metadata?)` and `clearBreadcrumbs()`; `ConsoleCrashReporter` stores the last 20 breadcrumbs in an `ArrayDeque` circular buffer (oldest evicted when full); breadcrumbs are included in `recordError` and `reportCrash` output
- **Dispose/cleanup (Item 7)**: `OkHttpNetworkClient` and `OkHttpWebSocketProvider` now implement `AutoCloseable`; `close()` cancels active jobs, shuts down the OkHttp dispatcher, evicts pooled connections, and closes channels; calls to `connect`/`execute`/`sendText`/`sendBinary` after `close()` throw `IllegalStateException`
- Added `canUseBiometric()` and `authenticateWithBiometric(reason:)` stub methods to `JWTAuthProvider` — returns `false`/`AuthState.Unauthenticated` with doc comments explaining real platform wiring (BiometricPrompt)
- Added `CONTRACT_TESTS.md` — canonical set of behaviour assertions every Services implementation must satisfy, organised by module

### Changed

- BackoffStrategy renamed to BackoffClock; ExponentialBackoffStrategy renamed to ExponentialBackoffClock for cross-platform naming consistency

### Fixed

- README install snippet version corrected to 1.1.0
- README version badge corrected to 1.1.0
- README banner updated to match cross-repo standard
- README modules table class names updated to v1.1.0 implementations
- Retry integration tests now inject TestBackoffClock to verify actual client retry behavior
- Persistence type-mismatch error now correctly names the requested type via reified generic (getTyped method on concrete providers)

## [1.0.0] - 2026-09-12

### Added

- NetworkClient interface and OkHttp-style coroutine HTTP client stub
- StorageProvider interface and SharedPreferences-backed key-value persistence
- AuthProvider interface and JWT token storage and refresh stub
- FileProvider interface and java.io.File-backed file I/O
- PushProvider interface and FCM token registration stub
- DeviceProvider interface and Android Build-based device info implementation
- RemoteConfigProvider interface and in-memory remote config store
- AnalyticsProvider interface and console analytics event logging stub
- CrashReporter interface and console crash logging stub
- WebSocketProvider interface and OkHttp-style WebSocket stub

[Unreleased]: https://github.com/Syzygy-Hub/syzygy-services-android/compare/3.5.7...HEAD
[3.5.7]: https://github.com/Syzygy-Hub/syzygy-services-android/compare/3.5.0...3.5.7
[3.5.0]: https://github.com/Syzygy-Hub/syzygy-services-android/compare/3.0.0...3.5.0
[3.0.0]: https://github.com/Syzygy-Hub/syzygy-services-android/compare/1.2.0...3.0.0
[1.2.0]: https://github.com/Syzygy-Hub/syzygy-services-android/compare/1.1.0...1.2.0
[1.1.0]: https://github.com/Syzygy-Hub/syzygy-services-android/compare/1.0.0...1.1.0
[1.0.0]: https://github.com/Syzygy-Hub/syzygy-services-android/releases/tag/1.0.0
