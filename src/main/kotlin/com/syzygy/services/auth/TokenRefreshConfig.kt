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
 * @param endpoint The token endpoint; use `https`.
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
