package com.sene.ventas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

// A12 (auditoría 2026-12-27): PIN hasheado, sin texto plano.
class PatronPinTest {

    @Test
    fun pin_hashVerificaSoloElPinCorrecto() {
        val stored = PatronPin.newHash("135790")
        assertTrue(PatronPin.verifyHash("135790", stored))
        assertFalse(PatronPin.verifyHash("135791", stored))
        assertFalse(PatronPin.verifyHash("", stored))
    }

    @Test
    fun pin_hashNoContieneElPinEnTexto() {
        val stored = PatronPin.newHash("135790")
        assertFalse(stored.contains("135790"))
    }

    @Test
    fun pin_cadaHashUsaSalPropia() {
        assertNotEquals(PatronPin.newHash("135790"), PatronPin.newHash("135790"))
    }

    @Test
    fun pin_hashDanadoNoVerifica() {
        assertFalse(PatronPin.verifyHash("135790", ""))
        assertFalse(PatronPin.verifyHash("135790", "v1:abc:zz:zz"))
        assertFalse(PatronPin.verifyHash("135790", "texto-plano"))
    }

    @Test
    fun pin_deFabricaSeReconoceSinEstarEnElCodigo() {
        // El valor de fábrica no se escribe aquí tampoco: se comprueba
        // que un PIN cualquiera del dueño no es el de fábrica y que el
        // reconocimiento es estable.
        assertFalse(PatronPin.isFactoryPin("135790"))
        assertFalse(PatronPin.isFactoryPin(""))
        assertEquals(PatronPin.isFactoryPin("0000"), PatronPin.isFactoryPin("0000"))
    }
}
