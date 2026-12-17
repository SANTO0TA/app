package com.example.proxybrowser

import android.net.Uri
import java.nio.ByteBuffer
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Pure Kotlin RFC 6238 TOTP (2FA) live code generator.
 * Zero external dependencies; supports raw Base32 keys and otpauth:// URIs.
 */
object TotpGenerator {

    data class TotpResult(val code: String, val remainingSeconds: Int) {
        val formatted: String
            get() = if (code.length == 6) "${code.substring(0, 3)} ${code.substring(3)}" else code
    }

    fun generate(rawSecret: String, periodSeconds: Int = 30): TotpResult? {
        val cleanSecret = extractBase32Secret(rawSecret)
        if (cleanSecret.isEmpty()) return null
        val keyBytes = decodeBase32(cleanSecret) ?: return null
        if (keyBytes.isEmpty()) return null

        val nowSec = System.currentTimeMillis() / 1000L
        val counter = nowSec / periodSeconds
        val remaining = (periodSeconds - (nowSec % periodSeconds)).toInt()

        return try {
            val counterBytes = ByteBuffer.allocate(8).putLong(counter).array()
            val mac = Mac.getInstance("HmacSHA1")
            mac.init(SecretKeySpec(keyBytes, "HmacSHA1"))
            val hash = mac.doFinal(counterBytes)

            val offset = hash[hash.size - 1].toInt() and 0x0F
            val binary = ((hash[offset].toInt() and 0x7F) shl 24) or
                ((hash[offset + 1].toInt() and 0xFF) shl 16) or
                ((hash[offset + 2].toInt() and 0xFF) shl 8) or
                (hash[offset + 3].toInt() and 0xFF)

            val otp = binary % 1_000_000
            val code = otp.toString().padStart(6, '0')
            TotpResult(code, remaining)
        } catch (_: Exception) {
            null
        }
    }

    private fun extractBase32Secret(input: String): String {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return ""
        val secretPart = if (trimmed.startsWith("otpauth://", ignoreCase = true)) {
            try {
                Uri.parse(trimmed).getQueryParameter("secret").orEmpty()
            } catch (_: Exception) {
                trimmed
            }
        } else {
            trimmed
        }
        return secretPart
            .uppercase()
            .replace(" ", "")
            .replace("-", "")
            .trimEnd('=')
    }

    private fun decodeBase32(base32: String): ByteArray? {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        var buffer = 0
        var bitsLeft = 0
        val out = ArrayList<Byte>((base32.length * 5) / 8)

        for (ch in base32) {
            val value = alphabet.indexOf(ch)
            if (value < 0) return null
            buffer = (buffer shl 5) or value
            bitsLeft += 5
            if (bitsLeft >= 8) {
                bitsLeft -= 8
                out.add(((buffer shr bitsLeft) and 0xFF).toByte())
            }
        }
        return out.toByteArray()
    }
}
