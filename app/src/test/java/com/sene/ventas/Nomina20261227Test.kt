package com.sene.ventas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

/**
 * Correcciones de nómina 2026-12-27 (decisiones fijas del dueño),
 * lado SENE VENTAS. Lógica pura, sin teléfono.
 *
 * Ejemplos base: sueldo $2,500.00, 6 días (lunes a sábado), jornada
 * 8 h, pago sábado. Semana domingo 2026-12-06 a sábado 2026-12-12,
 * evaluada el domingo 2026-12-13 (semana cerrada).
 */
class Nomina20261227Test {
    private val salary = 250000L
    private val workDays = 6
    private val dailyHours = 8
    private val emp = "emp1"
    private val monToSat = setOf(
        Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY,
        Calendar.THURSDAY, Calendar.FRIDAY, Calendar.SATURDAY
    )

    private fun at(day: Int, hour: Int = 10, minute: Int = 0): Long =
        Calendar.getInstance().apply {
            set(2026, Calendar.DECEMBER, day, hour, minute, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    private val weekStart = at(6, 0)   // domingo
    private val weekEnd = at(12, 0)    // sábado de pago
    private val created = at(1, 10)
    private val sundayAfter = at(13, 10)

    private fun record(date: String, start: Long, end: Long) =
        EmployeePayroll.Attendance(emp, date, start, end)

    private fun fullDay(day: Int) =
        record("2026-12-%02d".format(day), at(day, 9), at(day, 17))

    private fun fullWeek(): List<EmployeePayroll.Attendance> =
        (7..12).map { fullDay(it) }

    private fun net(
        attendance: List<EmployeePayroll.Attendance>,
        entries: List<EmployeePayroll.Entry> = emptyList(),
        now: Long = sundayAfter,
        start: Long = weekStart,
        end: Long = weekEnd,
        paidTimeOff: Set<String> = emptySet()
    ): EmployeePayroll.NetBreakdown = EmployeePayroll.payrollNetCents(
        salary, workDays, dailyHours, monToSat, emp, created,
        attendance, entries, start, end, now, emptySet(), paidTimeOff
    )

    private fun loan(amount: Long, ts: Long, id: String = "loan-1") =
        EmployeePayroll.Entry(
            id, "Mónica", EmployeePayroll.TYPE_LOAN, amount, "", "",
            ts, "", false, emp, EmployeePayroll.STATUS_APPROVED, "", true
        )

    // Decisión 1: falta/retardo/salida una sola vez.
    @Test
    fun unaFaltaNeto208335() {
        // 5 días completos, falta el sábado: bruto $2,083.35 y neto
        // $2,083.35 (antes $1,666.68 por el doble descuento).
        val result = net((7..11).map { fullDay(it) })
        assertEquals(208335L, result.grossCents)
        assertEquals(1, result.absenceCount)
        assertEquals(0L, result.absenceCents)
        assertEquals(208335L, result.netCents)
    }

    @Test
    fun retardo30MinNeto247398() {
        // Lunes llega 09:30 y sale 17:00 (7.5 h), resto completo:
        // neto $2,473.98, sin restar el retardo otra vez.
        val attendance = listOf(
            record("2026-12-07", at(7, 9, 30), at(7, 17))
        ) + (8..12).map { fullDay(it) }
        val result = net(attendance)
        assertEquals(247398L, result.grossCents)
        assertEquals(30L, result.earlyExitMinutes)
        assertEquals(0L, result.earlyExitCents)
        assertEquals(247398L, result.netCents)
    }

    @Test
    fun salidaUnaHoraAntesNeto244793() {
        // Lunes 09:00-16:00 (7 h), resto completo: neto $2,447.93.
        val attendance = listOf(
            record("2026-12-07", at(7, 9), at(7, 16))
        ) + (8..12).map { fullDay(it) }
        val result = net(attendance)
        assertEquals(244793L, result.grossCents)
        assertEquals(60L, result.earlyExitMinutes)
        assertEquals(0L, result.earlyExitCents)
        assertEquals(244793L, result.netCents)
    }

    @Test
    fun faltaNoOcupaTopeDelPrestamo() {
        // 1 falta + préstamo aprobado $1,041.67: el tope es 50% del
        // bruto $2,083.35 = $1,041.67 y cabe entero porque la falta
        // ya no ocupa el tope. Neto $1,041.68.
        val result = net(
            (7..11).map { fullDay(it) },
            listOf(loan(104167L, at(9, 12)))
        )
        assertEquals(104167L, result.loanCents)
        assertEquals(104168L, result.netCents)
    }

    // Decisión 2: turno olvidado acredita día completo máximo.
    @Test
    fun turnoOlvidadoAbiertoAcreditaDiaCompletoSinExtra() {
        // Entró el lunes 09:00 y nunca cerró; hoy es domingo. Ese
        // día vale completo y no acredita martes a sábado.
        val attendance = listOf(record("2026-12-07", at(7, 9), 0L)) +
            (8..12).map { fullDay(it) }
        val result = net(attendance)
        assertEquals(250000L, result.grossCents)
        assertEquals(0, result.absenceCount)
        assertEquals(0L, result.earlyExitMinutes)
        assertEquals(250000L, result.netCents)
    }

    @Test
    fun turnoOlvidadoSoloNoAcreditaVariosDias() {
        // Solo el turno olvidado del lunes, sin nada más: un día.
        val result = net(listOf(record("2026-12-07", at(7, 9), 0L)))
        assertEquals(41667L, result.grossCents)
        assertEquals(41667L, result.netCents)
    }

    @Test
    fun cerrarTardeIgualQueOlvidado() {
        // Cerró el miércoles un turno del lunes: día completo máximo.
        val attendance = listOf(record("2026-12-07", at(7, 9), at(9, 9))) +
            (8..12).map { fullDay(it) }
        val result = net(attendance)
        assertEquals(250000L, result.grossCents)
        assertEquals(250000L, result.netCents)
    }

    // Decisión 3: traslapados unidos, medianoche y fin de ciclo.
    @Test
    fun traslapadosSeUnenNoInflan() {
        // Dos registros cruzados el lunes 09:00-13:00 y 11:00-15:00:
        // unión 6 h = $312.50, no 8 h.
        val attendance = listOf(
            record("2026-12-07", at(7, 9), at(7, 13)),
            record("2026-12-07", at(7, 11), at(7, 15))
        )
        val earned = EmployeePayroll.earnedSoFarCents(
            salary, workDays, dailyHours, emp, attendance, weekStart, sundayAfter
        )
        assertEquals(31250L, earned)
        val byDate = EmployeePayroll.workedMillisByDate(dailyHours, emp, attendance, sundayAfter)
        assertEquals(6L * 3600000L, byDate["2026-12-07"])
    }

    @Test
    fun medianocheAcreditaAlDiaDondeCae() {
        // Viernes 22:00 a sábado 06:00: 2 h al viernes, 6 h al
        // sábado; el sábado no es falta.
        val attendance = listOf(record("2026-12-11", at(11, 22), at(12, 6)))
        val byDate = EmployeePayroll.workedMillisByDate(dailyHours, emp, attendance, sundayAfter)
        assertEquals(2L * 3600000L, byDate["2026-12-11"])
        assertEquals(6L * 3600000L, byDate["2026-12-12"])
        assertTrue("2026-12-12" in EmployeePayroll.attendedDates(dailyHours, emp, attendance, sundayAfter))
    }

    @Test
    fun horasDelDomingoNoSePierdenAlCerrarElSabado() {
        // Sábado 22:00 a domingo 06:00. Semana que cierra el sábado
        // 12: solo las 2 h del sábado. Semana siguiente (domingo 13
        // a sábado 19): las 6 h del domingo entran en ese ciclo.
        val attendance = listOf(record("2026-12-12", at(12, 22), at(13, 6)))
        val closingWeek = net(attendance, now = at(12, 23, 59) + 59999L) // sábado 23:59:59.999, como el pendiente
        assertEquals(10417L, closingWeek.grossCents) // 2 h
        val nextWeek = net(
            attendance, now = at(20, 10), start = at(13, 0), end = at(19, 0)
        )
        assertEquals(31250L, nextWeek.grossCents) // 6 h del domingo
    }

    // Decisión 5: NP conciliado, futuro rechazado, doble pago.
    @Test
    fun npConciliacion() {
        val accept = EmployeePayroll.PayrollPaymentDecision.ACCEPT
        val already = EmployeePayroll.PayrollPaymentDecision.ALREADY_PAID
        val mismatch = EmployeePayroll.PayrollPaymentDecision.MISMATCH
        val future = EmployeePayroll.PayrollPaymentDecision.FUTURE_PERIOD
        val noAmount = EmployeePayroll.PayrollPaymentDecision.NO_AMOUNT
        assertEquals(accept, EmployeePayroll.payrollPaymentDecision(
            "2026-12-12", "2026-12-13", 208335L, 208335L, alreadyPaid = false))
        assertEquals(already, EmployeePayroll.payrollPaymentDecision(
            "2026-12-12", "2026-12-13", 208335L, 208335L, alreadyPaid = true))
        assertEquals(mismatch, EmployeePayroll.payrollPaymentDecision(
            "2026-12-12", "2026-12-13", 166668L, 208335L, alreadyPaid = false))
        assertEquals(future, EmployeePayroll.payrollPaymentDecision(
            "2026-12-19", "2026-12-13", 208335L, 208335L, alreadyPaid = false))
        assertEquals(noAmount, EmployeePayroll.payrollPaymentDecision(
            "2026-12-12", "2026-12-13", null, 208335L, alreadyPaid = false))
    }

    // Decisión 6: versión TR.
    @Test
    fun versionTrSoloMayorOIgual() {
        assertTrue(EmployeePayroll.shouldAcceptProfileVersion(200L, 100L))
        assertTrue(EmployeePayroll.shouldAcceptProfileVersion(100L, 100L))
        assertFalse(EmployeePayroll.shouldAcceptProfileVersion(99L, 100L))
        // TR viejo sin versión no pisa uno con versión.
        assertFalse(EmployeePayroll.shouldAcceptProfileVersion(null, 100L))
        // Sin versión guardada, el TR viejo sí se acepta (como antes).
        assertTrue(EmployeePayroll.shouldAcceptProfileVersion(null, null))
        assertTrue(EmployeePayroll.shouldAcceptProfileVersion(100L, null))
    }

    @Test
    fun camposTrLlevanVer() {
        val fields = SeneSyncCore.workerProfileFields(
            emp, "Mónica", "3312345678", salary, Calendar.SATURDAY,
            dailyHours, monToSat, created, "Auxiliar", version = 123456L
        )
        assertTrue(fields.contains("VER" to "123456"))
        // La huella no depende de VER: reemitir lo mismo no sube versión.
        val sinVer = SeneSyncCore.workerProfileFields(
            emp, "Mónica", "3312345678", salary, Calendar.SATURDAY,
            dailyHours, monToSat, created, "Auxiliar"
        )
        assertEquals(
            SeneSyncCore.profileFingerprint(sinVer),
            SeneSyncCore.profileFingerprint(fields)
        )
    }

    @Test
    fun permisoPasadoConGoceSeAplica() {
        // Permiso pasado que llega en el TR (lista con el día ya
        // pasado y su goce): el día se paga y no es falta.
        val fields = mapOf(
            "EMP" to emp,
            "PER" to "2026-12-09/2026-12-09",
            "PEG" to "2026-12-09/2026-12-09"
        )
        val timeOff = WorkerTimeOffCore.desdeCamposTr(fields)
        assertEquals(1, timeOff.size)
        assertTrue(timeOff.first().conGoce)
        val paid = WorkerTimeOffCore.diasCubiertos(timeOff.filter { it.conGoce })
        val attendance = (7..12).filter { it != 9 }.map { fullDay(it) }
        val result = EmployeePayroll.payrollNetCents(
            salary, workDays, dailyHours, monToSat, emp, created,
            attendance, emptyList(), weekStart, weekEnd, sundayAfter,
            WorkerTimeOffCore.diasCubiertos(timeOff), paid
        )
        assertEquals(250000L, result.grossCents)
        assertEquals(0, result.absenceCount)
        assertEquals(250000L, result.netCents)
    }

    // Decisión 7: tope al autorizar y lo que no cabe visible.
    @Test
    fun autorizacionCabeEnTopeActual() {
        // Bruto $2,083.35, tope $1,041.67.
        assertTrue(EmployeePayroll.authorizationFitsCap(208335L, 0L, 104167L))
        assertFalse(EmployeePayroll.authorizationFitsCap(208335L, 0L, 104168L))
        assertFalse(EmployeePayroll.authorizationFitsCap(208335L, 50000L, 60000L))
        assertTrue(EmployeePayroll.authorizationFitsCap(208335L, 50000L, 54167L))
    }

    @Test
    fun loQueNoCabeQuedaFueraYVisible() {
        // Préstamo ya entregado de $1,250.00 y una falta: bruto
        // $2,083.35, caben $1,041.67, quedan fuera $208.33 sin
        // cobrarse después (loanRaw - loanCents, visible en pantalla).
        val result = net(
            (7..11).map { fullDay(it) },
            listOf(loan(125000L, at(9, 12)))
        )
        assertEquals(104167L, result.loanCents)
        assertEquals(20833L, result.loanRawCents - result.loanCents)
        assertEquals(104168L, result.netCents)
    }

    // Goce y sábado se conservan.
    @Test
    fun goceSemanaCompleta250000() {
        val attendance = (7..11).map { fullDay(it) }
        val result = net(attendance, paidTimeOff = setOf("2026-12-12"))
        assertEquals(250000L, result.netCents)
    }
}
