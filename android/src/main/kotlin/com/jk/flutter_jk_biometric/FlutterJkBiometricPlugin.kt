package com.jk.flutter_jk_biometric

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.os.Handler
import android.os.Looper
import android.util.Base64
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.MethodChannel.MethodCallHandler
import io.flutter.plugin.common.MethodChannel.Result
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private const val CHANNEL_NAME = "flutter_jk_biometric"
private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
// Releases up to 1.0.1 named each Keystore key LEGACY_KEY_ALIAS_PREFIX + key.
// The ":" keeps newer aliases from ever colliding with those.
private const val LEGACY_KEY_ALIAS_PREFIX = "com.jk.flutter_jk_biometric."
private const val KEY_ALIAS_PREFIX = "com.jk.flutter_jk_biometric:"
private const val PREFS_NAME = "com.jk.flutter_jk_biometric.prefs"
private const val GCM_TAG_LENGTH_BITS = 128
private const val CANCEL_TIMEOUT_MS = 1000L

class FlutterJkBiometricPlugin :
    FlutterPlugin,
    MethodCallHandler,
    ActivityAware {
    private lateinit var channel: MethodChannel
    private lateinit var applicationContext: Context
    private var activity: FragmentActivity? = null

    // Only one BiometricPrompt can be shown at a time; also lets us fail the
    // Dart-side Future instead of leaving it pending if the host activity is
    // torn down mid-prompt (onAuthenticationError is not guaranteed to fire
    // in that case).
    private var pendingPrompt: BiometricPrompt? = null
    private var pendingResult: Result? = null

    // Releases whatever the pending call allocated if it is cancelled.
    private var pendingAbort: (() -> Unit)? = null

    // The key the pending call works on, so deleteSecret can cancel it.
    private var pendingKey: String? = null

    private companion object {
        // One instance per Flutter engine; a delete from any of them must
        // reach a prompt pending in another. Main thread only.
        val instances = mutableSetOf<FlutterJkBiometricPlugin>()
    }

    // androidx.biometric keeps one callback per activity, so a prompt created
    // before a cancelled one has reported back would receive its
    // ERROR_CANCELED. While waiting for that report, the next start is parked.
    private val mainHandler = Handler(Looper.getMainLooper())
    private var awaitingCancel = false
    private var deferredStart: (() -> Unit)? = null
    private val cancelTimeout = Runnable { finishCancel() }

    override fun onAttachedToEngine(flutterPluginBinding: FlutterPlugin.FlutterPluginBinding) {
        applicationContext = flutterPluginBinding.applicationContext
        channel = MethodChannel(flutterPluginBinding.binaryMessenger, CHANNEL_NAME)
        channel.setMethodCallHandler(this)
        instances.add(this)
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        // Nothing could cancel this prompt once the instance is forgotten.
        cancelPendingAuthentication(
            "ACTIVITY_DETACHED",
            "Flutter engine was detached while a biometric prompt was active",
        )
        instances.remove(this)
        channel.setMethodCallHandler(null)
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) {
        activity = binding.activity as? FragmentActivity
    }

    override fun onDetachedFromActivityForConfigChanges() {
        activity = null
    }

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) {
        activity = binding.activity as? FragmentActivity
    }

    override fun onDetachedFromActivity() {
        cancelPendingAuthentication(
            "ACTIVITY_DETACHED",
            "Host activity was detached while a biometric prompt was active",
        )
        activity = null
    }

    /** Returns whether a pending prompt was actually cancelled. */
    private fun cancelPendingAuthentication(code: String, message: String): Boolean {
        val result = pendingResult ?: return false
        val prompt = pendingPrompt
        val abort = pendingAbort
        // Clear first so the cancelled prompt's own callback is ignored; the
        // Dart call must only be answered once.
        clearPending()
        if (prompt != null) {
            awaitingCancel = true
            // In case the cancelled prompt never reports back.
            mainHandler.postDelayed(cancelTimeout, CANCEL_TIMEOUT_MS)
            prompt.cancelAuthentication()
        }
        abort?.invoke()
        result.error(code, message, null)
        return true
    }

    private fun clearPending() {
        pendingPrompt = null
        pendingResult = null
        pendingAbort = null
        pendingKey = null
        deferredStart = null
    }

    /** The cancelled prompt is done; starts whatever was waiting for it. */
    private fun finishCancel() {
        if (!awaitingCancel) return
        awaitingCancel = false
        mainHandler.removeCallbacks(cancelTimeout)
        // Posted so the old prompt's fragment finishes dismissing first.
        deferredStart?.let { mainHandler.post(it) }
        deferredStart = null
    }

    override fun onMethodCall(call: MethodCall, result: Result) {
        when (call.method) {
            "checkAvailability" -> result.success(checkAvailability().name)
            "getAvailableBiometrics" -> result.success(getAvailableBiometrics())
            "saveSecret" -> saveSecret(call, result)
            "readSecret" -> readSecret(call, result)
            "hasSecret" -> result.success(hasSecret(call.requireArg("key")))
            "deleteSecret" -> {
                val key = call.requireArg("key")
                // A pending save would write the secret back, and a pending
                // read could still return it.
                instances.toList().forEach { it.cancelPendingFor(key) }
                deleteSecret(key)
                result.success(null)
            }
            "stopAuthentication" -> result.success(
                cancelPendingAuthentication(
                    "USER_CANCELLED",
                    "Authentication was cancelled programmatically",
                ),
            )
            else -> result.notImplemented()
        }
    }

    private fun cancelPendingFor(key: String) {
        if (pendingKey != key) return
        cancelPendingAuthentication(
            "USER_CANCELLED",
            "The key was deleted while a prompt was pending",
        )
    }

    private fun MethodCall.requireArg(name: String): String =
        argument<String>(name) ?: throw IllegalArgumentException("Missing required arg \"$name\"")

    private enum class Availability { available, noHardware, notEnrolled, unknown }

    private fun checkAvailability(): Availability {
        val manager = BiometricManager.from(applicationContext)
        return when (manager.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG)) {
            BiometricManager.BIOMETRIC_SUCCESS -> Availability.available
            BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE,
            BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE,
            BiometricManager.BIOMETRIC_ERROR_SECURITY_UPDATE_REQUIRED,
            -> Availability.noHardware
            BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> Availability.notEnrolled
            else -> Availability.unknown
        }
    }

    // androidx.biometric has no public API for "which sensor type is enrolled" —
    // PackageManager feature flags are the same approach local_auth uses.
    private fun getAvailableBiometrics(): List<String> {
        // Android only says whether some strong biometric is enrolled, not
        // which; past that check this lists the sensors the device has.
        if (checkAvailability() != Availability.available) return emptyList()

        val pm = applicationContext.packageManager
        val types = mutableListOf<String>()
        if (pm.hasSystemFeature(PackageManager.FEATURE_FINGERPRINT)) types.add("fingerprint")
        if (android.os.Build.VERSION.SDK_INT >= 29 && pm.hasSystemFeature(PackageManager.FEATURE_FACE)) {
            types.add("face")
        }
        if (android.os.Build.VERSION.SDK_INT >= 29 && pm.hasSystemFeature(PackageManager.FEATURE_IRIS)) {
            types.add("iris")
        }
        return types
    }

    private fun prefs(): SharedPreferences =
        applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun keyStore(): KeyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }

    private fun newAlias() = "$KEY_ALIAS_PREFIX${UUID.randomUUID()}"

    /** The Keystore alias protecting what is currently saved under [key]. */
    private fun storedAlias(key: String) =
        prefs().getString(aliasPrefKey(key), null) ?: "$LEGACY_KEY_ALIAS_PREFIX$key"

    private fun ciphertextPrefKey(key: String) = "$key.ciphertext"

    private fun ivPrefKey(key: String) = "$key.iv"

    private fun aliasPrefKey(key: String) = "$key.alias"

    private fun hasSecret(key: String): Boolean = prefs().contains(ciphertextPrefKey(key))

    private fun deleteSecret(key: String) {
        deleteKey(storedAlias(key))
        prefs().edit()
            .remove(ciphertextPrefKey(key))
            .remove(ivPrefKey(key))
            .remove(aliasPrefKey(key))
            .apply()
    }

    private fun deleteKey(alias: String) {
        runCatching { keyStore().deleteEntry(alias) }
    }

    /** BiometricPrompt throws on empty text; returns why [call] would, if so. */
    private fun emptyPromptTextError(
        reason: String,
        negativeButtonText: String,
        allowDeviceCredential: Boolean,
    ): String? = when {
        reason.isEmpty() -> "\"reason\" must not be empty"
        !useDeviceCredential(allowDeviceCredential) && negativeButtonText.isEmpty() ->
            "\"negativeButtonText\" must not be empty"
        else -> null
    }

    // Combining DEVICE_CREDENTIAL with CryptoObject-based authentication is
    // only supported from API 30 onward; below that we silently fall back to
    // biometric-only so the prompt's allowed authenticators and the
    // Keystore key's authorized auth types never disagree.
    private fun useDeviceCredential(allowDeviceCredential: Boolean) =
        allowDeviceCredential && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R

    private fun allowedAuthenticators(allowDeviceCredential: Boolean) =
        if (useDeviceCredential(allowDeviceCredential)) {
            BiometricManager.Authenticators.BIOMETRIC_STRONG or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL
        } else {
            BiometricManager.Authenticators.BIOMETRIC_STRONG
        }

    /**
     * A key's authorized auth types are fixed when it is generated, so every
     * save creates a new key matching its own [allowDeviceCredential].
     */
    private fun createSecretKey(alias: String, allowDeviceCredential: Boolean): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val specBuilder = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(true)

        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            val authType = if (useDeviceCredential(allowDeviceCredential)) {
                KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL
            } else {
                KeyProperties.AUTH_BIOMETRIC_STRONG
            }
            specBuilder.setUserAuthenticationParameters(0, authType)
        } else {
            @Suppress("DEPRECATION")
            specBuilder.setUserAuthenticationValidityDurationSeconds(-1)
            @Suppress("DEPRECATION")
            specBuilder.setInvalidatedByBiometricEnrollment(true)
        }

        generator.init(specBuilder.build())
        return generator.generateKey()
    }

    private fun saveSecret(call: MethodCall, result: Result) {
        if (pendingResult != null) {
            return result.error(
                "AUTH_IN_PROGRESS",
                "A biometric prompt is already in progress",
                null,
            )
        }
        val key = call.requireArg("key")
        val secret = call.requireArg("secret")
        val reason = call.requireArg("reason")
        val negativeButtonText = call.requireArg("negativeButtonText")
        val allowDeviceCredential = call.argument<Boolean>("allowDeviceCredential") ?: false
        emptyPromptTextError(reason, negativeButtonText, allowDeviceCredential)?.let {
            return result.error("INVALID_ARGS", it, null)
        }
        val host = activity ?: return result.error(
            "NO_ACTIVITY",
            "No foreground activity to show the biometric prompt",
            null,
        )

        // The previous key and ciphertext stay in place until the new ones are
        // committed, so a cancelled or failed save loses nothing.
        val alias = newAlias()
        val discardNewKey = { deleteKey(alias) }
        val cipher = try {
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.ENCRYPT_MODE, createSecretKey(alias, allowDeviceCredential))
            }
        } catch (e: Exception) {
            discardNewKey()
            return result.error("SYSTEM_ERROR", e.message, null)
        }

        authenticate(
            host = host,
            reason = reason,
            negativeButtonText = negativeButtonText,
            allowDeviceCredential = allowDeviceCredential,
            cryptoObject = BiometricPrompt.CryptoObject(cipher),
            result = result,
            onSuccess = { authenticatedCipher ->
                try {
                    val encrypted = authenticatedCipher.doFinal(secret.toByteArray(Charsets.UTF_8))
                    val previousAlias = storedAlias(key)
                    val previousEntry = listOf(
                        ciphertextPrefKey(key),
                        ivPrefKey(key),
                        aliasPrefKey(key),
                    ).associateWith { prefs().getString(it, null) }
                    // commit(), not apply(): the old key must outlive the old
                    // ciphertext on disk.
                    val committed = prefs().edit()
                        .putString(ciphertextPrefKey(key), encrypted.toBase64())
                        .putString(ivPrefKey(key), authenticatedCipher.iv.toBase64())
                        .putString(aliasPrefKey(key), alias)
                        .commit()
                    if (committed) {
                        deleteKey(previousAlias)
                        result.success(null)
                    } else {
                        // commit() has already changed the in-memory prefs, so
                        // put the old entry back (a null value removes). Both
                        // keys are kept: what reached disk isn't certain.
                        val restore = prefs().edit()
                        previousEntry.forEach { (name, value) -> restore.putString(name, value) }
                        restore.apply()
                        result.error("SYSTEM_ERROR", "Could not persist the secret", null)
                    }
                } catch (e: Exception) {
                    discardNewKey()
                    result.error("SYSTEM_ERROR", e.message, null)
                }
            },
            onError = { code, message ->
                discardNewKey()
                result.error(code, message, null)
            },
            onAbort = discardNewKey,
            key = key,
        )
    }

    private fun readSecret(call: MethodCall, result: Result) {
        if (pendingResult != null) {
            return result.error(
                "AUTH_IN_PROGRESS",
                "A biometric prompt is already in progress",
                null,
            )
        }
        val key = call.requireArg("key")
        val reason = call.requireArg("reason")
        val negativeButtonText = call.requireArg("negativeButtonText")
        val allowDeviceCredential = call.argument<Boolean>("allowDeviceCredential") ?: false
        emptyPromptTextError(reason, negativeButtonText, allowDeviceCredential)?.let {
            return result.error("INVALID_ARGS", it, null)
        }

        val ciphertextB64 = prefs().getString(ciphertextPrefKey(key), null)
        val ivB64 = prefs().getString(ivPrefKey(key), null)
        if (ciphertextB64 == null || ivB64 == null) {
            return result.error("NO_DATA", "No secret saved for key \"$key\"", null)
        }

        val host = activity ?: return result.error(
            "NO_ACTIVITY",
            "No foreground activity to show the biometric prompt",
            null,
        )

        val cipher = try {
            val secretKey = keyStore().getKey(storedAlias(key), null) as? SecretKey
                ?: throw KeyPermanentlyInvalidatedException("Vault key for \"$key\" is missing")
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_LENGTH_BITS, ivB64.fromBase64()))
            }
        } catch (e: KeyPermanentlyInvalidatedException) {
            deleteSecret(key)
            return result.error("KEY_INVALIDATED", e.message, null)
        } catch (e: Exception) {
            return result.error("SYSTEM_ERROR", e.message, null)
        }

        authenticate(
            host = host,
            reason = reason,
            negativeButtonText = negativeButtonText,
            allowDeviceCredential = allowDeviceCredential,
            cryptoObject = BiometricPrompt.CryptoObject(cipher),
            result = result,
            onSuccess = { authenticatedCipher ->
                try {
                    val plaintext = authenticatedCipher.doFinal(ciphertextB64.fromBase64())
                    result.success(String(plaintext, Charsets.UTF_8))
                } catch (e: Exception) {
                    result.error("SYSTEM_ERROR", e.message, null)
                }
            },
            onError = { code, message -> result.error(code, message, null) },
            key = key,
        )
    }

    private fun authenticate(
        host: FragmentActivity,
        reason: String,
        negativeButtonText: String,
        allowDeviceCredential: Boolean,
        cryptoObject: BiometricPrompt.CryptoObject,
        result: Result,
        onSuccess: (Cipher) -> Unit,
        onError: (String, String) -> Unit,
        key: String,
        onAbort: () -> Unit = {},
    ) {
        val callback =
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(
                    authResult: BiometricPrompt.AuthenticationResult,
                ) {
                    if (pendingResult !== result) return finishCancel()
                    clearPending()
                    val cipher = authResult.cryptoObject?.cipher
                    if (cipher == null) {
                        onError("SYSTEM_ERROR", "Missing crypto object after authentication")
                    } else {
                        onSuccess(cipher)
                    }
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    if (pendingResult !== result) return finishCancel()
                    clearPending()
                    val code = when (errorCode) {
                        BiometricPrompt.ERROR_USER_CANCELED,
                        BiometricPrompt.ERROR_NEGATIVE_BUTTON,
                        BiometricPrompt.ERROR_CANCELED,
                        -> "USER_CANCELLED"
                        BiometricPrompt.ERROR_LOCKOUT,
                        -> "LOCKED_OUT"
                        BiometricPrompt.ERROR_LOCKOUT_PERMANENT,
                        -> "LOCKED_OUT_PERMANENTLY"
                        else -> "SYSTEM_ERROR"
                    }
                    onError(code, errString.toString())
                }

                // A single failed biometric read (e.g. finger not recognized) isn't
                // terminal — androidx.biometric keeps the prompt open for a retry.
                override fun onAuthenticationFailed() = Unit
            }

        val promptInfoBuilder = BiometricPrompt.PromptInfo.Builder()
            .setTitle(reason)
            .setAllowedAuthenticators(allowedAuthenticators(allowDeviceCredential))

        // A negative button and DEVICE_CREDENTIAL are mutually exclusive —
        // the system's own "use PIN" affordance replaces it.
        if (!useDeviceCredential(allowDeviceCredential)) {
            promptInfoBuilder.setNegativeButtonText(negativeButtonText)
        }

        pendingResult = result
        pendingAbort = onAbort
        pendingKey = key

        val start = start@{
            if (pendingResult !== result) return@start
            try {
                // BiometricPrompt would only log and return, leaving this call
                // pending with no callback to end it.
                check(!host.supportFragmentManager.isStateSaved) {
                    "Cannot show the biometric prompt while the app is in the background"
                }
                val prompt = BiometricPrompt(
                    host,
                    ContextCompat.getMainExecutor(applicationContext),
                    callback,
                )
                pendingPrompt = prompt
                prompt.authenticate(promptInfoBuilder.build(), cryptoObject)
            } catch (e: Exception) {
                // Left pending, every later call would get AUTH_IN_PROGRESS.
                if (pendingResult === result) {
                    clearPending()
                    onError("SYSTEM_ERROR", e.message ?: "Could not show the biometric prompt")
                }
            }
        }
        if (awaitingCancel) deferredStart = start else start()
    }

    private fun ByteArray.toBase64(): String = Base64.encodeToString(this, Base64.NO_WRAP)

    private fun String.fromBase64(): ByteArray = Base64.decode(this, Base64.NO_WRAP)
}
