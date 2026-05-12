package com.booxclaw.companion

import android.content.SharedPreferences
import android.util.Base64
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyPair
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Security
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

private const val PREF_DEVICE_ID = "gateway_device_id"
private const val PREF_PUBLIC_KEY_DER = "gateway_device_public_key_der"
private const val PREF_PRIVATE_KEY_DER = "gateway_device_private_key_der"
private const val PREF_OPERATOR_DEVICE_TOKEN = "gateway_device_token_operator"
private val ED25519_SPKI_PREFIX = byteArrayOf(
    0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00
)
private val BC_PROVIDER = BouncyCastleProvider()

data class GatewayDeviceIdentity(
    val deviceId: String,
    val publicKey: PublicKey,
    val privateKey: PrivateKey
)

class GatewayDeviceAuth(
    private val prefs: SharedPreferences
) {
    fun loadOrCreateIdentity(): GatewayDeviceIdentity {
        val storedDeviceId = prefs.getString(PREF_DEVICE_ID, null)
        val storedPublicKeyDer = prefs.getString(PREF_PUBLIC_KEY_DER, null)
        val storedPrivateKeyDer = prefs.getString(PREF_PRIVATE_KEY_DER, null)

        if (
            !storedDeviceId.isNullOrBlank() &&
            !storedPublicKeyDer.isNullOrBlank() &&
            !storedPrivateKeyDer.isNullOrBlank()
        ) {
            val publicKey = decodePublicKey(storedPublicKeyDer)
            val privateKey = decodePrivateKey(storedPrivateKeyDer)
            val derivedId = fingerprintPublicKey(publicKey)
            if (derivedId == storedDeviceId) {
                return GatewayDeviceIdentity(derivedId, publicKey, privateKey)
            }
        }

        val keyPair = generateSoftwareEd25519KeyPair()
        val identity = GatewayDeviceIdentity(
            deviceId = fingerprintPublicKey(keyPair.public),
            publicKey = keyPair.public,
            privateKey = keyPair.private
        )
        prefs.edit()
            .putString(PREF_DEVICE_ID, identity.deviceId)
            .putString(PREF_PUBLIC_KEY_DER, base64UrlEncode(identity.publicKey.encoded))
            .putString(PREF_PRIVATE_KEY_DER, base64UrlEncode(identity.privateKey.encoded))
            .apply()
        return identity
    }

    fun loadOperatorDeviceToken(): String? {
        return prefs.getString(PREF_OPERATOR_DEVICE_TOKEN, null)?.takeIf { it.isNotBlank() }
    }

    fun storeOperatorDeviceToken(token: String) {
        prefs.edit().putString(PREF_OPERATOR_DEVICE_TOKEN, token).apply()
    }

    fun signPayload(identity: GatewayDeviceIdentity, payload: String): String {
        val signature = ed25519Signature()
        signature.initSign(identity.privateKey)
        signature.update(payload.toByteArray(Charsets.UTF_8))
        return base64UrlEncode(signature.sign())
    }

    fun publicKeyRawBase64Url(identity: GatewayDeviceIdentity): String {
        return base64UrlEncode(derivePublicKeyRaw(identity.publicKey))
    }

    fun buildDeviceAuthPayloadV3(
        identity: GatewayDeviceIdentity,
        clientId: String,
        clientMode: String,
        role: String,
        scopes: List<String>,
        signedAtMs: Long,
        token: String?,
        nonce: String,
        platform: String,
        deviceFamily: String?
    ): String {
        val normalizedScopes = scopes.joinToString(",")
        return listOf(
            "v3",
            identity.deviceId,
            clientId,
            clientMode,
            role,
            normalizedScopes,
            signedAtMs.toString(),
            token ?: "",
            nonce,
            normalizeMetadata(platform),
            normalizeMetadata(deviceFamily)
        ).joinToString("|")
    }

    private fun fingerprintPublicKey(publicKey: PublicKey): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(derivePublicKeyRaw(publicKey))
        return digest.joinToString("") { byte -> "%02x".format(byte) }
    }

    private fun derivePublicKeyRaw(publicKey: PublicKey): ByteArray {
        val spki = publicKey.encoded
        return if (
            spki.size == ED25519_SPKI_PREFIX.size + 32 &&
            spki.copyOfRange(0, ED25519_SPKI_PREFIX.size).contentEquals(ED25519_SPKI_PREFIX)
        ) {
            spki.copyOfRange(ED25519_SPKI_PREFIX.size, spki.size)
        } else {
            spki
        }
    }

    private fun decodePublicKey(encoded: String): PublicKey {
        val der = base64UrlDecode(encoded)
        return ed25519KeyFactory().generatePublic(X509EncodedKeySpec(der))
    }

    private fun decodePrivateKey(encoded: String): PrivateKey {
        val der = base64UrlDecode(encoded)
        return ed25519KeyFactory().generatePrivate(PKCS8EncodedKeySpec(der))
    }

    private fun normalizeMetadata(value: String?): String {
        val trimmed = value?.trim().orEmpty()
        return if (trimmed.isEmpty()) "" else trimmed
    }

    private fun base64UrlEncode(bytes: ByteArray): String {
        return Base64.encodeToString(
            bytes,
            Base64.NO_WRAP or Base64.NO_PADDING or Base64.URL_SAFE
        )
    }

    private fun base64UrlDecode(value: String): ByteArray {
        return Base64.decode(value, Base64.NO_WRAP or Base64.NO_PADDING or Base64.URL_SAFE)
    }

    private fun generateSoftwareEd25519KeyPair(): KeyPair {
        try {
            return KeyPairGenerator.getInstance("Ed25519", BC_PROVIDER).generateKeyPair()
        } catch (_: Exception) {
            // Fall through to any other software providers.
        }

        val providers = Security.getProviders().filter { provider ->
            provider.name != "AndroidKeyStore" &&
                provider.services.any { service ->
                    service.type == "KeyPairGenerator" && service.algorithm.equals("Ed25519", ignoreCase = true)
                }
        }

        val attempts = mutableListOf<String>()
        for (provider in providers) {
            try {
                return KeyPairGenerator.getInstance("Ed25519", provider).generateKeyPair()
            } catch (e: Exception) {
                attempts += "${provider.name}: ${e::class.java.simpleName}"
            }
        }

        try {
            return KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        } catch (e: Exception) {
            attempts += "default: ${e::class.java.simpleName}"
            throw IllegalStateException(
                "Unable to generate Ed25519 identity (${attempts.joinToString()})",
                e
            )
        }
    }

    private fun ed25519KeyFactory(): KeyFactory {
        try {
            return KeyFactory.getInstance("Ed25519", BC_PROVIDER)
        } catch (_: Exception) {
            // Fall through to any other software providers.
        }

        val providers = Security.getProviders().filter { provider ->
            provider.name != "AndroidKeyStore" &&
                provider.services.any { service ->
                    service.type == "KeyFactory" && service.algorithm.equals("Ed25519", ignoreCase = true)
                }
        }

        for (provider in providers) {
            try {
                return KeyFactory.getInstance("Ed25519", provider)
            } catch (_: Exception) {
                // Try the next provider.
            }
        }

        return KeyFactory.getInstance("Ed25519")
    }

    private fun ed25519Signature(): Signature {
        try {
            return Signature.getInstance("Ed25519", BC_PROVIDER)
        } catch (_: Exception) {
            // Fall through to any other software providers.
        }

        val providers = Security.getProviders().filter { provider ->
            provider.name != "AndroidKeyStore" &&
                provider.services.any { service ->
                    service.type == "Signature" && service.algorithm.equals("Ed25519", ignoreCase = true)
                }
        }

        for (provider in providers) {
            try {
                return Signature.getInstance("Ed25519", provider)
            } catch (_: Exception) {
                // Try the next provider.
            }
        }

        return Signature.getInstance("Ed25519")
    }
}
