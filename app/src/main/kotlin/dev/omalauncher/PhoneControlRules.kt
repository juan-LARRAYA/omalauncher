package dev.omalauncher

import java.net.URLDecoder

/** A request line split into what [PhoneControlService] routes on. */
class PhoneRequest(
    val method: String,
    val path: String,
    val query: Map<String, String>,
)

/**
 * What the phone-control service may do without asking: parsing its requests and deciding whether a tap or typing
 * is for the user to confirm first. Plain Kotlin so it is tested without Android.
 */
object PhoneControlRules {
    /** Word starts of actions that move money or destroy data: a tap whose label has one needs `confirm=1`. */
    private val risky =
        listOf(
            "pagar", "pagá", "pagu", "pay", "transfer", "enviar", "envi", "send", "confirm", "compra", "buy",
            "retir", "withdraw", "elimin", "borrar", "delete", "desinstal", "uninstall", "acept", "accept",
            "cobr", "deposit", "invert", "solicit",
        )

    /** Words of fields holding secrets: typing into one needs `confirm=1`; a password field is never typed into. */
    private val secretFields =
        setOf("pin", "cvv", "cvc", "clave", "contraseña", "contrasena", "password", "dni", "cbu", "cvu", "tarjeta", "token")

    private fun words(text: String) = text.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }

    fun isRisky(label: String): Boolean = words(label).any { w -> risky.any { w.startsWith(it) } }

    fun isSecretField(label: String): Boolean = words(label).any { it in secretFields }

    fun parseRequest(line: String): PhoneRequest? {
        val parts = line.trim().split(" ")
        if (parts.size < 2) return null
        val target = parts[1]
        val path = target.substringBefore('?')
        val query = LinkedHashMap<String, String>()
        target.substringAfter('?', "").split('&').filter { it.isNotEmpty() }.forEach {
            val key = URLDecoder.decode(it.substringBefore('='), "UTF-8")
            query[key] = URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
        }
        return PhoneRequest(parts[0].uppercase(), path, query)
    }

    /** Compares without stopping at the first different character, so timing says nothing about the token. */
    fun sameToken(
        given: String?,
        expected: String,
    ): Boolean {
        if (given == null) return false
        return java.security.MessageDigest.isEqual(given.toByteArray(), expected.toByteArray())
    }

    /** The token in an `Authorization: Bearer <token>` header line, or null. */
    fun bearer(headerLine: String): String? {
        val (name, value) = headerLine.split(":", limit = 2).let { it[0] to it.getOrElse(1) { "" } }
        if (!name.trim().equals("authorization", ignoreCase = true)) return null
        val v = value.trim()
        return if (v.startsWith("Bearer ", ignoreCase = true)) v.substring(7).trim() else null
    }
}
