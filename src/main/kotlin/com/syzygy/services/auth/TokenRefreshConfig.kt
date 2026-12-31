package com.syzygy.services.auth

/** How the refresh request body is encoded. */
enum class TokenRefreshEncoding {
    /** `application/x-www-form-urlencoded` (OAuth 2.0). */
    FORM,

    /** `application/json` with the same fields. */
    JSON,
}

/**
 * Where and how [JWTAuthProvider] refreshes tokens.
 *
 * @param endpoint The token endpoint. It must be `https`, or `http` to `localhost` or `127.0.0.1` for
 *   development. A refresh to any other `http` address fails and sends nothing.
 * @param clientId Sent as `client_id` when not `null`.
 * @param extraParameters Additional fields. They cannot replace `grant_type` or `refresh_token`.
 * @param encoding Body encoding, form by default.
 */
class TokenRefreshConfig(
    val endpoint: String,
    val clientId: String? = null,
    val extraParameters: Map<String, String> = emptyMap(),
    val encoding: TokenRefreshEncoding = TokenRefreshEncoding.FORM,
)
