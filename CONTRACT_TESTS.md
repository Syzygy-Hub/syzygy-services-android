# Syzygy Services — Contract Tests Reference

The behaviour covered by this repository's tests. The cross-platform cases are in
`engineering/conformance/services.json` in the organisation's `.github` repository.
Only tests that exist are listed.

Unit tests run with `./gradlew test`. Device tests need an emulator or device:
`./gradlew connectedDebugAndroidTest` (CI does not run them).

## Contract compliance and version

- OkHttpNetworkClient implements NetworkClientProtocol
- OkHttpNetworkClient can be instantiated with default parameters
- storage providers implement StorageProvider
- JWTAuthProvider implements AuthProvider
- JWTAuthProvider authenticate returns Authenticated state
- JavaFileProvider implements FileProvider
- JavaFileProvider exists returns Boolean
- StubPushProvider implements PushProvider
- StubPushProvider deviceToken is initially null
- StubPushProvider handleNotification returns NotificationPayload
- AndroidDeviceProvider implements DeviceProvider
- NetworkRemoteConfigProvider implements RemoteConfigProvider
- NetworkRemoteConfigProvider getString returns default when key absent
- NetworkRemoteConfigProvider cacheTtlSeconds defaults to 3600
- ConsoleAnalyticsProvider implements AnalyticsProvider
- ConsoleAnalyticsProvider track does not throw
- ConsoleAnalyticsProvider sessionId is non-blank
- ConsoleCrashReporter implements CrashReporter
- ConsoleCrashReporter recordError does not throw
- ConsoleCrashReporter reportCrash does not throw
- OkHttpWebSocketProvider implements WebSocketProvider
- OkHttpWebSocketProvider messages is a Flow
- manifest and build file both say 3_5_0

## Auth

- refresh posts a form and keeps the old refresh token
- form body carries client id and extras and escapes values
- json encoding sends the same fields
- refresh rejected with 400 or 401 deletes the token
- server errors and other statuses keep the token
- refresh never follows a redirect, even with the app's own client
- offline with an expired token leaves it expired and stored
- an unreadable 2xx body keeps the token
- concurrent refreshes share one request
- cancelling one caller does not cancel the shared refresh
- sign out during refresh discards the result
- authenticate during refresh keeps the newer token
- refresh without refresh token or config changes nothing
- stored token is restored including refresh token and expiry
- an expired stored token restores as Expired and refresh waits for restore
- authenticate and signOut before restore finishes win
- writes happen in call order and clear stale fields
- a failed write is logged and the state stays
- decodeJwtExpiry reads base64url payloads with or without padding
- expiry comes from the JWT when expires_in is absent
- biometrics use the injected authenticator

## Device services

- deviceId is generated once and persisted under its key
- deviceId throws when it cannot be saved
- appVersion is the app's version or unknown
- platform is android
- clearing storage keeps the device ID

## File management

- write and read roundtrip
- exists returns true after write, false after delete
- createDirectory and deleteDirectory
- move relocates file
- copy duplicates file
- tempDirectory returns non-empty path
- write creates parent directories automatically

## Networking and authenticated client

- header only for https allowed hosts
- a caller's Authorization header is kept and its 401 not retried
- 401 refreshes once, resends any method and throws the second 401
- 401 uses an already changed token without refreshing
- a failed refresh throws the original 401
- an expired token is refreshed before sending
- the header does not follow a redirect to another host
- dispose throws cancelled and leaves the base client open
- an authenticated client is rejected as refresh client
- successful GET returns the body and headers
- non-2xx always throws with status, headers and body
- empty bodies succeed for HEAD, 204 and bodyless POST
- timeoutSeconds covers a stalled body
- a connection dropped mid-body throws instead of hanging
- cancellation is rethrown and cancels the call
- execute after dispose throws cancelled and dispose is idempotent
- dispose cancels requests in flight
- an app supplied client is used and never shut down
- request interceptor can mutate headers
- POST and PATCH send method, body and content type
- invalid requests throw without echoing the value
- logs redact secrets in headers and URLs and never include bodies
- 10 concurrent execute calls all complete
- GET 503 is attempted four times with growing delays
- idempotent methods are retried, POST and PATCH are not
- an Idempotency-Key makes POST retryable
- maxRetries zero means exactly one attempt
- only the listed statuses are retried
- 501 is sent once and has code server_error_501
- OkHttp's own resends are off on 408 and Retry-After 0
- numeric Retry-After replaces the backoff and is capped
- transport errors are retried and the request can then succeed
- a transport error on POST is not repeated
- exhausted transport retries throw network_unavailable
- backoff delays stay inside the jitter window

## Persistence

- all providers round trip, remove and clear
- clear removes only what the provider wrote
- secure values are encrypted with a fresh IV each time
- secure read with another key or a moved ciphertext throws
- failed writes and deletes throw
- wrong stored type throws decoding error

## Push notifications

- parses APNs payloads
- parses FCM payloads
- flat maps keep non-string values as JSON text
- malformed input never crashes
- builder still works
- permission registers the adapter token and unregister forgets it
- the token is persisted, restored and removed
- register and unregister before the restore finishes win
- received and tapped go to their own listeners until unsubscribed
- the latest early tap is delivered once to the first listener

## Redaction

- keys match ignoring case, hyphens and underscores
- URL userinfo, query and fragment are redacted
- nested analytics values are redacted

## Remote config

- default values returned when key absent
- setValue then getString returns value
- typed getters read JSON types without converting strings
- a successful fetch leaves exactly defaults plus the latest response
- a failed or non-object fetch keeps values and lastFetchTime
- defaults map is used as initial values
- lastFetchTime is null before any fetch
- fetch with no networkClient is a no-op
- fetch with real server updates lastFetchTime
- cacheTtlSeconds defaults to 3600
- fetch skips network call when cache is within TTL
- fetch hits network when cache is stale (beyond TTL)
- logger warning is emitted on fetch failure
- no logger entries when fetch succeeds
- fetch always hits network on first call when lastFetchTime is null

## Testing package

- track event does not throw
- sessionId is non-null and non-empty
- each ConsoleAnalyticsProvider has a unique sessionId
- identify stores userId and traits
- reset clears userId and traits
- trackScreen prints screen viewed with its properties
- nothing is printed unless debug logging is on
- getUserProperties returns traits set by identify
- sessionId is present in initial state
- sessionId changes after reset()
- sessionId remains stable between multiple tracks without reset
- identify does not log userId in plain text
- recordError does not throw
- reportCrash does not throw or terminate process
- setUserContext stores userId and email
- setUserContext without email stores null email
- setCustomKey stores metadata
- multiple custom keys are all stored
- recordError with empty metadata does not throw
- getCustomKeys is empty before any setCustomKey calls
- leaveBreadcrumb stores breadcrumb message
- leaveBreadcrumb stores optional metadata
- leaveBreadcrumb without metadata stores null metadata
- breadcrumbs are retained in insertion order
- circular buffer evicts oldest when max breadcrumbs exceeded
- clearBreadcrumbs removes all stored breadcrumbs
- getBreadcrumbs is empty before any leaveBreadcrumb calls
- recordError does not log userId in plain text
- breadcrumb and custom key secrets are redacted in output

## WebSocket

- connect completes when open and echoes text and binary
- a failed handshake throws without retrying
- a handshake that never answers times out
- send while not connected throws the Foundation error
- an unexpected drop reconnects and messages keep flowing
- gives up after three reconnects and the counter resets after a success
- disconnect stays disconnected and the stream survives a later connect
- disconnect during a reconnect stops it
- connect while reconnecting opens a socket before returning
- events from a replaced socket are ignored
- concurrent connects share one socket
- disconnect while connecting fails connect with cancelled
- cancelling connect abandons the socket
- handshake headers are sent and the provider is called per attempt
- disconnect before any connect does nothing
- binary frames are not also delivered as text
- close and use dispose the provider
- racing connect, disconnect and close leaves it disconnected
- dispose is final, idempotent and leaves an app client open

## On device (Android Keystore and system APIs)

- keystoreRoundTripIsEncryptedAndSurvivesANewInstance
- aLostKeyMakesTheReadThrow
- theDefaultAuthProviderPersistsTheWholeToken
- deviceAndBiometricApisAnswer
