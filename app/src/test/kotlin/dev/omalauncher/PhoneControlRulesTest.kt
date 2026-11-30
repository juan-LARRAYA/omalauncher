package dev.omalauncher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneControlRulesTest {
    @Test
    fun moneyAndDeletionLabelsNeedConfirmation() {
        for (label in listOf("Pagar", "Transferir dinero", "Enviar", "Confirmar compra", "Delete account", "Eliminar", "Pay now")) {
            assertTrue(label, PhoneControlRules.isRisky(label))
        }
    }

    @Test
    fun plainLabelsDoNot() {
        for (label in listOf("Inicio", "Movimientos", "Ver saldo", "Mercado Pago", "Buscar")) {
            assertFalse(label, PhoneControlRules.isRisky(label))
        }
    }

    @Test
    fun secretFields() {
        assertTrue(PhoneControlRules.isSecretField("Ingresá tu clave"))
        assertTrue(PhoneControlRules.isSecretField("Card CVV"))
        assertFalse(PhoneControlRules.isSecretField("Buscar en Mapas"))
    }

    @Test
    fun parsesRequestLine() {
        val r = PhoneControlRules.parseRequest("POST /click?text=Ver%20saldo&confirm=1 HTTP/1.1")!!
        assertEquals("POST", r.method)
        assertEquals("/click", r.path)
        assertEquals("Ver saldo", r.query["text"])
        assertEquals("1", r.query["confirm"])
        assertNull(PhoneControlRules.parseRequest("garbage"))
    }

    @Test
    fun token() {
        assertTrue(PhoneControlRules.sameToken("abc", "abc"))
        assertFalse(PhoneControlRules.sameToken("abd", "abc"))
        assertFalse(PhoneControlRules.sameToken(null, "abc"))
        assertEquals("abc", PhoneControlRules.bearer("authorization: Bearer abc"))
        assertNull(PhoneControlRules.bearer("Host: x"))
    }
}
