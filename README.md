[![Android](https://img.shields.io/badge/Android-Kotlin-3DDC84?style=flat)](https://developer.android.com) [![Kotlin](https://img.shields.io/badge/Kotlin-2.1%2B-7F52FF?logo=kotlin&logoColor=white&style=flat)](https://kotlinlang.org) [![CI](https://img.shields.io/github/actions/workflow/status/Syzygy-Hub/syzygy-services-android/ci.yml?label=ci&style=flat)](https://github.com/Syzygy-Hub/syzygy-services-android/actions/workflows/ci.yml) [![Version](https://img.shields.io/badge/version-3.5.7-D85A30?style=flat)](https://github.com/Syzygy-Hub/syzygy-services-android/releases) [![License](https://img.shields.io/badge/License-MIT-green?style=flat)](LICENSE)

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="https://raw.githubusercontent.com/Syzygy-Hub/.github/main/brand/assets/banners/syzygy-banner-dark-1200.png">
  <img src="https://raw.githubusercontent.com/Syzygy-Hub/.github/main/brand/assets/banners/syzygy-banner-light-1200.png" alt="Syzygy" width="600">
</picture>

# syzygy-services-android

Concrete I/O service implementations for the Syzygy Android ecosystem — networking, persistence, auth, file management, push notifications, device services, remote config, analytics, crash reporting, WebSocket, and online/offline detection.

## About

syzygy-services-android is the I/O layer for Syzygy Android apps: the concrete implementations of Foundation's contracts for networking, storage, authentication, connectivity and WebSockets, plus files, push notifications, device information and remote config. It depends on Foundation only, never on Core. Every service sits behind an interface, so you can swap it in tests or production.

### Ecosystem

Part of the Syzygy cross-platform mobile ecosystem. See the [ecosystem architecture](https://github.com/Syzygy-Hub/.github/blob/main/engineering/architecture/syzygy-ecosystem.md).

## Platforms

| Platform | Min Version | Package Manager | Status |
|---|---|---|---|
| Android | API 26+ | JitPack | ✅ Supported |

## Requirements

- An Android project (the artifact is an AAR), `minSdk` 26+
- Kotlin 2.1+
- JDK 17+

### Dependencies

- `syzygy-foundation-android` 3.5.0
- `kotlinx-coroutines-core` 1.9.0
- OkHttp 4.12.0

## Installation

**Step 1:** Add JitPack to `settings.gradle.kts`:

```kotlin
maven { url = uri("https://jitpack.io") }
```

**Step 2:** Add the dependency to your Android module's `build.gradle.kts`:

```kotlin
implementation("com.github.Syzygy-Hub:syzygy-services-android:3.5.7")
```

## Architecture

**Module structure:**

- `syzygy-services-android` — one Android library (AAR); a package per module under `com.syzygy.services`

**Depends on:** syzygy-foundation-android

**Used by:** apps, such as syzygy-base-android

## Modules

All packages start with `com.syzygy.services`.

| Module | Package | Interface | Implementation |
|--------|---------|-----------|----------------|
| Networking | `networking` | `NetworkClientProtocol` | `OkHttpNetworkClient`, `AuthenticatedNetworkClient` |
| Persistence | `persistence` | `StorageProvider` | `SecureStorageProvider`, `SharedPreferencesStorageProvider` |
| Auth | `auth` | `AuthProvider`, `BiometricAuthenticator` | `JWTAuthProvider`, `AndroidBiometricAuthenticator` |
| File Management | `filemanagement` | `FileProvider` | `JavaFileProvider` |
| Push Notifications | `pushnotifications` | `PushProvider`, `PushAdapter` | `DefaultPushProvider` |
| Device Services | `deviceservices` | `DeviceProvider` | `AndroidDeviceProvider` |
| Remote Config | `remoteconfig` | `RemoteConfigProvider` | `NetworkRemoteConfigProvider` |
| WebSocket | `websocket` | `WebSocketProvider` (Foundation) | `OkHttpWebSocketProvider` |
| Crash Reporting | `crashreporting` | `CrashReporter` | your own |
| Connectivity | `connectivity` | `ConnectivityProvider` (Foundation) | `AndroidConnectivityProvider` |
| Testing | `testing` | | `InMemoryStorageProvider`, `ConsoleAnalyticsProvider`, `ConsoleCrashReporter`, `StubPushProvider`, `StubPushAdapter` |

### Redaction

Secrets are hidden as `<redacted>` in logged headers and URLs, URLs inside text and error messages, event and screen names, analytics properties and traits, crash metadata and breadcrumbs, by key name (ignoring case, `-` and `_`): passwords, tokens, API keys, cookies, signatures, card and similar fields. In a URL, the userinfo and a non-empty fragment (whole) are hidden, and in query parameters `key` and `sig` are hidden too. Inside text a URL ends at white space, a quote or an angle bracket. Text that starts with a URL is first treated as one whole URL, so a space inside a secret does not end it; this can hide more of the text after the URL than needed. An existing `<redacted>` is left as it is.

### Clocks

Whatever Services reads the time for (token expiry, remote config age, crash and breadcrumb timestamps, log timing, in-memory doubles) accepts a Foundation `TimeProvider`, for tests and demos; the system clock is the default. Retry back-off is unaffected.

## Usage

### Sign-in and token refresh

```kotlin
val auth = JWTAuthProvider(
    context,
    TokenRefreshConfig(
        endpoint = "https://auth.example.com/oauth/token",
        clientId = "my-app",
        encoding = TokenRefreshEncoding.FORM,
    ),
)

scope.launch {
    auth.restore() // state now reflects the stored token
    auth.authenticate(AuthToken(accessToken = "...", refreshToken = "..."))
    auth.awaitPendingWrites()
}
```

`refresh()` posts `grant_type=refresh_token` and never follows a redirect. The endpoint must be `https`; `http` works only for a development server on `localhost` or `127.0.0.1`, and any other `http` address fails with code `insecure_url` before anything is sent. It returns only after the new token is stored (a failed write is logged and the token still returned), and a rejected refresh throws only after the old token is removed. Calls made while a refresh is running share one request. A sign-in or sign-out during it wins: only the calls that joined before the new sign-in get the newer token or `cancelled`. A `refresh()` made after a new sign-in starts its own refresh and does not join the old one. Only HTTP 400 or 401 signs the user out; network errors, timeouts, other statuses and unreadable responses keep the token. It throws `AuthError`.

### HTTP

```kotlin
val api = AuthenticatedNetworkClient(
    base = OkHttpNetworkClient(),
    auth = auth,
    allowedHosts = listOf("api.example.com", "*.internal.example.com"),
)

scope.launch {
    val response = api.execute(NetworkRequest("https://api.example.com/me", NetworkMethod.GET))
}
```

The token is sent only over `https` to an allowed host. `*.example.com` matches subdomains, not `example.com` itself.

When `OkHttpNetworkClient` follows a redirect to another origin (scheme, host or port), it drops every header with a sensitive name (the [redaction](#redaction) list, so `Authorization`, `Cookie`, `X-Api-Key` and so on), also if a later redirect comes back. Cookies from your client's cookie jar and headers your own network interceptors add are still sent.

GET, HEAD, PUT, DELETE and requests with an `Idempotency-Key` header are retried (`maxRetries`, default 3) on transport errors and 408, 429, 500, 502, 503, 504. Any final non-2xx throws `NetworkError` with `statusCode`, `headers` and `body`. A redirect that is not followed has code `redirect_<status>`. `timeoutSeconds` limits each attempt, including reading the body.

### Certificate pinning

Pass your own `OkHttpClient`. It is never shut down by this library.

```kotlin
val pinned = OkHttpClient.Builder()
    .certificatePinner(
        CertificatePinner.Builder()
            .add("api.example.com", "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=")
            .add("api.example.com", "sha256/BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=") // backup pin
            .build(),
    )
    .build()

val http = OkHttpNetworkClient(client = pinned)
val socket = OkHttpWebSocketProvider(client = pinned)
val refreshClient = OkHttpNetworkClient(
    maxRetries = 0,
    client = pinned,
)
// Pass refreshClient to JWTAuthProvider(context, config, refreshClient).
```

### Secure storage

`SecureStorageProvider` encrypts with AES-256-GCM using an Android Keystore key and keeps the ciphertext in the `com.syzygy.services.secure` preferences file. The key is never backed up, so exclude the file from backup and device transfer (see Platform Notes).

### Biometrics

```kotlin
scope.launch {
    if (auth.canUseBiometric() && auth.authenticateWithBiometric("Unlock your account")) {
        // unlocked
    }
}
```

The system prompt needs API 28+. The library manifest declares `USE_BIOMETRIC` (and `USE_FINGERPRINT` up to API 28). This is a presence check; it does not unlock the storage key.

**Limits:**

- It is a yes/no check inside the app.
- It does not encrypt or bind the stored token.
- A rooted, jailbroken or modified app can bypass it.
- The server must verify anything sensitive.
- Which biometrics count is decided by the platform (Android accepts the weak class).

### Online or offline

```kotlin
val connectivity = AndroidConnectivityProvider(context)

scope.launch {
    connectivity.state.collect { state -> println(state) } // UNKNOWN, CONNECTED or DISCONNECTED
}

connectivity.dispose() // when no longer needed
```

`CONNECTED` means the default network has both the INTERNET and VALIDATED capabilities. The library manifest declares `ACCESS_NETWORK_STATE`; a `SecurityException` leaves the state `UNKNOWN`.

### WebSocket

```kotlin
val socket = OkHttpWebSocketProvider(headerProvider = { mapOf("Authorization" to "Bearer ...") })

scope.launch {
    launch {
        socket.messages.collect { message ->
            when (message) {
                is WebSocketMessage.Text -> println(message.text)
                is WebSocketMessage.Binary -> println(message.data.size)
            }
        }
    }
    socket.connect("wss://api.example.com/socket")
    socket.sendText("hello")
}
```

After an unexpected drop it reconnects up to 3 times. `disconnect()` stops that; `messages` completes only on `dispose()`. Protocol pings go out every 30 s (`pingIntervalSeconds = 0` turns them off).

### Push notifications

The library has no push vendor dependency and does not declare `POST_NOTIFICATIONS`. Your app supplies a `PushAdapter` and forwards messages.

Pass storage to keep the device token across launches: `DefaultPushProvider(adapter, SecureStorageProvider(context))`, then `restore()` before reading `deviceToken`.

`payload.route` is the first non-empty of `data.route`, `data.deeplink`, `data.url`. A tap that arrives before any listener is delivered to the first one:

```kotlin
val subscription = Push.provider.addTapListener { payload -> println(payload.route) }
subscription.unsubscribe()
```

### Device and remote config

```kotlin
val device = AndroidDeviceProvider(context) // appVersion is your app's version; isEmulator knows current emulators
val storage = SharedPreferencesStorageProvider(context) // non-sensitive values only
val config = NetworkRemoteConfigProvider(
    networkClient = OkHttpNetworkClient(),
    configUrl = "https://api.example.com/config",
    defaults = mapOf("max_items" to 20, "new_home" to false),
)

scope.launch {
    storage.set("dark", StorageKey.string("theme"))
    config.fetch()
    val maxItems = config.getInt("max_items") // JSON whole numbers only; "20" is not converted
    // Keys the server no longer sends fall back to their defaults.
}
```

### Testing

The `com.syzygy.services.testing` package holds `InMemoryStorageProvider`, `ConsoleAnalyticsProvider`, `ConsoleCrashReporter`, `StubPushProvider` and `StubPushAdapter`. Logged and stored crash data is redacted as described under [Redaction](#redaction).

## Platform Notes

- Built on OkHttp, the Android Keystore, `ConnectivityManager` and Kotlin coroutines
- The library manifest declares `ACCESS_NETWORK_STATE`, `USE_BIOMETRIC` and `USE_FINGERPRINT`, but not `POST_NOTIFICATIONS`

### Backup rules

Exclude the secure preferences file from backup and device transfer.

`res/xml/backup_rules.xml` (Android 11 and lower):

```xml
<full-backup-content>
    <exclude domain="sharedpref" path="com.syzygy.services.secure.xml" />
</full-backup-content>
```

`res/xml/data_extraction_rules.xml` (Android 12+):

```xml
<data-extraction-rules>
    <cloud-backup>
        <exclude domain="sharedpref" path="com.syzygy.services.secure.xml" />
    </cloud-backup>
    <device-transfer>
        <exclude domain="sharedpref" path="com.syzygy.services.secure.xml" />
    </device-transfer>
</data-extraction-rules>
```

Reference them on `<application>` with `android:fullBackupContent` and `android:dataExtractionRules`.

### FCM hookup

**1.** In your **app** module add Firebase Messaging and declare `<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />`.

**2.** Implement the adapter:

```kotlin
class FcmPushAdapter(private val askPermission: suspend () -> Boolean) : PushAdapter {
    // askPermission: request POST_NOTIFICATIONS from your Activity (Android 13+).
    override suspend fun requestPermission(): Boolean = askPermission()

    override suspend fun fetchToken(): String? = suspendCoroutine { continuation ->
        FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
            continuation.resume(if (task.isSuccessful) task.result else null)
        }
    }
}

object Push {
    lateinit var provider: PushProvider // = DefaultPushProvider(FcmPushAdapter { ... })
}
```

**3.** Forward tokens and messages (declare the service in your manifest):

```kotlin
class MyMessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) = Push.provider.registerToken(token)

    override fun onMessageReceived(message: RemoteMessage) {
        Push.provider.handleNotification(
            mapOf(
                "notification" to mapOf(
                    "title" to message.notification?.title,
                    "body" to message.notification?.body,
                ),
                "data" to message.data,
            ),
        )
    }
}
```

**4.** Forward taps from your launcher Activity (`onCreate` and `onNewIntent`):

```kotlin
fun forwardTap(intent: Intent) {
    val extras = intent.extras ?: return
    if (!extras.containsKey("google.message_id")) return
    @Suppress("DEPRECATION")
    Push.provider.handleNotificationTap(extras.keySet().associateWith { extras.get(it) })
}
```

## Contributing

Contributions are welcome. Please follow the [Syzygy engineering standards](https://github.com/Syzygy-Hub/.github/tree/main/engineering/standards) when submitting pull requests.

## Releases

Releases follow a tag-based flow:

1. Create a `release/X.X.X` branch
2. Bump the version in `syzygy.yml`, `build.gradle.kts` and the README badge and install line, and update `CHANGELOG.md`
3. Open a PR to `main` and wait for CI to pass
4. Merge the PR
5. Push the tag: `git tag X.X.X` and `git push origin X.X.X`
6. CI validates the tag and creates the GitHub Release. JitPack builds from the tag.

See the [Syzygy Release Standard](https://github.com/Syzygy-Hub/.github/blob/main/engineering/standards/release-standard.md).

## License

MIT, [Ayush Kumar Sethi](https://github.com/aks5686). See [LICENSE](LICENSE).
