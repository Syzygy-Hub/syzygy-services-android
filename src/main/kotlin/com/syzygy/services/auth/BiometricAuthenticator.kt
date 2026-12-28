package com.syzygy.services.auth

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.hardware.fingerprint.FingerprintManager
import android.os.Build
import android.os.CancellationSignal
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Biometric check used by [JWTAuthProvider].
 *
 * It is a yes/no check inside the app. It does not encrypt or bind the stored
 * token, and a rooted or modified app can bypass it, so the server must verify
 * anything sensitive. Which biometrics count is decided by the platform; Android
 * accepts the weak class.
 */
interface BiometricAuthenticator {
    /** Whether biometric authentication can be used now. */
    fun isAvailable(): Boolean

    /** Prompts the user. Returns `false` on cancel, failure or error. */
    suspend fun authenticate(reason: String): Boolean
}

/**
 * The system [BiometricPrompt]. Needs API 28; below that it reports unavailable.
 *
 * @param cancelLabel Text of the prompt's cancel button.
 */
class AndroidBiometricAuthenticator(
    context: Context,
    private val cancelLabel: String = "Cancel",
) : BiometricAuthenticator {
    private val context: Context = context.applicationContext ?: context

    override fun isAvailable(): Boolean =
        runCatching {
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
                    context.getSystemService(BiometricManager::class.java)
                        ?.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK) ==
                        BiometricManager.BIOMETRIC_SUCCESS
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> availableOnApi29()
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P -> availableOnApi28()
                else -> false
            }
        }.getOrDefault(false)

    @Suppress("DEPRECATION")
    private fun availableOnApi29(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            context.getSystemService(BiometricManager::class.java)?.canAuthenticate() ==
            BiometricManager.BIOMETRIC_SUCCESS

    // API 28 has no BiometricManager; fingerprint is the only biometric it can report.
    @Suppress("DEPRECATION")
    private fun availableOnApi28(): Boolean {
        if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_FINGERPRINT)) return false
        val fingerprints = context.getSystemService(FingerprintManager::class.java) ?: return false
        return fingerprints.isHardwareDetected && fingerprints.hasEnrolledFingerprints()
    }

    override suspend fun authenticate(reason: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || !isAvailable()) return false
        return suspendCancellableCoroutine { continuation ->
            val signal = CancellationSignal()
            continuation.invokeOnCancellation { signal.cancel() }

            fun finish(result: Boolean) {
                if (continuation.isActive) continuation.resume(result)
            }
            try {
                val executor = context.mainExecutor
                val prompt =
                    BiometricPrompt.Builder(context)
                        .setTitle(reason)
                        .setNegativeButton(cancelLabel, executor) { _, _ -> finish(false) }
                        .build()
                prompt.authenticate(
                    signal,
                    executor,
                    object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                            finish(true)
                        }

                        // Terminal. A single unrecognised attempt keeps the prompt open.
                        override fun onAuthenticationError(
                            errorCode: Int,
                            errString: CharSequence?,
                        ) {
                            finish(false)
                        }
                    },
                )
            } catch (_: Exception) {
                finish(false)
            }
        }
    }
}
