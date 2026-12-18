package com.example.proxybrowser

import android.net.Uri
import java.nio.ByteBuffer
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Pure Kotlin RFC 6238 TOTP (2FA) live code generator.
 * Zero external dependencies; supports raw Base32 keys and otpauth:// URIs
 * (including optional digits, period, and algorithm query parameters).
 */
object TotpGenerator {

    data class TotpResult(val code: String, val remainingSeconds: Int) {
        val formatted: String
            get() = when (code.length) {
                6 -> "${code.substring(0, 3)} ${code.substring(3)}"
                8 -> "${code.substring(0, 4)} ${code.substring(4)}"
                else -> code
            }
    }

    private data class TotpParams(
        val base32Secret: String,
        val digits: Int,
        val periodSeconds: Int,
        val algorithm: String
    )

    fun generate(rawSecret: String, periodSeconds: Int = 30): TotpResult? {
        val params = parseParams(rawSecret, periodSeconds) ?: return null
        val keyBytes = decodeBase32(params.base32Secret) ?: return null
        if (keyBytes.isEmpty()) return null

        val nowSec = System.currentTimeMillis() / 1000L
        val counter = nowSec / params.periodSeconds
        val remaining = (params.periodSeconds - (nowSec % params.periodSeconds)).toInt()

        return try {
            val counterBytes = ByteBuffer.allocate(8).putLong(counter).array()
            val mac = Mac.getInstance(params.algorithm)
            mac.init(SecretKeySpec(keyBytes, params.algorithm))
            val hash = mac.doFinal(counterBytes)

            val offset = hash[hash.size - 1].toInt() and 0x0F
            val binary = ((hash[offset].toInt() and 0x7F) shl 24) or
                ((hash[offset + 1].toInt() and 0xFF) shl 16) or
                ((hash[offset + 2].toInt() and 0xFF) shl 8) or
                (hash[offset + 3].toInt() and 0xFF)

            val mod = when (params.digits) {
                7 -> 10_000_000
                8 -> 100_000_000
                else -> 1_000_000
            }
            val code = (binary % mod).toString().padStart(params.digits, '0')
            TotpResult(code, remaining)
        } catch (_: Exception) {
            null
        }
    }

    private fun parseParams(input: String, defaultPeriod: Int): TotpParams? {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return null

        val safeDefaultPeriod = defaultPeriod.coerceIn(10, 120)
        var secretPart = trimmed
        var digits = 6
        var period = safeDefaultPeriod
        var algorithm = "HmacSHA1"

        if (trimmed.startsWith("otpauth://", ignoreCase = true)) {
            try {
                val uri = Uri.parse(trimmed)
                secretPart = uri.getQueryParameter("secret").orEmpty()
                uri.getQueryParameter("digits")?.toIntOrNull()?.let { d ->
                    if (d in 6..8) digits = d
                }
                uri.getQueryParameter("period")?.toIntOrNull()?.let { p ->
                    if (p in 10..120) period = p
                }
                algorithm = when (uri.getQueryParameter("algorithm")?.uppercase(Locale.US)?.replace("-", "")) {
                    "SHA256", "HMACSHA256" -> "HmacSHA256"
                    "SHA512", "HMACSHA512" -> "HmacSHA512"
                    else -> "HmacSHA1"
                }
            } catch (_: Exception) {
                return null
            }
        }

        val cleanSecret = secretPart
            .uppercase(Locale.US)
            .replace(Regex("[\\s\\u00A0-]+"), "")
            .trimEnd('=')

        if (cleanSecret.isEmpty()) return null
        return TotpParams(
            base32Secret = cleanSecret,
            digits = digits,
            periodSeconds = period,
            algorithm = algorithm
        )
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
