package com.sene.ventas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

/**
 * Pruebas puras del bloque V1 de la auditoría 2026-12-27 (dinero y
 * nómina de SENE VENTAS). Sin teléfono: solo lógica pura.
 */
class Auditoria20261227V1Test {

    private fun at(year: Int, month: Int, day: Int, hour: Int = 10, minute: Int = 0): Long =
        Calendar.getInstance().apply {
            set(year, month - 1, day, hour, minute, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    // Nómina 2026-12-27 (decisión del dueño 1 y 7): el disponible es
    // 50% de lo devengado menos lo comprometido. La falta ya redujo
    // lo devengado: no se resta otra vez ni ocupa el tope.
    @Test
    fun disponibleSinDobleDescuentoDeFalta() {
        // Devengado $1,250.00 (ya con la falta reflejada): 50% =
        // $625.00 disponibles.
        assertEquals(62500L, EmployeePayroll.availableCents(125000L, 0L))
        // Con $100.00 ya comprometidos quedan $525.00.
        assertEquals(52500L, EmployeePayroll.availableCents(125000L, 10000L))
        // Nunca baja de cero.
        assertEquals(0L, EmployeePayroll.availableCents(10000L, 90000L))
    }

    // A1: la venta libre viaja como LIBn con nombre y centavos.
    @Test
    fun ventaLibreViajaConDetalle() {
        val fields = SeneSyncCore.freeSaleFields(
            listOf("Pan dulce" to 2500L, "Café|grande~x" to 1800L)
        )
        assertEquals("LIB1" to "Pan dulce~2500", fields[0])
        assertEquals("LIB2" to "Café grande x~1800", fields[1])
        assertEquals("SENELIBRE", SeneSyncCore.FREE_SALE_CODE)
    }

    // A2 integración: DET viaja en la venta con ficha del producto.
    @Test
    fun ventaLlevaDetalleDeCatalogo() {
        val det = SeneSyncCore.catalogDetailField(
            listOf(Triple("99", "Jabon; nuevo~x", 30.0 to "Limpieza"))
        )
        assertEquals("99~Jabon nuevo x~30.00~Limpieza", det)
        val fields = SeneSync.saleFields(
            "T1", listOf("99" to 3), 90.0, "emp1", "t1",
            catalog = listOf(Triple("99", "Jabon nuevo", 30.0 to "Limpieza"))
        )
        assertTrue(fields!!.contains("DET" to "99~Jabon nuevo~30.00~Limpieza"))
    }

    // B11 integración: quitar un día pasado parte el periodo y
    // conserva los demás días con su goce.
    @Test
    fun quitarDiaPasadoDePermiso() {
        val periodos = listOf(
            WorkerTimeOffCore.TimeOff(
                "emp1", WorkerTimeOffCore.Tipo.PERMISO,
                "2026-12-21", "2026-12-23", conGoce = true
            )
        )
        val dias = WorkerTimeOffCore.diasCubiertos(
            WorkerTimeOffCore.quitarDia(
                periodos, WorkerTimeOffCore.Tipo.PERMISO, "2026-12-22"
            )
        )
        assertEquals(setOf("2026-12-21", "2026-12-23"), dias)
        // Otro tipo no se toca.
        assertEquals(
            periodos,
            WorkerTimeOffCore.quitarDia(
                periodos, WorkerTimeOffCore.Tipo.VACACIONES, "2026-12-22"
            )
        )
    }

    // B3: códigos válidos e inválidos, incluido el reservado.
    @Test
    fun codigoDeProductoValido() {
        assertTrue(SeneSyncCore.isValidProductCode("7501234567890"))
        assertTrue(SeneSyncCore.isValidProductCode("ABC-123_x.1"))
        assertFalse(SeneSyncCore.isValidProductCode(""))
        assertFalse(SeneSyncCore.isValidProductCode("SENELIBRE"))
        assertFalse(SeneSyncCore.isValidProductCode("senelibre2"))
        assertFalse(SeneSyncCore.isValidProductCode("12|34"))
        assertFalse(SeneSyncCore.isValidProductCode("12:34"))
        assertFalse(SeneSyncCore.isValidProductCode("12 34"))
        assertTrue(SeneSyncCore.isValidQty(1))
        assertTrue(SeneSyncCore.isValidQty(SeneSyncCore.MAX_QTY))
        assertFalse(SeneSyncCore.isValidQty(0))
        assertFalse(SeneSyncCore.isValidQty(SeneSyncCore.MAX_QTY + 1))
    }

    // A9: cancelar hoy un periodo en curso conserva los días pasados.
    @Test
    fun vacacionesEnCursoConservanDiasPasados() {
        val viejo = listOf(
            WorkerTimeOffCore.TimeOff(
                "emp1", WorkerTimeOffCore.Tipo.VACACIONES,
                "2026-12-21", "2026-12-25", conGoce = true
            )
        )
        // El miércoles 23 la lista nueva ya no trae el periodo.
        val resultado = WorkerTimeOffCore.conservarDiasPasados(viejo, emptyList(), "2026-12-23")
        val dias = WorkerTimeOffCore.diasCubiertos(resultado)
        assertTrue("2026-12-21" in dias)
        assertTrue("2026-12-22" in dias)
        assertFalse("2026-12-23" in dias)
        assertFalse("2026-12-25" in dias)
    }

    // B9: un periodo mayor de un año no se recorta a 366 días.
    @Test
    fun periodoMayorDeUnAnioNoSeRecorta() {
        val periodo = WorkerTimeOffCore.TimeOff(
            "emp1", WorkerTimeOffCore.Tipo.PERMISO,
            "2026-01-01", "2027-02-01", conGoce = false
        )
        assertTrue(WorkerTimeOffCore.excedeAnio(periodo))
        assertTrue(WorkerTimeOffCore.diasCubiertos(listOf(periodo)).size > 366)
    }

    // Nómina 2026-12-27 (decisión del dueño 2): turno olvidado
    // acredita hasta el tope de jornada del día (día completo
    // máximo), sin descuento extra y sin acreditar varios días;
    // turno nocturno en curso acredita sus minutos.
    @Test
    fun turnoOlvidadoAcreditaDiaCompleto() {
        val periodStart = at(2026, 11, 28, 0)
        val salary = 250000L
        // Entró el lunes 30/11 08:00 y nunca cerró; hoy es viernes 04/12.
        val olvidado = listOf(
            EmployeePayroll.Attendance("emp1", "2026-11-30", at(2026, 11, 30, 8), 0L)
        )
        val earnedOlvidado = EmployeePayroll.earnedSoFarCents(
            salary, 6, 8, "emp1", olvidado, periodStart, at(2026, 12, 4, 10)
        )
        assertEquals(41667L, earnedOlvidado)
        // Turno nocturno en curso: entró hoy 22:00, son las 23:00.
        val nocturno = listOf(
            EmployeePayroll.Attendance("emp1", "2026-12-04", at(2026, 12, 4, 22), 0L)
        )
        val earnedNocturno = EmployeePayroll.earnedSoFarCents(
            salary, 6, 8, "emp1", nocturno, periodStart, at(2026, 12, 4, 23)
        )
        assertTrue(earnedNocturno > 0L)
    }
}
