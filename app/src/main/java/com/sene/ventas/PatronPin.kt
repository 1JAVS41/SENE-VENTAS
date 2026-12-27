package com.sene.ventas

import android.content.Context
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * PIN de SOY PATRÓN (A12, auditoría 2026-12-27).
 *
 * El PIN de fábrica ya no está en el código ni se muestra en pantalla:
 * solo queda su huella (hash) para reconocerlo y obligar a cambiarlo.
 * El PIN del dueño se guarda hasheado con sal propia (PBKDF2), nunca
 * en texto plano.
 *
 * Migración sin bloquear al dueño: si en el teléfono quedó el PIN viejo
 * en texto plano ("pin") y el dueño escribe ese mismo PIN, entra igual
 * que siempre y en ese momento se guarda hasheado y se borra el texto.
 * Si ese PIN viejo era el de fábrica, se le obliga a crear uno nuevo
 * después de entrar, como ya hacía la app.
 */
object PatronPin {
    private const val PREFS = "sene_patron_security"
    private const val KEY_LEGACY_PIN = "pin"
    private const val KEY_PIN_HASH = "pin_hash_v1"
    private const val KEY_PIN_IS_FACTORY = "pin_is_factory"
    private const val ITERATIONS = 60000
    private const val KEY_BITS = 256
    private const val SALT_BYTES = 16

    // Huella del PIN de fábrica (no es el PIN). Sirve solo para
    // reconocerlo, obligar a cambiarlo y no dejar volver a ponerlo.
    private const val FACTORY_PIN_HASH =
        "v1:60000:73656e652d706174726f6e2d7631:" +
            "1ed3969fd6e25f8bbd645550d0cea6fe55cf29cdb3263ee606aff5120fea8115"

    // ---------- Parte pura (sin teléfono, se puede probar) ----------

    fun hashPin(pin: String, salt: ByteArray, iterations: Int = ITERATIONS): String {
        val spec = PBEKeySpec(pin.toCharArray(), salt, iterations, KEY_BITS)
        val hash = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(spec).encoded
        return "v1:$iterations:${salt.toHex()}:${hash.toHex()}"
    }

    fun newHash(pin: String): String =
        hashPin(pin, ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) })

    fun verifyHash(pin: String, stored: String): Boolean {
        return try {
            val parts = stored.split(":")
            if (parts.size != 4 || parts[0] != "v1") return false
            val iterations = parts[1].toIntOrNull() ?: return false
            if (iterations <= 0) return false
            val salt = parts[2].fromHex() ?: return false
            val expected = parts[3].fromHex() ?: return false
            val candidate = hashPin(pin, salt, iterations).substringAfterLast(":").fromHex()
                ?: return false
            MessageDigest.isEqual(expected, candidate)
        } catch (_: Exception) {
            false
        }
    }

    fun isFactoryPin(pin: String): Boolean = verifyHash(pin, FACTORY_PIN_HASH)

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private fun String.fromHex(): ByteArray? {
        if (length % 2 != 0) return null
        return try {
            ByteArray(length / 2) { i ->
                substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        } catch (_: Exception) {
            null
        }
    }

    // ---------- Guardado en el teléfono ----------

    private fun prefs(c: Context) =
        c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * ¿Sigue el PIN de fábrica? Sin PIN guardado (instalación nueva),
     * con el texto viejo igual al de fábrica, o con la marca de fábrica
     * puesta al guardar/migrar. No necesita que el dueño escriba nada.
     */
    fun isFactoryState(c: Context): Boolean {
        val p = prefs(c)
        val hash = p.getString(KEY_PIN_HASH, null)
        if (!hash.isNullOrBlank()) return p.getBoolean(KEY_PIN_IS_FACTORY, false)
        val legacy = p.getString(KEY_LEGACY_PIN, null)
        if (legacy.isNullOrBlank()) return true
        return isFactoryPin(legacy)
    }

    /**
     * Revisa el PIN escrito. Acepta el PIN hasheado, el PIN viejo en
     * texto plano (y lo migra a hash en ese momento, sin bloquear al
     * dueño) y, si aún no hay PIN guardado, el PIN de fábrica.
     */
    fun verifyAndMigrate(c: Context, entered: String): Boolean {
        if (entered.isBlank()) return false
        val p = prefs(c)
        val hash = p.getString(KEY_PIN_HASH, null)
        if (!hash.isNullOrBlank()) {
            if (!verifyHash(entered, hash)) return false
            // Si el hash guardado era el de fábrica y faltaba la marca,
            // se pone ahora para obligar el cambio.
            if (isFactoryPin(entered) && !p.getBoolean(KEY_PIN_IS_FACTORY, false)) {
                p.edit().putBoolean(KEY_PIN_IS_FACTORY, true).apply()
            }
            return true
        }
        val legacy = p.getString(KEY_LEGACY_PIN, null)
        if (!legacy.isNullOrBlank()) {
            if (entered != legacy) return false
            save(c, entered)
            return true
        }
        // Instalación nueva: solo entra el PIN de fábrica, y al entrar
        // se obliga a crear uno propio (ver isFactoryState).
        return isFactoryPin(entered)
    }

    /** Guarda el PIN nuevo hasheado y borra cualquier texto plano viejo. */
    fun save(c: Context, pin: String): Boolean {
        return try {
            prefs(c).edit()
                .putString(KEY_PIN_HASH, newHash(pin))
                .putBoolean(KEY_PIN_IS_FACTORY, isFactoryPin(pin))
                .remove(KEY_LEGACY_PIN)
                .commit()
        } catch (_: Exception) {
            false
        }
    }
}
