package com.sene.ventas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// B21 (auditoría 2026-12-27): pruebas puras de avisos, sin teléfono.
// Cubren M28 (cantidad y hora), M25/M26 (reofrecer permiso), A11
// (reprogramar alarma tras reinicio) y el pendiente guardado.
class SeneNotificationsTest {

    private val day = 24L * 60L * 60L * 1000L

    @Test
    fun aviso_prestamoAprobadoDiceCantidadYHora() {
        val text = SeneNotifications.decisionText(true, true, 20000L, 1_700_000_000_000L)
        assertTrue(text.startsWith("Tu préstamo fue aprobado."))
        assertTrue(text.contains("Cantidad: $200.00."))
        assertTrue(text.contains("Hora: "))
    }

    @Test
    fun aviso_consumoRechazadoSinCantidadNoInventa() {
        val text = SeneNotifications.decisionText(false, false)
        assertEquals("Tu consumo fue rechazado.", text)
    }

    @Test
    fun aviso_cantidadConCentavos() {
        val text = SeneNotifications.decisionText(true, false, 12345L, 0L)
        assertTrue(text.contains("Cantidad: $123.45."))
        assertFalse(text.contains("Hora:"))
    }

    @Test
    fun permiso_seReofreceSoloCada7Dias() {
        val now = 1_700_000_000_000L
        assertTrue(SeneNotifications.shouldReofferPermission(0L, now))
        assertFalse(SeneNotifications.shouldReofferPermission(now - day, now))
        assertTrue(SeneNotifications.shouldReofferPermission(now - 7 * day, now))
        assertTrue(SeneNotifications.shouldReofferPermission(now - 30 * day, now))
    }

    @Test
    fun alarma_trasReinicioSeReprogramaAunqueElTurnoCoincida() {
        // Mismo turno y misma hora, pero el teléfono se reinició
        // (contador de arranques distinto): Android borró la alarma.
        assertTrue(
            SeneNotifications.alarmNeedsReschedule(
                force = false, storedShiftId = "t1", storedEnd = 5000L,
                storedBootCount = 3, shiftId = "t1", end = 5000L, bootCount = 4
            )
        )
        // Sin reinicio y mismo turno: no se toca.
        assertFalse(
            SeneNotifications.alarmNeedsReschedule(
                force = false, storedShiftId = "t1", storedEnd = 5000L,
                storedBootCount = 4, shiftId = "t1", end = 5000L, bootCount = 4
            )
        )
        // Al arrancar se fuerza siempre.
        assertTrue(
            SeneNotifications.alarmNeedsReschedule(
                force = true, storedShiftId = "t1", storedEnd = 5000L,
                storedBootCount = 4, shiftId = "t1", end = 5000L, bootCount = 4
            )
        )
        // Turno u hora distintos: se reprograma.
        assertTrue(
            SeneNotifications.alarmNeedsReschedule(
                force = false, storedShiftId = "t1", storedEnd = 5000L,
                storedBootCount = 4, shiftId = "t2", end = 5000L, bootCount = 4
            )
        )
    }

    @Test
    fun pendiente_seGuardaYSeLeeConCantidadYHora() {
        val encoded = SeneNotifications.encodePendingDecision("abc", true, true, 20000L, 123456L)
        val decoded = SeneNotifications.decodePendingDecision(encoded)
        assertEquals("abc", decoded?.entryId)
        assertEquals(true, decoded?.isLoan)
        assertEquals(true, decoded?.approved)
        assertEquals(20000L, decoded?.amountCents)
        assertEquals(123456L, decoded?.eventAtMillis)
    }

    @Test
    fun pendiente_viejoDeTresPartesSeSigueLeyendo() {
        val decoded = SeneNotifications.decodePendingDecision("abc|CO|R")
        assertEquals("abc", decoded?.entryId)
        assertEquals(false, decoded?.isLoan)
        assertEquals(false, decoded?.approved)
        assertEquals(0L, decoded?.amountCents)
    }

    @Test
    fun pendiente_malFormadoNoSeLee() {
        assertNull(SeneNotifications.decodePendingDecision(""))
        assertNull(SeneNotifications.decodePendingDecision("abc|PR"))
        assertNull(SeneNotifications.decodePendingDecision("|PR|A"))
    }
}
