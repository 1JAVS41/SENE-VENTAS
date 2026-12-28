package com.sene.ventas

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Protocolo de códigos compactos SENE (diccionario v1).
 *
 * Cada operación de SENE VENTAS se convierte en un evento compacto [EC]
 * con ID único. Los eventos pendientes se guardan en cola local y se
 * agrupan cada 3 horas en un paquete [SYNC] para SeneAdmin. Solo los
 * eventos confirmados por ACK dejan de reenviarse; sin duplicados
 * (idempotente por ID); el cursor no avanza si no se guardó.
 *
 * Diccionario común versionado: docs/DICCIONARIO-SYNC-v1.md. La misma
 * versión (V=1) debe usarse en SENE VENTAS y en SeneAdmin.
 *
 * TRANSPORTE AL SERVIDOR: SyncTransport (SyncTransport.kt) envía el
 * paquete a POST /sync/upload y pregunta POST /sync/status para aplicar
 * el ACK. El paquete también se guarda en SYNC-PENDIENTES/ en el
 * teléfono; los eventos quedan pendientes hasta que llegue un ACK.
 * SeneAdmin consulta siempre su base local; el servidor solo comunica
 * novedades (ver el diccionario, reglas 1-14).
 */
object SeneSyncCore {
    const val DICT_VERSION = 1

    /** Tipos de evento (diccionario v1). */
    const val T_SALE = "V"
    const val T_INVENTORY_IN = "IE"
    const val T_INVENTORY_OUT = "IS"
    const val T_STOCK_INITIAL = "SI"
    const val T_CATALOG = "MC"
    const val T_DAMAGED = "PD"
    const val T_CASH_OPEN = "CA"
    const val T_CASH_CLOSE = "CC"
    const val T_ATTENDANCE_IN = "AE"
    const val T_ATTENDANCE_OUT = "AS"
    const val T_LOAN = "PR"
    // AB eliminado (M25): era un tipo huérfano, sin emisor en VENTAS
    // y sin manejo en el camino inverso. El servidor también lo quita.
    const val T_CONSUMPTION = "CO"
    const val T_PAYROLL = "NP"
    const val T_WORKER_PROFILE = "TR"
    const val T_PRODUCT_DELETED = "PE"
    const val T_WORKER_REMOVED = "BT"

    /** Quita |, saltos de línea y espacios sobrantes; recorta a 120 caracteres. */
    fun sanitize(value: String): String =
        value.replace('|', ' ').replace('\n', ' ').replace('\r', ' ').replace(Regex("\\s+"), " ").trim().take(120)

    /**
     * Código reservado de venta libre (A1, auditoría 2026-12-27).
     * En el campo P de una venta viaja `SENELIBRE:<n>` (n = renglones
     * libres) para que el evento nunca salga sin productos, y cada
     * renglón viaja en LIB1, LIB2, ... como `nombre~centavos`.
     * SeneAdmin NO debe bajar existencia por SENELIBRE ni crearlo como
     * producto: debe mostrar cada LIBn como renglón de la venta.
     * Ningún producto real puede usar un código que empiece así.
     */
    const val FREE_SALE_CODE = "SENELIBRE"
    /** Cantidad máxima por operación que acepta la sincronización (B3). */
    const val MAX_QTY = 100000

    /**
     * B3 (auditoría 2026-12-27): código válido para sincronizar. Sin
     * separadores del protocolo (| , : = ; ~), sin espacios ni saltos,
     * máximo 64 caracteres y nunca el código reservado de venta libre.
     */
    fun isValidProductCode(code: String): Boolean {
        val c = code.trim()
        if (c.isEmpty() || c.length > 64) return false
        if (c.uppercase().startsWith(FREE_SALE_CODE)) return false
        return c.none { it == '|' || it == ',' || it == ':' || it == '=' || it == ';' || it == '~' || it.isWhitespace() || it.isISOControl() }
    }

    /** Cantidad válida para sincronizar (B3): 1..MAX_QTY. */
    fun isValidQty(qty: Int): Boolean = qty in 1..MAX_QTY

    /**
     * Foto de producto preparada (2026-12-27): campo FOTO con el JPEG
     * chico en base64 (máx. 512 px, ~60 KB en base64) o FOTO=- si se
     * quitó. HOY NO VIAJA: el cliente recorta cada campo a 120 caracteres
     * en [sanitize] y la validación del servidor (copia server-sene)
     * rechaza cualquier campo de más de 500 caracteres, así que mandar
     * FOTO ahora haría inválido todo el evento MC/SI/IE y se perdería
     * también el cambio de precio/categoría/existencia. Por eso
     * [PHOTO_SYNC_ENABLED] está apagado y los emisores ni lo incluyen:
     * la foto queda solo en este teléfono hasta que el servidor acepte
     * FOTO y SeneAdmin la guarde y la muestre. Al activarlo hay que
     * acordar el campo en el diccionario (docs/DICCIONARIO-SYNC-v1.md).
     */
    const val PHOTO_SYNC_ENABLED = false

    /**
     * Campo FOTO listo para un evento de producto, o null si no debe
     * viajar: null = sin cambio de foto, "" = foto quitada (FOTO=-),
     * base64 válido y dentro del tope = FOTO=<base64>. Una foto inválida
     * o demasiado grande nunca viaja ni recorta el evento. Pura.
     */
    fun photoField(photo: String?): Pair<String, String>? = when {
        photo == null -> null
        photo.isEmpty() -> "FOTO" to "-"
        ProductPhotoCore.isValidPhotoBase64(photo) -> "FOTO" to photo
        else -> null
    }

    /** El campo FOTO solo se incluye si el envío está activado. Pura. */
    fun photoFieldIfEnabled(photo: String?): Pair<String, String>? =
        if (PHOTO_SYNC_ENABLED) photoField(photo) else null

    /**
     * Campos LIBn de los renglones de venta libre (A1): LIB1, LIB2...
     * con `nombre~centavos`. El nombre va sin separadores del formato
     * (~ | ;) y recortado para que el campo nunca pase de 120
     * caracteres ni se corte a la mitad al construir el evento. Pura.
     */
    fun freeSaleFields(items: List<Pair<String, Long>>): List<Pair<String, String>> =
        items.mapIndexed { index, (name, cents) ->
            val clean = name.replace('~', ' ').replace('|', ' ').replace(';', ' ')
                .replace(Regex("\\s+"), " ").trim().ifBlank { "Venta libre" }.take(80)
            "LIB" + (index + 1) to clean + "~" + cents.coerceAtLeast(0L)
        }

    /**
     * Campo DET de una venta (A2): codigo~nombre~precio~categoria por
     * producto, separados con ; (precio en pesos con 2 decimales), para
     * que SeneAdmin dé de alta la ficha si aún no conoce el código en
     * vez de crearla provisional. Nombre/categoría van sin separadores
     * (~ ; |). buildEvent recorta cada campo a 120 caracteres: solo
     * viajan renglones completos que quepan, nunca uno cortado a la
     * mitad (los que no quepan ya viajaron por SI/IE/MC al darlos de
     * alta, y SeneAdmin no atora la venta por desconocido). Pura.
     */
    fun catalogDetailField(
        items: List<Triple<String, String, Pair<Double, String>>>
    ): String {
        fun clean(v: String) = v.replace('~', ' ').replace(';', ' ')
            .replace('|', ' ').replace(Regex("\\s+"), " ").trim()
        val parts = mutableListOf<String>()
        var length = 0
        for ((code, name, priceCategory) in items) {
            if (!isValidProductCode(code)) continue
            val part = code + "~" + clean(name).take(40) + "~" +
                money(priceCategory.first.coerceAtLeast(0.0)) + "~" +
                clean(priceCategory.second).take(24)
            val extra = part.length + if (parts.isEmpty()) 0 else 1
            if (length + extra > 120) break
            parts.add(part); length += extra
        }
        return parts.joinToString(";")
    }

    /** Dinero en pesos con 2 decimales, sin comas ni símbolo ($350.00 -> "350.00"). */
    fun money(value: Double): String =
        String.format(Locale.US, "%.2f", value)

    /** Dinero en centavos a pesos con 2 decimales. */
    fun moneyCents(cents: Long): String = money(cents / 100.0)

    /**
     * Campo CAJ del saldo de caja para un evento [EC] (dueño
     * 2026-12-02 00:56 CST): el saldo en pesos con 2 decimales, en
     * el mismo formato que IMP (moneyCents). Solo con turno abierto:
     * sin turno Store.cashBalance se lee como $0 y ese cero no es
     * el saldo real, así que no viaja nada. Pura.
     */
    fun cashField(shiftOpen: Boolean, cashCents: Long): Pair<String, String>? =
        if (shiftOpen) "CAJ" to moneyCents(cashCents) else null

    /** Hora local HH:mm a partir de epoch millis. */
    fun hourMinute(ts: Long): String =
        SimpleDateFormat("HH:mm", Locale("es", "MX")).format(Date(ts))

    /**
     * ID único del evento: E + epoch millis + - + secuencia de 3 dígitos.
     * El formato es el del diccionario v1 (E<epoch>-<seq>) y no cambia:
     * el servidor valida ese formato. Para que dos teléfonos con la
     * misma instalación (o un teléfono con los datos borrados y el
     * reloj atrás) no repitan un ID, la secuencia lleva sumada una sal
     * aleatoria de 3 dígitos, fija por teléfono (SeneSync la genera
     * una vez al emitir): el ID sigue siendo E<epoch>-<seq> de 3
     * dígitos, pero dos teléfonos casi nunca coinciden en el mismo
     * milisegundo con la misma secuencia.
     */
    fun newEventId(ts: Long, seq: Long, salt: Long = 0L): String =
        "E" + ts + "-" + String.format(Locale.US, "%03d", (seq + salt) % 1000)

    /**
     * Construye una línea [EC] con un ID ya generado. Los campos vacíos
     * se omiten. FOTO es la única excepción al recorte de 120 de
     * [sanitize]: un base64 recortado sería una foto corrupta, así que
     * FOTO viaja completo si es válido (o FOTO=-) y si no es válido se
     * omite el campo entero, nunca se corta a la mitad. Hoy ningún
     * emisor lo incluye (ver [PHOTO_SYNC_ENABLED]).
     */
    fun buildEvent(id: String, type: String, fields: List<Pair<String, String>>): String {
        val sb = StringBuilder("[EC] ID=").append(id).append("|T=").append(type)
        for ((k, v) in fields) {
            if (v.isBlank()) continue
            if (k == "FOTO") {
                if (v == "-" || ProductPhotoCore.isValidPhotoBase64(v)) {
                    sb.append("|FOTO=").append(v)
                }
            } else {
                sb.append("|").append(k).append("=").append(sanitize(v))
            }
        }
        return sb.toString()
    }

    /** Extrae el ID de una línea [EC] (o "" si no tiene formato). */
    fun eventIdOf(line: String): String {
        val s = line.substringAfter("[EC] ID=", "")
        if (s.isEmpty()) return ""
        return s.substringBefore('|').trim()
    }

    /** Agrega la línea si su ID no está ya en la lista (sin duplicados). */
    fun dedupeAdd(events: List<String>, line: String): List<String> {
        val id = eventIdOf(line)
        if (id.isNotEmpty() && events.any { eventIdOf(it) == id }) return events
        return events + line
    }

    /** Construye el paquete [SYNC] o null si no hay eventos pendientes. */
    fun buildPackage(events: List<String>, batch: Long, installationId: String): String? {
        if (events.isEmpty()) return null
        val sb = StringBuilder("[SYNC]\nV=").append(DICT_VERSION)
            .append("\nFROM=VENTAS\nTO=SENEADMIN")
        if (installationId.isNotBlank()) sb.append("\nINST=").append(sanitize(installationId))
        sb.append("\nBATCH=").append(String.format(Locale.US, "%06d", batch))
            .append("\nN=").append(events.size)
        for (e in events) sb.append("\n").append(e)
        sb.append("\n[/SYNC]")
        return sb.toString()
    }

    /** Resultado de interpretar un ACK. */
    data class Ack(val batch: String, val ok: List<String>, val errors: List<String>)

    /** Interpreta un ACK del servidor/SeneAdmin (formato del diccionario §8). */
    fun parseAck(text: String): Ack {
        var batch = ""
        var ok = emptyList<String>()
        var errors = emptyList<String>()
        for (raw in text.lines()) {
            val line = raw.trim()
            when {
                line.startsWith("BATCH=") -> batch = line.removePrefix("BATCH=").trim()
                line.startsWith("OK=") -> ok = line.removePrefix("OK=").split(",").map { it.trim() }.filter { it.isNotEmpty() }
                line.startsWith("ERROR=") -> errors = line.removePrefix("ERROR=").split(",").map { it.trim() }.filter { it.isNotEmpty() }
            }
        }
        return Ack(batch, ok, errors)
    }

    /** Quita de la lista los eventos confirmados por ACK; los fallidos quedan. */
    fun applyAckToList(events: List<String>, okIds: List<String>): List<String> {
        if (okIds.isEmpty()) return events
        val ok = okIds.toSet()
        return events.filter { eventIdOf(it) !in ok }
    }

    /**
     * Campos del evento TR (perfil de trabajador) en el orden del
     * diccionario §6. DIA y DLAB son números de la semana (1=domingo …
     * 7=sábado, como Calendar); SUE es el sueldo semanal en pesos con
     * 2 decimales (en el teléfono se guarda en centavos); FCH es la
     * fecha de creación en milisegundos epoch. TEL y PUE se omiten
     * si están vacíos (buildEvent no escribe campos vacíos).
     */

    // ---------- Camino inverso: paquetes que bajan de SeneAdmin (punto 6) ----------

    /** Paquete [SYNC] inverso interpretado (FROM=SENEADMIN, TO=VENTAS). */
    data class ReversePackage(
        val version: Int,
        val installationId: String,
        val batch: String,
        val events: List<Map<String, String>>
    )

    /**
     * Campos CLAVE=valor de una línea [EC]. Null si no es una línea
     * [EC] válida (sin ID o sin T, o con un campo sin =). Pura.
     */
    fun parseEventFields(line: String): Map<String, String>? {
        val t = line.trim()
        if (!t.startsWith("[EC]")) return null
        val out = mutableMapOf<String, String>()
        for (part in t.removePrefix("[EC]").trim().split("|")) {
            val eq = part.indexOf("=")
            if (eq <= 0) return null
            out[part.substring(0, eq).trim()] = part.substring(eq + 1)
        }
        if (out["ID"].isNullOrBlank() || out["T"].isNullOrBlank()) return null
        return out
    }

    /**
     * Interpreta un paquete [SYNC] que baja de SeneAdmin. Null si no
     * es válido: debe empezar con [SYNC] y terminar con [/SYNC], traer
     * V=1, FROM=SENEADMIN, TO=VENTAS, INST y BATCH, y N debe coincidir
     * con la cantidad de eventos [EC] (cada uno con ID y T). Pura.
     */
    fun parseSyncPackage(text: String): ReversePackage? {
        val lines = text.replace("\r\n", "\n").replace("\r", "\n").split("\n")
        val first = lines.indexOfFirst { it.trim().isNotEmpty() }
        if (first < 0 || lines[first].trim() != "[SYNC]") return null
        var last = lines.size - 1
        while (last > first && lines[last].trim().isEmpty()) last--
        if (lines[last].trim() != "[/SYNC]") return null
        var version = -1
        var from = ""
        var to = ""
        var inst = ""
        var batch = ""
        var n = -1
        val events = mutableListOf<Map<String, String>>()
        for (i in first + 1 until last) {
            val line = lines[i].trim()
            if (line.isEmpty()) continue
            if (line.startsWith("[EC]")) {
                val fields = parseEventFields(line) ?: return null
                events.add(fields)
                continue
            }
            val eq = line.indexOf("=")
            if (eq <= 0) return null
            when (line.substring(0, eq).trim()) {
                "V" -> version = line.substring(eq + 1).trim().toIntOrNull() ?: -1
                "FROM" -> from = line.substring(eq + 1).trim()
                "TO" -> to = line.substring(eq + 1).trim()
                "INST" -> inst = line.substring(eq + 1).trim()
                "BATCH" -> batch = line.substring(eq + 1).trim()
                "N" -> n = line.substring(eq + 1).trim().toIntOrNull() ?: -1
            }
        }
        if (version != DICT_VERSION) return null
        if (from != "SENEADMIN" || to != "VENTAS") return null
        if (inst.isBlank() || batch.isBlank()) return null
        if (n != events.size) return null
        return ReversePackage(version, inst, batch, events)
    }

    /**
     * "4800.00" -> 480000, "4800" -> 480000, "48.5" -> 4850. Null si no
     * es dinero válido (letras, más de 2 decimales, vacío). Pura.
     */
    fun parseMoneyCentsStrict(value: String): Long? {
        val v = value.trim()
        if (!Regex("^\\d+(\\.\\d{1,2})?$").matches(v)) return null
        val parts = v.split(".")
        val pesos = parts[0].toLongOrNull() ?: return null
        if (pesos < 0L || pesos > 100000000L) return null
        val cents = if (parts.size == 2) (parts[1] + "00").substring(0, 2).toLong() else 0L
        return pesos * 100 + cents
    }

    /**
     * "2,3,4,5,6" -> setOf(2,3,4,5,6). Null si hay un número fuera de
     * 1..7 o no numérico. Pura.
     */
    fun parseDaySet(value: String): Set<Int>? {
        if (value.isBlank()) return null
        val out = mutableSetOf<Int>()
        for (part in value.split(",")) {
            val n = part.trim().toIntOrNull() ?: return null
            if (n !in 1..7) return null
            out.add(n)
        }
        return out
    }

    /**
     * Resultado de aplicar un evento inverso (TR o decisión PR).
     * `ok` = se aplicó (va en OK del ACK). `ok=false` con
     * `defer=false` = ERROR (va en ERROR del ACK y el servidor no
     * lo vuelve a mandar). `defer=true` = "todavía no": no se aplicó
     * nada y el evento NO va en ninguna de las dos listas, así el
     * servidor lo vuelve a mandar en el próximo pull (decisión del
     * dueño 2026-12-02 00:56 CST: si la caja no alcanza al autorizar,
     * la autorización espera a que haya caja).
     */
    data class ReverseApply(val ok: Boolean, val reason: String = "", val defer: Boolean = false)

    /**
     * Aplica un TR que llegó de SeneAdmin (camino inverso, punto 6).
     *
     * Reglas (diccionario v1 §6 TR, dirección inversa):
     * - EMP es obligatorio y debe ser un perfil que ya existe en VENTAS:
     *   un TR inverso NUNCA crea perfiles.
     * - Lo que viene omitido se conserva: NOM, TEL, PUE, SUE, DIA, HOR,
     *   DLAB, FCH, HE, HX, TOL, PSL/PPH y VAC/PER solo cambian si vienen.
     * - FCH solo se pone si el perfil no tenía fecha (createdAt<=0):
     *   nunca se reescribe la fecha original.
     * - El PIN solo cambia si vienen PSL y PPH juntos y válidos (sal 32
     *   hex, hash 64 hex): se guarda el par tal cual, sin conocer el PIN
     *   en claro. Uno solo, o inválido, es ERROR.
     * - ACT: "1" = activo, "0" = dado de baja (solo lo manda SeneAdmin).
     *   Con "0" el trabajador ya no puede iniciar turno; con "1" se
     *   reactiva. Otro valor es ERROR. Si no viene, el estado no cambia.
     * - VAC/PER: si viene al menos uno de los dos, la lista aprobada de
     *   ese trabajador se reemplaza por la que trae el TR (lista
     *   completa; lo que no viene deja de estar aprobado). Si no viene
     *   ninguno, se conserva la lista guardada.
     * - La nómina solo se toca si viene SUE, DIA, HOR o DLAB. Si no hay
     *   configuración guardada y falta SUE o DLAB, es ERROR.
     * - Todo se valida antes de aplicar nada; si algo no es válido, no
     *   se aplica nada y el evento va en ERROR (el servidor no lo vuelve
     *   a mandar). Reaplicar el mismo TR deja lo mismo (idempotente).
     * - VER (nómina 2026-12-27): versión del perfil en milisegundos
     *   del cambio. La parte de perfil (nombre, sueldo, horario, PIN,
     *   ACT) solo se acepta con VER mayor o igual a la guardada; un
     *   TR viejo sin VER no pisa un perfil ya versionado. Se aceptan
     *   también los alias VTR/REV al leer; VENTAS emite VER. Los
     *   permisos/vacaciones (VAC/PER/VAG/PEG y QPER/QVAC) se aplican
     *   SIEMPRE, también los de días pasados con su goce, aunque la
     *   parte de perfil venga vieja.
     */
    fun applyReverseProfile(c: Context, fields: Map<String, String>): ReverseApply {
        val app = c.applicationContext
        val emp = fields["EMP"]?.trim() ?: ""
        if (emp.isBlank()) return ReverseApply(false, "sin EMP")
        val profile = WorkerProfiles.all(app).firstOrNull { it.id == emp }
            ?: return ReverseApply(false, "trabajador no existe en VENTAS")
        // ---- Versión del perfil (VER) ----
        val versionRaw = listOf("VER", "VTR", "REV")
            .firstNotNullOfOrNull { fields[it]?.trim()?.takeIf { v -> v.isNotBlank() } }
        val incomingVersion = versionRaw?.toLongOrNull()?.takeIf { it > 0L }
        if (versionRaw != null && incomingVersion == null) {
            return ReverseApply(false, "VER inválido")
        }
        val storedVersion = EmployeePayroll.profileVersion(app, emp)?.first
        if (!EmployeePayroll.shouldAcceptProfileVersion(incomingVersion, storedVersion)) {
            // TR viejo (o sin versión) contra un perfil ya versionado:
            // no pisa sueldo/nombre/horario/PIN/ACT, pero los permisos
            // y vacaciones que traiga SÍ se aplican, también pasados.
            val qperOld = fields["QPER"]?.trim()?.takeIf { it.isNotBlank() }
            val qvacOld = fields["QVAC"]?.trim()?.takeIf { it.isNotBlank() }
            if (qperOld != null && !WorkerTimeOffCore.fechaValida(qperOld)) {
                return ReverseApply(false, "QPER inválido")
            }
            if (qvacOld != null && !WorkerTimeOffCore.fechaValida(qvacOld)) {
                return ReverseApply(false, "QVAC inválido")
            }
            val timeOffBeforeOld = WorkerTimeOff.forWorker(app, emp)
            fun rollbackOld(): ReverseApply {
                try { WorkerTimeOff.restoreForWorker(app, emp, timeOffBeforeOld) } catch (_: Exception) { }
                return ReverseApply(false, "no se pudieron guardar los permisos del TR viejo", defer = true)
            }
            if (fields.containsKey("VAC") || fields.containsKey("PER")) {
                if (!WorkerTimeOff.replaceForWorker(app, emp, WorkerTimeOffCore.desdeCamposTr(fields))) {
                    return rollbackOld()
                }
            }
            if (qperOld != null &&
                !WorkerTimeOff.removeDay(app, emp, WorkerTimeOffCore.Tipo.PERMISO, qperOld)) {
                return rollbackOld()
            }
            if (qvacOld != null &&
                !WorkerTimeOff.removeDay(app, emp, WorkerTimeOffCore.Tipo.VACACIONES, qvacOld)) {
                return rollbackOld()
            }
            return ReverseApply(true, "TR viejo sin versión vigente: perfil conservado, permisos aplicados")
        }
        // ---- Validar todo antes de aplicar nada ----
        val sue = fields["SUE"]?.let { parseMoneyCentsStrict(it) }
        if (fields.containsKey("SUE") && sue == null) return ReverseApply(false, "SUE inválido")
        val dia = fields["DIA"]?.toIntOrNull()?.takeIf { it in 1..7 }
        if (fields.containsKey("DIA") && dia == null) return ReverseApply(false, "DIA inválido")
        val hor = fields["HOR"]?.toIntOrNull()?.takeIf { it in 1..24 }
        if (fields.containsKey("HOR") && hor == null) return ReverseApply(false, "HOR inválido")
        val dlab = fields["DLAB"]?.let { parseDaySet(it) }
        if (fields.containsKey("DLAB") && (dlab == null || dlab.isEmpty())) return ReverseApply(false, "DLAB inválido")
        val fch = fields["FCH"]?.toLongOrNull()?.takeIf { it > 0 }
        if (fields.containsKey("FCH") && fch == null) return ReverseApply(false, "FCH inválido")
        val he = fields["HE"]?.trim()?.takeIf { it.isNotBlank() }
        val hx = fields["HX"]?.trim()?.takeIf { it.isNotBlank() }
        val tol = fields["TOL"]?.toIntOrNull()
        if (he != null && !WorkerScheduleStore.isHourMinute(he)) return ReverseApply(false, "HE inválida")
        if (hx != null && !WorkerScheduleStore.isHourMinute(hx)) return ReverseApply(false, "HX inválida")
        if (tol != null && tol !in 0..120) return ReverseApply(false, "TOL inválido")
        // M11 (auditoría 2026-12-27): horario nocturno válido
        // (22:00-06:00 cruza medianoche, igual que el almacén de
        // horarios). Solo se rechaza entrada igual a salida.
        if (he != null && hx != null && he == hx) return ReverseApply(false, "HE y HX no pueden ser la misma hora")
        val act = fields["ACT"]?.trim()
        if (act != null && act != "0" && act != "1") return ReverseApply(false, "ACT inválido")
        // B11: quitar un día pasado de permiso/vacación (QPER/QVAC).
        val qper = fields["QPER"]?.trim()?.takeIf { it.isNotBlank() }
        val qvac = fields["QVAC"]?.trim()?.takeIf { it.isNotBlank() }
        if (qper != null && !WorkerTimeOffCore.fechaValida(qper)) {
            return ReverseApply(false, "QPER inválido")
        }
        if (qvac != null && !WorkerTimeOffCore.fechaValida(qvac)) {
            return ReverseApply(false, "QVAC inválido")
        }
        val pinSalt = fields["PSL"]?.trim()?.takeIf { it.isNotBlank() }
        val pinHash = fields["PPH"]?.trim()?.takeIf { it.isNotBlank() }
        val hasPin = pinSalt != null || pinHash != null
        if (hasPin && !WorkerProfiles.isPinPairValid(pinSalt ?: "", pinHash ?: "")) {
            return ReverseApply(false, "par PIN inválido")
        }
        // ---- Validar lo que depende de lo ya guardado, ANTES de tocar
        // nada (M12, auditoría 2026-12-27): antes, si guardar la nómina
        // fallaba, el perfil/horario ya habían cambiado y las
        // vacaciones se perdían. Ahora todo se valida primero y, si un
        // guardado falla a mitad, se vuelve atrás a la foto anterior.
        val name = fields["NOM"]?.trim()?.takeIf { it.isNotBlank() }
        val phone = fields["TEL"]?.trim()?.takeIf { it.isNotBlank() }
        val role = fields["PUE"]?.trim()?.takeIf { it.isNotBlank() }
        val oldCfg = EmployeePayroll.config(app, emp)
        val newCfg = if (sue != null || dia != null || hor != null || dlab != null) {
            if (oldCfg != null) {
                oldCfg.copy(
                    employee = name ?: oldCfg.employee,
                    dailyHours = hor ?: oldCfg.dailyHours,
                    weeklySalaryCents = sue ?: oldCfg.weeklySalaryCents,
                    payDay = dia ?: oldCfg.payDay,
                    workDaysOfWeek = dlab ?: oldCfg.workDaysOfWeek
                )
            } else {
                if (sue == null || dlab == null) {
                    return ReverseApply(false, "sin SUE o DLAB para crear la nómina")
                }
                EmployeePayroll.Config(
                    employee = name ?: profile.name,
                    dailyHours = hor ?: 8,
                    weeklySalaryCents = sue,
                    workDays = dlab.size,
                    restDay = EmployeePayroll.restDaysOfWeek(dlab).firstOrNull() ?: java.util.Calendar.SUNDAY,
                    payDay = dia ?: java.util.Calendar.SATURDAY,
                    workDaysOfWeek = dlab,
                    employeeId = emp,
                    createdAt = fch ?: profile.createdAt
                )
            }
        } else null
        if (newCfg != null && (newCfg.weeklySalaryCents <= 0L || newCfg.dailyHours !in 1..24 ||
                newCfg.workDaysOfWeek.isEmpty())) {
            return ReverseApply(false, "nómina inválida")
        }
        val oldSchedule = WorkerScheduleStore.get(app, emp)
        if (he != null || hx != null || tol != null) {
            val mergedHe = he ?: oldSchedule?.entryHour
            val mergedHx = hx ?: oldSchedule?.exitHour
            val mergedTol = tol ?: oldSchedule?.toleranceMin
            // Horario incompleto sin nada guardado se ignora, como
            // antes; horario completo pero inválido (entrada igual a
            // salida) rechaza el TR entero antes de aplicar nada.
            if (mergedHe != null && mergedHx != null && mergedTol != null && mergedHe == mergedHx) {
                return ReverseApply(false, "HE y HX no pueden ser la misma hora")
            }
        }
        // ---- Aplicar con vuelta atrás ----
        val profilesBefore = WorkerProfiles.all(app)
        val timeOffBefore = WorkerTimeOff.forWorker(app, emp)
        val configHistoryBefore = EmployeePayroll.configHistorySnapshot(app)
        fun rollback(): ReverseApply {
            try { WorkerProfiles.restoreAll(app, profilesBefore) } catch (_: Exception) { }
            try { EmployeePayroll.restoreConfig(app, emp, oldCfg) } catch (_: Exception) { }
            try { EmployeePayroll.restoreConfigHistory(app, configHistoryBefore) } catch (_: Exception) { }
            try { WorkerScheduleStore.restore(app, emp, oldSchedule) } catch (_: Exception) { }
            try { WorkerTimeOff.restoreForWorker(app, emp, timeOffBefore) } catch (_: Exception) { }
            return ReverseApply(false, "no se pudo guardar el TR completo; no se aplicó nada")
        }
        if (name != null || phone != null || fch != null) {
            if (!WorkerProfiles.updateDetails(app, emp, name, phone, fch)) return rollback()
        }
        if (role != null && !WorkerProfiles.updateRole(app, emp, role)) return rollback()
        if (act != null && !WorkerProfiles.setActive(app, emp, act == "1")) return rollback()
        if (hasPin && !WorkerProfiles.applyPinHash(app, emp, pinSalt!!, pinHash!!)) return rollback()
        if (newCfg != null && !EmployeePayroll.saveConfig(app, newCfg)) return rollback()
        // El horario se guarda y con él se calcula el retardo al iniciar
        // el turno (WorkerScheduleStore.lateMinutes); si viene incompleto
        // y no había nada guardado, se ignora sin fallar el TR: lo
        // importante es el perfil. Si viene completo y no se puede
        // guardar, el TR entero se vuelve atrás (M12).
        if (he != null || hx != null || tol != null) {
            val complete = (he ?: oldSchedule?.entryHour) != null &&
                (hx ?: oldSchedule?.exitHour) != null && (tol ?: oldSchedule?.toleranceMin) != null
            if (complete && !WorkerScheduleStore.save(app, emp, he, hx, tol)) return rollback()
        }
        if (fields.containsKey("VAC") || fields.containsKey("PER")) {
            if (!WorkerTimeOff.replaceForWorker(app, emp, WorkerTimeOffCore.desdeCamposTr(fields))) {
                return rollback()
            }
        }
        // B11: el día quitado manda aunque la lista VAC/PER ya no lo
        // traiga por viejo (replaceForWorker conserva días pasados):
        // se quita después de reemplazar, con su goce.
        if (qper != null &&
            !WorkerTimeOff.removeDay(app, emp, WorkerTimeOffCore.Tipo.PERMISO, qper)) {
            return rollback()
        }
        if (qvac != null &&
            !WorkerTimeOff.removeDay(app, emp, WorkerTimeOffCore.Tipo.VACACIONES, qvac)) {
            return rollback()
        }
        // Guardar la versión aceptada con la huella de los datos ya
        // aplicados, para que un TR viejo posterior no los pise y la
        // reemisión de VENTAS lleve esta misma versión (no una nueva
        // con datos viejos). Si no se puede guardar, queda en espera
        // y el reintento reaplica lo mismo (idempotente).
        if (incomingVersion != null) {
            val freshProfile = WorkerProfiles.all(app).firstOrNull { it.id == emp }
            val freshCfg = EmployeePayroll.config(app, emp)
            val fingerprint = if (freshProfile != null && freshCfg != null) {
                val created = EmployeePayroll.effectiveCreatedAt(app, freshCfg)
                    ?: freshCfg.createdAt.takeIf { it > 0L } ?: incomingVersion
                profileFingerprint(workerProfileFields(
                    freshProfile.id, freshProfile.name, freshProfile.phone,
                    freshCfg.weeklySalaryCents, freshCfg.payDay, freshCfg.dailyHours,
                    freshCfg.workDaysOfWeek, created, freshProfile.role))
            } else ""
            if (!EmployeePayroll.storeProfileVersion(app, emp, incomingVersion, fingerprint)) {
                return ReverseApply(false, "no se pudo guardar la versión del perfil", defer = true)
            }
        }
        return ReverseApply(true)
    }

    /** Huella de los datos de perfil que emite VENTAS (sin VER). Pura. */
    fun profileFingerprint(fields: List<Pair<String, String>>): String =
        fields.filter { it.first != "VER" }
            .joinToString("|") { it.first + "=" + it.second }
            .hashCode().toString(16)

    /**
     * M23: corrección de turno que baja de SeneAdmin (AE con COR=1,
     * FCH=yyyy-MM-dd, INMS/OUTMS en ms; HX/OUTMS se omiten si sigue
     * en curso). Se ramifica por COR=1 antes de cualquier AE normal:
     * un AE sin COR en el camino inverso no es una corrección y no
     * se aplica. Al guardar las horas corregidas, la salida
     * anticipada y la nómina se recalculan solas (leen asistencia).
     * Idempotente: reaplicar deja las mismas horas.
     */
    fun applyShiftCorrection(c: Context, fields: Map<String, String>): ReverseApply {
        if (fields["COR"]?.trim() != "1") {
            return ReverseApply(false, "AE sin COR=1 no es corrección de turno")
        }
        val app = c.applicationContext
        val emp = fields["EMP"]?.trim().orEmpty()
        if (emp.isBlank()) return ReverseApply(false, "corrección sin EMP")
        if (WorkerProfiles.all(app).none { it.id == emp }) {
            return ReverseApply(false, "trabajador no existe en VENTAS")
        }
        val date = fields["FCH"]?.trim().orEmpty()
        if (!WorkerTimeOffCore.fechaValida(date)) {
            return ReverseApply(false, "corrección sin fecha válida")
        }
        val inTs = fields["INMS"]?.trim()?.toLongOrNull()?.takeIf { it > 0L }
            ?: return ReverseApply(false, "corrección sin hora de entrada")
        val outRaw = fields["OUTMS"]?.trim()?.takeIf { it.isNotBlank() }
        val outTs = if (outRaw == null) 0L
            else outRaw.toLongOrNull()?.takeIf { it > inTs }
                ?: return ReverseApply(false, "corrección con salida inválida")
        val motive = fields["MOT"]?.trim().orEmpty()
        return if (EmployeePayroll.applyShiftCorrection(app, emp, date, inTs, outTs, motive)) {
            ReverseApply(true)
        } else {
            ReverseApply(false, "no se pudo guardar la corrección de turno")
        }
    }

    /**
     * Aplica una baja de trabajador (BT) que llegó de SeneAdmin (camino
     * inverso, punto 6). Desactiva el perfil, no lo borra: se conservan
     * su historial, sus asistencias y su nómina, y ya no puede iniciar
     * turno (igual que ACT=0). Idempotente: si el perfil no existe o ya
     * está desactivado, no se rompe nada y se confirma igual.
     */
    fun applyWorkerRemoval(c: Context, fields: Map<String, String>): ReverseApply {
        val app = c.applicationContext
        val emp = fields["EMP"]?.trim() ?: ""
        if (emp.isBlank()) return ReverseApply(false, "sin EMP")
        val profile = WorkerProfiles.all(app).firstOrNull { it.id == emp }
            ?: return ReverseApply(true, "trabajador no existe en VENTAS")
        if (!profile.active) return ReverseApply(true, "ya estaba dado de baja")
        return if (WorkerProfiles.setActive(app, emp, false)) ReverseApply(true)
        else ReverseApply(false, "no se pudo dar de baja al trabajador")
    }

    /**
     * Aplica un pago de nómina (NP) que llegó de SeneAdmin: el dueño
     * pagó esa semana en SeneAdmin y VENTAS debe dejar de mostrarla
     * como "NÓMINA PENDIENTE DE PAGO" y no permitir confirmarla otra
     * vez. El NP trae EMP, PER=periodo y NET=neto pagado.
     *
     * Conciliación (nómina 2026-12-27, decisión del dueño 5):
     * - PER futuro (semana que no termina) se rechaza.
     * - NET se concilia contra el neto calculado aquí para esa
     *   semana. Si difiere, NO se marca pagada en silencio ni se
     *   liquidan préstamos: queda discrepancia visible y el NP
     *   queda en espera (defer) para reintentarse cuando los datos
     *   concilien. Sin NET tampoco se marca pagada.
     * - Si ya estaba pagada aquí y el NET coincide, es idempotente.
     *   Si ya estaba pagada y el NET difiere, se anota la
     *   discrepancia visible y se confirma (ya no hay nada que
     *   liquidar otra vez; el doble pago externo no se deshace aquí).
     */
    fun applyPayrollPayment(c: Context, fields: Map<String, String>): ReverseApply {
        val app = c.applicationContext
        val emp = fields["EMP"]?.trim().orEmpty()
        if (emp.isBlank()) return ReverseApply(false, "NP sin EMP")
        val period = fields["PER"]?.trim().orEmpty()
        // Fecha real y día de cierre del ciclo (el día de pago
        // configurado; sábado por regla del dueño si no hay
        // configuración). Cualquier otra fecha no es pago de semana.
        if (!WorkerTimeOffCore.fechaValida(period)) return ReverseApply(false, "NP sin periodo válido")
        val cfg = EmployeePayroll.config(app, emp)
        val known = WorkerProfiles.all(app).any { it.id == emp } || cfg != null
        if (!known) return ReverseApply(false, "trabajador no existe en VENTAS", defer = true)
        val periodMillis = try {
            java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(period)?.time ?: 0L
        } catch (_: Exception) { 0L }
        val periodDow = java.util.Calendar.getInstance().apply { timeInMillis = periodMillis }
            .get(java.util.Calendar.DAY_OF_WEEK)
        if (periodDow != (cfg?.payDay ?: java.util.Calendar.SATURDAY)) {
            return ReverseApply(false, "NP con periodo que no es el día de cierre")
        }
        val netRaw = fields["NET"]?.trim()?.takeIf { it.isNotBlank() }
        val adminNet = netRaw?.let { parseMoneyCentsStrict(it) }
        if (netRaw != null && adminNet == null) return ReverseApply(false, "NP con NET inválido")
        val todayKey = WorkerTimeOffCore.hoyString(System.currentTimeMillis())
        val alreadyPaid = period in EmployeePayroll.paidPayrollPeriods(app, emp)
        // Neto local de esa semana completa (sábado 23:59:59.999).
        // Si ya estaba pagada, se concilia contra el neto guardado
        // al pagar (el recalculado ya no descuenta lo liquidado);
        // sin neto guardado (pagada antes de esta versión) el NP
        // repetido se confirma idempotente sin inventar diferencia.
        val storedPaidNet = if (alreadyPaid) EmployeePayroll.paidPayrollNet(app, emp, period) else null
        val localNet = when {
            storedPaidNet != null -> storedPaidNet
            alreadyPaid -> adminNet
            else -> cfg?.let {
                EmployeePayroll.payrollNet(app, emp, periodMillis + 86399999L)?.netCents
            }
        }
        return when (EmployeePayroll.payrollPaymentDecision(period, todayKey, adminNet, localNet, alreadyPaid)) {
            EmployeePayroll.PayrollPaymentDecision.FUTURE_PERIOD ->
                ReverseApply(false, "NP con periodo futuro: esa semana todavía no termina")
            EmployeePayroll.PayrollPaymentDecision.NO_AMOUNT -> {
                EmployeePayroll.recordPayrollDiscrepancy(app, emp, period, adminNet, localNet)
                ReverseApply(false, "NP sin monto conciliable: no se marcó pagada", defer = true)
            }
            EmployeePayroll.PayrollPaymentDecision.MISMATCH -> {
                EmployeePayroll.recordPayrollDiscrepancy(app, emp, period, adminNet, localNet)
                if (alreadyPaid) {
                    ReverseApply(true, "esa semana ya estaba pagada aquí con otro neto: discrepancia registrada")
                } else {
                    ReverseApply(false, "el NET de SeneAdmin no coincide con el neto local: no se marcó pagada ni se liquidaron préstamos", defer = true)
                }
            }
            EmployeePayroll.PayrollPaymentDecision.ALREADY_PAID -> {
                EmployeePayroll.clearPayrollDiscrepancy(app, emp, period)
                ReverseApply(true, "esa semana ya estaba pagada")
            }
            EmployeePayroll.PayrollPaymentDecision.ACCEPT -> {
                // Primero liquidar préstamos/consumos aprobados de esa
                // semana y después anotar el pago: si algo falla, el
                // NP vuelve a bajar y reintentar deja lo mismo.
                if (!EmployeePayroll.markSettledForWeek(app, emp, period)) {
                    ReverseApply(false, "no se pudieron liquidar los préstamos de la semana", defer = true)
                } else if (EmployeePayroll.markPayrollPaid(app, emp, period)) {
                    if (adminNet != null) EmployeePayroll.recordPaidPayrollNet(app, emp, period, adminNet)
                    EmployeePayroll.clearPayrollDiscrepancy(app, emp, period)
                    ReverseApply(true)
                } else {
                    ReverseApply(false, "no se pudo anotar el pago de nómina", defer = true)
                }
            }
        }
    }

    // ---------- Camino inverso: decisión del patrón sobre un préstamo o un consumo ----------

    /** Decisión del patrón sobre una solicitud, leída de un PR o un CO inverso. */
    data class RequestDecision(val entryId: String, val employeeId: String, val approved: Boolean, val note: String)

    /**
     * Interpreta la decisión del patrón en un evento PR o CO que baja
     * de SeneAdmin (dueño 2026-12-02; consumos desde la decisión del
     * dueño 2026-12-02 11:09 CST, misma regla). Es el MISMO tipo de la
     * solicitud (PR para el préstamo, CO para el consumo), reutilizado
     * para la vuelta (precedente VAC/PER dentro del TR, punto 6: sin
     * tipo nuevo, sin cambio en el servidor): lo que lo distingue de
     * la solicitud es el campo R. Pura. Null si no es una decisión
     * válida: falta D (el id de la solicitud) o R no es S ni N. EMP
     * debe ser el trabajador de la solicitud; M es el motivo que
     * escribió el patrón (opcional, sobre todo al rechazar).
     */
    fun parseDecision(fields: Map<String, String>): RequestDecision? {
        val d = fields["D"]?.trim().orEmpty()
        if (d.isBlank()) return null
        val r = fields["R"]?.trim().orEmpty()
        if (r != "S" && r != "N") return null
        return RequestDecision(d, fields["EMP"]?.trim().orEmpty(), r == "S", fields["M"]?.trim().orEmpty())
    }

    /**
     * Anota en caja la entrega de un préstamo aprobado (movimiento
     * LOAN_DISBURSEMENT, el mismo que se anotaba al autorizar).
     * Devuelve true si quedó anotado, false si no se pudo (entonces
     * quien llama decide qué hacer: reintentar después, nunca darlo
     * por entregado). No toca el estado de la solicitud: eso lo hace
     * quien llama, para no entregar dos veces al reintentarse.
     */
    fun recordLoanDelivery(c: Context, entry: EmployeePayroll.Entry): Boolean {
        return try {
            val app = c.applicationContext
            // A8 (auditoría 2026-12-27): idempotente. Si el movimiento
            // ya quedó anotado (apagado tras anotarlo y antes de marcar
            // entregado), no se anota otra vez: la caja baja una sola vez.
            if (hasLoanDeliveryMove(app, entry)) return true
            val amount = entry.amountCents / 100.0
            val saved = Store.addMove(app, JSONObject()
                .put("type", "LOAN_DISBURSEMENT")
                .put("ts", System.currentTimeMillis())
                .put("time", SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale("es", "MX")).format(Date()))
                .put("amount", amount)
                .put("worker", entry.employee)
                .put("employeeId", entry.employeeId)
                // M14 (auditoría 2026-12-07, M27 residual): el id de la
                // solicitud, para verificar antes de volver a anotar
                // que este préstamo ya se entregó (ver
                // hasLoanDeliveryMove): sin él, una re-aplicación no
                // podía distinguir un movimiento ya anotado de uno nuevo.
                .put("entryId", entry.id)
                .put("text", "PRÉSTAMO ENTREGADO A " + entry.employee + " | " + entry.reason + " | " + Store.money(amount) + " | Autorizado por el patrón | Descuento de nómina"))
            // Verificado: solo se da por anotado si se puede releer.
            saved && hasLoanDeliveryMove(app, entry)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * ¿Ya se anotó en caja la entrega de este préstamo? (M14,
     * auditoría 2026-12-07, M27 residual). Coincidencia exacta por
     * entryId (el que anota [recordLoanDelivery]); para movimientos
     * anotados antes de este cambio (sin entryId), un único
     * LOAN_DISBURSEMENT del mismo trabajador, mismo importe y con
     * fecha igual o posterior a la solicitud. Si hay más de un
     * candidato viejo, no se da nada por hecho y se devuelve false:
     * mejor anotar de más con el resguardo del defer que dejar un
     * préstamo sin entregar por confundirlo con otro igual.
     */
    fun hasLoanDeliveryMove(c: Context, entry: EmployeePayroll.Entry): Boolean {
        return try {
            val app = c.applicationContext
            val moves = Store.moves(app)
            var legacyCandidates = 0
            for (i in 0 until moves.length()) {
                val x = moves.optJSONObject(i) ?: continue
                if (x.optString("type") != "LOAN_DISBURSEMENT") continue
                if (x.optString("entryId").isNotBlank()) {
                    if (x.optString("entryId") == entry.id) return true
                    continue
                }
                if (x.optString("employeeId") == entry.employeeId &&
                    Store.moneyToCents(x.optDouble("amount", 0.0)) == entry.amountCents &&
                    x.optLong("ts", 0L) >= entry.timestamp) {
                    legacyCandidates++
                }
            }
            legacyCandidates == 1
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Aplica la decisión del patrón a un préstamo en espera.
     * La misma lógica vale para un consumo en espera (ver
     * applyConsumptionDecision): lo único distinto es el efectivo,
     * que solo existe en el préstamo.
     *
     * Reglas (iguales para PR y CO, dueño 2026-12-02; consumos desde
     * la decisión del dueño 2026-12-02 11:09 CST):
     * - D debe ser una solicitud que ya existe en VENTAS: una
     *   decisión sobre una solicitud que no está aquí es ERROR (el
     *   servidor no la vuelve a mandar).
     * - EMP, si viene, debe ser el trabajador de esa solicitud.
     * - Solo cambia una solicitud PENDIENTE (ver
     *   EmployeePayroll.updateRequestStatus): volver a aplicar la
     *   misma decisión deja lo mismo (idempotente) y NO vuelve a
     *   sacar dinero; una decisión distinta sobre una solicitud ya
     *   decidida es ERROR.
     * - Una solicitud liquidada ya no cambia.
     * - La decisión es por solicitud, no por trabajador ni por semana.
     *
     * El consumo (CO, dueño 2026-12-02 11:09 CST): el producto YA
     * salió del inventario al pedirlo (PayrollActivities lo descuenta
     * del stock al confirmar; ver NOTAS §10), así que la autorización
     * solo decide si se descuenta de la nómina. Al autorizar (R=S)
     * se marca APROBADO y se registra el descuento en nómina; al
     * rechazar (R=N) queda RECHAZADO y no se descuenta nada. La
     * regla de caja (CAJ) NO aplica al consumo: un consumo es
     * producto, no dinero de caja, así que una decisión CO nunca
     * queda en espera por caja ni se difiere: se aplica siempre.
     * Si se rechaza, el producto VUELVE al inventario (decisión del
     * dueño 2026-12-02 11:22 CST): se devuelve la misma cantidad
     * del mismo producto que salió al pedirlo (ver
     * returnConsumptionStock). Solo se devuelve cuando el consumo
     * pasa de PENDIENTE a RECHAZADO: si la misma decisión baja dos
     * veces, la segunda no devuelve nada (ya no está en espera).
     * Si el producto ya no está en el inventario, no se inventa
     * nada: el rechazo queda guardado igual y no se crea el
     * producto. Un consumo pedido antes de este cambio no guardó
     * el producto, así que tampoco se puede devolver nada.
     *
     * El efectivo (corrección del dueño 2026-12-02 00:48 CST): al
     * pedir el préstamo el dinero NO salió de caja. Sale AHORA, al
     * autorizar (R=S): se marca APROBADO y se anota el mismo
     * movimiento LOAN_DISBURSEMENT de antes, solo que en este
     * momento. Al rechazar (R=N) no sale nada: el préstamo queda
     * RECHAZADO y sin entregar.
     *
     * Caso borde, caja insuficiente al autorizar (decisión del dueño
     * 2026-12-02 00:56 CST, corrige la de las 00:54 CST de aprobado
     * sin entregar): si entre el pedido y la autorización la caja
     * bajó y ya no alcanza para el préstamo, NO se marca APROBADO,
     * NO sale dinero y NO se confirma la decisión: el préstamo sigue
     * PENDIENTE y la decisión vuelve a bajar sola en el próximo pull
     * (ReverseApply.defer: no va en OK ni en ERROR del ACK). Cuando
     * haya caja, la decisión re-entregada se aplica normal (esto ya
     * es idempotente). Sin turno abierto la caja se lee como $0, así
     * que una autorización que llegue sin turno abierto espera igual.
     * La validación de caja al pedir (F-04) sigue igual: solo se
     * movió el momento del desembolso, no el permiso para pedir.
     *
     * Ciclo en el que se descuenta (decisión del dueño 2026-12-02
     * 01:49 CST: "No permite hasta el siguiente ciclo"): si la
     * semana de la solicitud ya se pagó, la autorización no puede
     * caer en esa semana cerrada. La solicitud queda en espera hasta
     * el ciclo siguiente, y cuando llega la autorización se descuenta
     * en la nómina de ESE ciclo, con el tope del 50% de ese ciclo y
     * sin arrastrar nada de la semana cerrada. Por eso al autorizar
     * se mueve la solicitud al ciclo en curso (ver
     * EmployeePayroll.authorizedLoanCycle): su fecha pasa a ser el
     * momento de la autorización y su periodo el ciclo en curso. Si
     * se pidió y se autorizó en la misma semana, no se mueve nada y
     * se queda su fecha de pedido. En MIS SOLICITUDES y en MI
     * NÓMINA la fecha que se ve es la del ciclo en que se
     * descuenta: la del pedido si se autorizó en su semana, la de
     * la autorización si llegó tarde. Sin configuración de nómina
     * no se conoce el día de pago y no se mueve nada (sin nómina
     * no hay descuento que aplicar).
     *
     * El marcador cashDelivered queda solo como dato: un APROBADO
     * con cashDelivered=false ya NO es un flujo diseñado, es solo el
     * resto de que el teléfono se apague justo entre guardar APROBADO
     * y anotar el movimiento (primero se guarda la decisión y luego
     * se anota el movimiento, porque al revés se podría entregar dos
     * veces al reintentarse), o de que el movimiento no se pueda
     * anotar por error. En esos casos el préstamo queda APROBADO sin
     * entregar y así se ve en MIS SOLICITUDES y en MI NÓMINA. Pero
     * no se queda así para siempre: la re-aplicación de la decisión
     * reintenta la entrega (M27) y, si anotarla falla, la decisión
     * queda en espera para que vuelva a bajar (B20).
     */
    fun applyLoanDecision(c: Context, fields: Map<String, String>): ReverseApply =
        applyRequestDecision(c, fields, EmployeePayroll.TYPE_LOAN)

    /**
     * Aplica la decisión del patrón a un consumo en espera
     * (dueño 2026-12-02 11:09 CST, misma regla que el préstamo).
     * La decisión vuelve como evento CO con R=S (autoriza) o R=N
     * (rechaza) y D=<id del consumo>, igual que el PR. Sin tipo
     * nuevo y sin cambio en el servidor (CO ya está en
     * SYNC_EVENT_TYPES). Al autorizar se marca APROBADO y el
     * consumo se descuenta en nómina; al rechazar queda RECHAZADO
     * y no se descuenta nada. Sin caja y sin espera: un consumo es
     * producto, no dinero de caja, así que la decisión CO nunca se
     * difiere. El producto ya salió del inventario al pedirlo: la
     * autorización solo decide el descuento en nómina (ver NOTAS
     * §10) y si se rechaza el producto VUELVE al inventario
     * (decisión del dueño 2026-12-02 11:22 CST, ver
     * returnConsumptionStock).
     */
    fun applyConsumptionDecision(c: Context, fields: Map<String, String>): ReverseApply =
        applyRequestDecision(c, fields, EmployeePayroll.TYPE_CONSUMPTION)

    /**
     * Devuelve al inventario el producto de un consumo rechazado
     * (decisión del dueño 2026-12-02 11:22 CST). Busca el producto
     * por su código en el inventario y le suma exactamente la
     * cantidad que salió al pedir el consumo (la que guardó el
     * registro al pedirlo, ver EmployeePayroll.consumptionReturn:
     * mismo producto, misma cantidad). Devuelve true si el producto
     * volvió, false si no había nada que devolver o el producto ya
     * no está en el inventario: en ese caso no se crea ningún
     * producto ni se toca nada más. El movimiento que se anota es
     * solo un renglón de historial, como el del consumo al pedirlo;
     * no mueve caja ni nómina. Si algo falla al guardar, devuelve
     * false sin romper nada: la decisión ya quedó guardada antes de
     * llamar aquí (ver applyRequestDecision).
     */
    fun returnConsumptionStock(c: Context, entry: EmployeePayroll.Entry): Boolean {
        val ret = EmployeePayroll.consumptionReturn(entry) ?: return false
        val (code, qty) = ret
        return try {
            val app = c.applicationContext
            val products = Store.products(app)
            var found: JSONObject? = null
            for (i in 0 until products.length()) {
                val p = products.optJSONObject(i) ?: continue
                if (p.optString("code") == code) { found = p; break }
            }
            if (found == null) return false
            found.put("stock", found.optInt("stock") + qty)
            Store.saveProducts(app, products)
            try {
                Store.addMove(app, JSONObject()
                    .put("type", "EMPLOYEE_CONSUMPTION_RETURN")
                    .put("ts", System.currentTimeMillis())
                    .put("time", SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale("es", "MX")).format(Date()))
                    .put("amount", entry.amountCents / 100.0)
                    .put("worker", entry.employee)
                    .put("employeeId", entry.employeeId)
                    .put("text", "DEVOLUCIÓN DE CONSUMO RECHAZADO: " + entry.employee + " | " + found.optString("name") + " x$qty | " + EmployeePayroll.money(entry.amountCents) + " | El patrón lo rechazó"))
            } catch (_: Exception) {
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * ¿Cabe esta autorización en el tope del 50% actual de la semana
     * donde se va a descontar? (decisión del dueño 2026-12-27: al
     * autorizar no se entrega efectivo si excede el tope actual; el
     * disponible ya no resta falta/salida otra vez). Si la solicitud
     * se mueve al ciclo en curso manda el disponible de este ciclo;
     * si es de esta semana, lo comprometido total (con su reserva)
     * no puede pasar el 50% de lo devengado; si es de una semana
     * pasada sin pagar, manda el bruto de esa semana contra lo ya
     * aprobado y reservado en ella. Sin configuración no se puede
     * comprobar: no cabe (queda en espera, no se entrega a ciegas).
     */
    private fun authorizationFitsNow(
        app: Context, entry: EmployeePayroll.Entry, now: Long,
        move: Pair<Long, String>?, alreadyApproved: Boolean
    ): Boolean {
        val cfg = EmployeePayroll.config(app, entry.employeeId) ?: return false
        if (move != null) {
            val cap = EmployeePayroll.capacity(app, entry.employeeId, now)
            return entry.amountCents <= cap.availableCents
        }
        val weekStartKey = WorkerTimeOffCore.hoyString(
            EmployeePayroll.payrollWeekStartMillis(now, cfg.payDay))
        val weekEndKey = EmployeePayroll.payrollWeekEndKey(now, cfg.payDay)
        val entryKey = WorkerTimeOffCore.hoyString(entry.timestamp)
        if (entryKey in weekStartKey..weekEndKey) {
            val cap = EmployeePayroll.capacity(app, entry.employeeId, now)
            // Lo comprometido ya incluye esta solicitud (pendiente o
            // aprobada) y las reservas de las demás.
            return cap.committedCents <= cap.limitCents
        }
        val entryWeekEnd = EmployeePayroll.payrollWeekEndMillis(entry.timestamp, cfg.payDay)
        val net = EmployeePayroll.payrollNet(app, entry.employeeId, entryWeekEnd + 86399999L)
            ?: return false
        val approvedRaw = net.loanRawCents + net.consumptionRawCents
        val pendingOther = (net.pendingLoanCents + net.pendingConsumptionCents -
            if (alreadyApproved) 0L else entry.amountCents).coerceAtLeast(0L)
        return if (alreadyApproved) {
            approvedRaw + pendingOther <= net.grossCents / 2
        } else {
            EmployeePayroll.authorizationFitsCap(
                net.grossCents, approvedRaw + pendingOther, entry.amountCents)
        }
    }

    /**
     * Lógica común de la decisión del patrón sobre una solicitud en
     * espera (préstamo o consumo). Solo el préstamo mueve efectivo:
     * en un consumo no hay revisión de caja ni movimiento
     * LOAN_DISBURSEMENT. La decisión se difiere (defer) si la caja
     * no alcanza (préstamo) o si no cabe en el tope actual del 50%
     * de la semana donde se va a descontar (2026-12-27).
     */
    private fun applyRequestDecision(c: Context, fields: Map<String, String>, expectedType: String): ReverseApply {
        val decision = parseDecision(fields)
            ?: return ReverseApply(false, "decisión inválida: falta D o R no es S/N")
        val app = c.applicationContext
        val entry = EmployeePayroll.entries(app).firstOrNull { it.id == decision.entryId }
            ?: return ReverseApply(false, "la solicitud no existe en VENTAS")
        if (entry.type != expectedType) {
            return ReverseApply(false, if (expectedType == EmployeePayroll.TYPE_LOAN) "D no es un préstamo" else "D no es un consumo")
        }
        if (decision.employeeId.isNotBlank() && decision.employeeId != entry.employeeId) {
            return ReverseApply(false, "EMP no coincide con la solicitud")
        }
        if (entry.settled) {
            return ReverseApply(false, "la solicitud ya está liquidada")
        }
        // Ya decidido: la misma decisión deja lo mismo y NO vuelve a
        // sacar dinero; la contraria es ERROR.
        val status = if (decision.approved) EmployeePayroll.STATUS_APPROVED else EmployeePayroll.STATUS_REJECTED
        if (entry.status != EmployeePayroll.STATUS_PENDING) {
            if (entry.status != status) return ReverseApply(false, "la solicitud ya tenía otra decisión")
            // Misma decisión: normalmente no se hace nada (idempotente).
            // Excepción (M27): un préstamo APROBADO sin entregar
            // (cashDelivered=false, resto de un apagado o de un fallo
            // al anotar el movimiento) reintenta la entrega ahora: si
            // la caja alcanza se anota el movimiento y se marca
            // entregado; si no alcanza, queda en espera (defer) para
            // que vuelva a bajar; si no se puede anotar, también
            // queda en espera en vez de darse por bueno.
            if (decision.approved && expectedType == EmployeePayroll.TYPE_LOAN && !entry.cashDelivered) {
                // M14 (auditoría 2026-12-07, M27 residual): antes de
                // volver a anotar, verificar si el movimiento ya quedó
                // anotado (un guardado de cashDelivered=true fallido
                // tras anotar dejaba el préstamo para re-anotarse y la
                // caja restaba el préstamo dos veces). Si ya está
                // anotado, solo falta marcarlo entregado: no se revisa
                // la caja (el dinero ya salió) ni se anota de nuevo.
                val alreadyDelivered = hasLoanDeliveryMove(app, entry)
                // Sin entregar todavía y sin movimiento de caja: si ya
                // no cabe en el tope actual, no sale el efectivo.
                if (!alreadyDelivered &&
                    !authorizationFitsNow(app, entry, System.currentTimeMillis(), null, alreadyApproved = true)) {
                    EmployeePayroll.markDecisionDeferred(app, decision.entryId,
                        "El patrón ya autorizó esta solicitud, pero todavía no cabe en el límite de este periodo. Se aplica en cuanto haya límite disponible.")
                    return ReverseApply(false, "no cabe en el tope actual", defer = true)
                }
                if (!alreadyDelivered) {
                    val cashCents = Store.moneyToCents(Store.cashBalance(app))
                    if (!EmployeePayroll.cashCovers(cashCents, entry.amountCents)) {
                        return ReverseApply(false, "la caja no alcanza para entregar el préstamo", defer = true)
                    }
                    if (!recordLoanDelivery(app, entry)) {
                        return ReverseApply(false, "no se pudo anotar la entrega del préstamo", defer = true)
                    }
                }
                // Si el guardado de cashDelivered=true falla, NO se da
                // por buena la aplicación: queda en espera (defer) y
                // el próximo pull verifica el movimiento ya anotado
                // antes de volver a anotarlo (ver arriba).
                if (!EmployeePayroll.updateRequestStatus(app, decision.entryId, EmployeePayroll.STATUS_APPROVED, decision.note, cashDelivered = true)) {
                    return ReverseApply(false, "no se pudo marcar la entrega del préstamo", defer = true)
                }
            }
            // M18: ya entregado (préstamo con efectivo anotado, o
            // consumo autorizado): confirmar la entrega a SeneAdmin
            // (PR/CO con ENT=1) para que levante el bloqueo de pago.
            // Si no se pudo encolar, la decisión queda en espera y
            // vuelve a bajar: nunca se confirma sin avisar la entrega.
            if (decision.approved &&
                !SeneSync.emitDeliveryConfirmed(app, expectedType, entry.id, entry.employeeId)
            ) {
                return ReverseApply(false, "no se pudo encolar la confirmación de entrega", defer = true)
            }
            return ReverseApply(true)
        }
        if (!decision.approved) {
            // R=N: rechazar no saca nada de caja (préstamo) y no se
            // descuenta nada en nómina. En un consumo, además, el
            // producto VUELVE al inventario (decisión del dueño
            // 2026-12-02 11:22 CST): lo que salió al pedirlo vuelve
            // ahora, con el mismo código y la misma cantidad.
            // Primero se guarda el RECHAZADO y luego se devuelve el
            // producto: si el teléfono se apagara entre los dos, el
            // consumo queda RECHAZADO sin devolver (resto de ese
            // apagado, no un flujo). Al revés sería peor: si se
            // devolviera primero y no se guardara el rechazo, la
            // decisión volvería a bajar y el producto se devolvería
            // dos veces. Solo un PENDIENTE llega aquí (ver arriba:
            // volver a aplicar la misma decisión sale antes y la
            // contraria es ERROR), así que la devolución pasa una
            // sola vez aunque la decisión baje dos veces.
            if (!EmployeePayroll.updateRequestStatus(app, decision.entryId, EmployeePayroll.STATUS_REJECTED, decision.note)) {
                return ReverseApply(false, "no se pudo guardar la decisión")
            }
            if (expectedType == EmployeePayroll.TYPE_CONSUMPTION) {
                // Si el producto ya no está en el inventario (se
                // borró después de pedir el consumo) no se inventa
                // nada: no se crea el producto ni se rompe el resto.
                // El rechazo queda guardado y la decisión se
                // confirma igual; el stock queda como estaba. Lo
                // mismo pasa con un consumo pedido antes de este
                // cambio, que no guardó el producto: no se sabe qué
                // devolver y no se devuelve nada.
                returnConsumptionStock(app, entry)
            }
            return ReverseApply(true)
        }
        // Ciclo en curso (decisión del dueño 2026-12-02 01:49 CST):
        // si la solicitud se pidió en un ciclo anterior y su semana
        // ya se pagó, la autorización se descuenta en ESTE ciclo,
        // con el tope del 50% de este ciclo y sin arrastrar nada de
        // la semana cerrada. La solicitud se mueve al ciclo en curso
        // junto con el cambio de estado, en la misma escritura. Si
        // se pidió en esta misma semana, no se mueve nada.
        val now = System.currentTimeMillis()
        val cfg = EmployeePayroll.config(app, entry.employeeId)
        val move = cfg?.let { EmployeePayroll.authorizedLoanCycle(app, entry.employeeId, entry.timestamp, it.payDay, now) }
        // Nómina 2026-12-27 (decisión 7): ANTES de entregar se revisa
        // el tope ACTUAL de la semana donde se va a descontar (esta,
        // la pasada sin pagar o el ciclo al que se mueve), con el
        // disponible ya sin doble descuento de falta/salida. Si no
        // cabe todavía, la decisión queda en espera y vuelve sola
        // cuando el trabajador haya ganado más; el efectivo no sale
        // contra un tope que no existe.
        if (!authorizationFitsNow(app, entry, now, move, alreadyApproved = false)) {
            EmployeePayroll.markDecisionDeferred(app, decision.entryId,
                "El patrón ya autorizó esta solicitud, pero todavía no cabe en el límite de este periodo. Se aplica en cuanto haya límite disponible.")
            return ReverseApply(false, "no cabe en el tope actual", defer = true)
        }
        // R=S: autorizar. Solo el préstamo revisa la caja: si no
        // alcanza, NO se marca nada y la decisión queda en espera
        // (defer): el préstamo sigue PENDIENTE y vuelve a bajar solo
        // en el próximo pull, cuando haya caja se aplica normal. La
        // caja nunca queda en negativo. El consumo no revisa caja.
        // A8 (auditoría 2026-12-27): primero se anota la salida de
        // caja (idempotente por entryId) y DESPUÉS se marca
        // entregado. Si el teléfono se apaga entre pasos, el
        // reintento ve el movimiento ya anotado y solo marca
        // entregado: nunca queda "entregado" sin que la caja bajara,
        // ni baja dos veces.
        if (expectedType == EmployeePayroll.TYPE_LOAN) {
            if (!hasLoanDeliveryMove(app, entry)) {
                val cashCents = Store.moneyToCents(Store.cashBalance(app))
                if (!EmployeePayroll.cashCovers(cashCents, entry.amountCents)) {
                    EmployeePayroll.markDecisionDeferred(app, decision.entryId, "El patrón ya autorizó este préstamo, pero el dinero aún no se entrega porque la caja no alcanza. Se entrega en cuanto haya efectivo.")
                    return ReverseApply(false, "la caja no alcanza para entregar el préstamo", defer = true)
                }
                if (!recordLoanDelivery(app, entry)) {
                    return ReverseApply(false, "no se pudo anotar la entrega del préstamo", defer = true)
                }
            }
        }
        if (!EmployeePayroll.updateRequestStatus(app, decision.entryId, EmployeePayroll.STATUS_APPROVED, decision.note, cashDelivered = if (expectedType == EmployeePayroll.TYPE_LOAN) true else null, newTimestamp = move?.first, newPeriodKey = move?.second)) {
            // La caja ya bajó (préstamo) pero el estado no se guardó:
            // queda en espera y el reintento no vuelve a anotar la
            // salida (hasLoanDeliveryMove), solo marca el estado.
            return ReverseApply(false, "no se pudo guardar la decisión", defer = expectedType == EmployeePayroll.TYPE_LOAN)
        }
        // M18: el efectivo ya salió (préstamo) / el consumo ya quedó
        // autorizado: confirmar la entrega a SeneAdmin (PR/CO con
        // ENT=1, D=<id>) para que levante el bloqueo de pago de esa
        // semana. Si no se pudo encolar, la decisión queda en espera
        // y al volver a bajar entra por "ya decidido" y reintenta
        // solo la confirmación, sin sacar dinero otra vez.
        if (!SeneSync.emitDeliveryConfirmed(app, expectedType, entry.id, entry.employeeId)) {
            return ReverseApply(false, "no se pudo encolar la confirmación de entrega", defer = true)
        }
        return ReverseApply(true)
    }

    fun workerProfileFields(
        employeeId: String, name: String, phone: String, salaryCents: Long,
        payDay: Int, dailyHours: Int, workDaysOfWeek: Set<Int>, createdAt: Long, role: String,
        version: Long? = null
    ): List<Pair<String, String>> {
        val days = workDaysOfWeek.sorted().joinToString(",") { it.toString() }
        return listOfNotNull(
            "EMP" to employeeId,
            "NOM" to name,
            "TEL" to phone,
            "SUE" to moneyCents(salaryCents),
            "DIA" to payDay.toString(),
            "HOR" to dailyHours.toString(),
            "DLAB" to days,
            "FCH" to createdAt.toString(),
            "PUE" to role,
            // VER: versión del perfil (milisegundos del cambio). Sin
            // servidor nuevo: campo adicional del mismo TR.
            version?.takeIf { it > 0L }?.let { "VER" to it.toString() }
        )
    }
}

/** Cola local de eventos, paquetes [SYNC] y emisores por operación. */
object SeneSync {
    private const val PREFS = "sene_sync_queue"
    private const val KEY_EVENTS = "events"
    private const val KEY_BATCH = "batch"
    private const val KEY_SEQ = "seq"
    private const val KEY_ID_SALT = "id_salt"
    private const val KEY_LAST_PACKAGE_TS = "last_package_ts"
    private const val KEY_LAST_PACKAGE_BATCH = "last_package_batch"
    private const val KEY_LAST_ACK_TS = "last_ack_ts"
    private const val KEY_LAST_ACK_BATCH = "last_ack_batch"
    private const val KEY_PAYROLL_RETRIES = "payroll_notice_retries"
    // M18: ids de solicitud cuya entrega ya se confirmó a SeneAdmin
    // (ENT=1 encolado una vez; SeneAdmin lo aplica idempotente por D).
    private const val KEY_DELIVERY_CONFIRMED = "delivery_confirmed_ids"
    // M16/M17/M22 (auditoría 2026-12-07): eventos que el servidor
    // rechazó para siempre (en error terminal, inválidos o en
    // conflicto): se apartan de la cola para no reenviarlos y sus IDs
    // quedan guardados para mostrarlos en lastSyncText.
    private const val KEY_REJECTED_IDS = "rejected_ids"
    // Nómina 2026-12-27: avisos de asistencia AE/AS que no se
    // pudieron encolar, en orden de llegada, y claves ya encoladas
    // (idempotencia del reintento: mismo trabajador+hora no duplica).
    private const val KEY_ATTENDANCE_RETRIES = "attendance_notice_retries"
    private const val KEY_ATTENDANCE_SENT = "attendance_notice_sent"

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Eventos pendientes (sin confirmar por ACK). */
    fun pending(c: Context): List<String> = try {
        val a = JSONArray(prefs(c).getString(KEY_EVENTS, "[]") ?: "[]")
        List(a.length()) { a.optString(it) }.filter { it.isNotBlank() }
    } catch (_: Exception) {
        emptyList()
    }

    fun pendingCount(c: Context): Int = pending(c).size

    private fun savePending(c: Context, events: List<String>): Boolean {
        val a = JSONArray()
        events.forEach { a.put(it) }
        // M14 (auditoría 2026-12-27): commit y relectura. Un aviso
        // solo se da por encolado si de verdad quedó en la cola.
        if (!prefs(c).edit().putString(KEY_EVENTS, a.toString()).commit()) return false
        return pending(c) == events
    }

    /**
     * Encola un evento ya construido (sin duplicar su ID). Devuelve
     * true si quedó encolado y verificado, o si ya estaba encolado
     * con ese ID (idempotente: reintentar no duplica ni falla).
     */
    @Synchronized
    fun enqueue(c: Context, line: String): Boolean {
        val current = pending(c)
        val added = SeneSyncCore.dedupeAdd(current, line)
        if (added.size == current.size) return SeneSyncCore.eventIdOf(line).isNotBlank()
        return savePending(c, added)
    }

    /** Genera un ID único y construye el evento (con TS), sin encolarlo. */
    @Synchronized
    fun buildEventLine(c: Context, type: String, ts: Long, fields: List<Pair<String, String>>): String {
        val p = prefs(c)
        val seq = p.getLong(KEY_SEQ, 0L) + 1
        // Sal aleatoria fija por teléfono (B21): se genera una sola vez
        // y se suma a la secuencia del ID, para que dos teléfonos con
        // la misma instalación no repitan un ID en el mismo milisegundo.
        var salt = p.getLong(KEY_ID_SALT, -1L)
        val edit = p.edit().putLong(KEY_SEQ, seq)
        if (salt < 0L) {
            salt = kotlin.random.Random.nextLong(0L, 1000L)
            edit.putLong(KEY_ID_SALT, salt)
        }
        edit.commit()
        // CAJ: el saldo de caja viaja en CADA evento (dueño 2026-12-02
        // 00:56 CST), para que SeneAdmin sepa si la caja alcanza antes
        // de autorizar un préstamo. Solo con turno abierto: sin turno
        // la caja se lee como $0 y ese cero ensuciaría el dato en
        // SeneAdmin, así que se omite el campo. No va en el encabezado
        // [SYNC]: el servidor reconstruye el encabezado y un campo ahí
        // se perdería.
        val cash = Store.shift(c)?.let {
            SeneSyncCore.cashField(true, Store.moneyToCents(Store.cashBalance(c)))
        }
        return SeneSyncCore.buildEvent(
            SeneSyncCore.newEventId(ts, seq, salt), type,
            listOf("TS" to ts.toString()) + fields + listOfNotNull(cash)
        )
    }

    /** Construye el evento y lo encola verificado. Línea o null si no quedó encolado. */
    @Synchronized
    fun emit(c: Context, type: String, ts: Long, fields: List<Pair<String, String>>): String? {
        val line = buildEventLine(c, type, ts, fields)
        return if (enqueue(c, line)) line else null
    }

    /** Siguiente número de paquete (persistente, 1, 2, 3...). */
    @Synchronized
    fun nextBatch(c: Context): Long {
        val p = prefs(c)
        val n = p.getLong(KEY_BATCH, 0L) + 1
        p.edit().putLong(KEY_BATCH, n).apply()
        return n
    }

    /**
     * Construye el paquete [SYNC] con los eventos pendientes y lo guarda
     * en SYNC-PENDIENTES/batch-NNNNNN.txt. Devuelve el texto o null si
     * no hay eventos pendientes. Los eventos quedan en cola hasta que
     * llegue un ACK; SyncTransport los envía al servidor con
     * POST /sync/upload y aplica el ACK con POST /sync/status.
     */
    fun buildAndSavePackage(c: Context, installationId: String): String? {
        // Avisos AE/AS que no se pudieron encolar se reintentan en
        // orden (AE antes que su AS) antes de construir el paquete.
        try { flushAttendanceRetries(c) } catch (_: Exception) { }
        // M14: avisos de nómina que no se pudieron encolar al pagar se
        // reintentan antes de construir cada paquete.
        try { flushPayrollNoticeRetries(c) } catch (_: Exception) { }
        // M18: autorizaciones ya entregadas antes de este cambio (o
        // cuya confirmación no se encoló) se confirman ahora, una
        // sola vez por solicitud, para que SeneAdmin no deje la
        // nómina de esa semana bloqueada para siempre.
        try { flushDeliveryConfirmations(c) } catch (_: Exception) { }
        val events = pending(c)
        if (events.isEmpty()) return null
        val batch = nextBatch(c)
        val text = SeneSyncCore.buildPackage(events, batch, installationId) ?: return null
        try {
            val folder = java.io.File(c.getExternalFilesDir(null) ?: c.filesDir, "SYNC-PENDIENTES")
            if (!folder.exists()) folder.mkdirs()
            val file = java.io.File(folder, "batch-" + String.format(Locale.US, "%06d", batch) + ".txt")
            file.writeText(text, Charsets.UTF_8)
            prefs(c).edit().putLong(KEY_LAST_PACKAGE_TS, System.currentTimeMillis())
                .putLong(KEY_LAST_PACKAGE_BATCH, batch).apply()
        } catch (_: Exception) {
            // El paquete no se pudo guardar en archivo, pero el texto se
            // construyó y los eventos siguen pendientes para el próximo ciclo.
        }
        return text
    }

    /** Aplica un ACK: quita los eventos confirmados; los fallidos quedan pendientes. */
    @Synchronized
    fun applyAck(c: Context, ackText: String): SeneSyncCore.Ack {
        val ack = SeneSyncCore.parseAck(ackText)
        if (ack.ok.isEmpty()) return ack
        savePending(c, SeneSyncCore.applyAckToList(pending(c), ack.ok))
        // La hora de última sincronización solo avanza cuando algo se
        // confirmó de verdad (M28): con un ACK vacío, "Último envío"
        // mentiría diciendo que SeneAdmin confirmó algo.
        prefs(c).edit().putLong(KEY_LAST_ACK_TS, System.currentTimeMillis())
            .putString(KEY_LAST_ACK_BATCH, ack.batch).apply()
        return ack
    }

    /** Texto de última sincronización (regla 11 del protocolo). */
    fun lastSyncText(c: Context): String {
        val p = prefs(c)
        val ack = p.getLong(KEY_LAST_ACK_TS, 0L)
        val fmt = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale("es", "MX"))
        val ackText = if (ack > 0) fmt.format(Date(ack)) else "sin confirmación aún"
        val rejected = rejectedIds(c).size
        return "Último envío: " + ackText + " · Pendientes: " + pendingCount(c) +
            if (rejected > 0) " · $rejected evento(s) rechazados por el servidor" else ""
    }

    /** IDs apartados por rechazo del servidor (M16/M17/M22). */
    fun rejectedIds(c: Context): List<String> = try {
        val a = JSONArray(prefs(c).getString(KEY_REJECTED_IDS, "[]") ?: "[]")
        List(a.length()) { a.optString(it) }.filter { it.isNotBlank() }
    } catch (_: Exception) {
        emptyList()
    }

    /**
     * Aparta eventos de la cola local porque el servidor los rechazó
     * para siempre (M16: en error terminal; M17: inválidos; M22: en
     * conflicto con otro contenido). Sin esto se re-subían en cada
     * paquete y "Pendientes" nunca llegaba a 0. Los IDs quedan
     * guardados y se muestran en [lastSyncText]: el rechazo deja de
     * ser silencioso. Devuelve cuántos se apartaron.
     */
    @Synchronized
    fun dropServerRejectedEvents(c: Context, ids: List<String>): Int {
        val drop = ids.filter { it.isNotBlank() }.toSet()
        if (drop.isEmpty()) return 0
        val remaining = pending(c).filter { SeneSyncCore.eventIdOf(it) !in drop }
        val dropped = pending(c).size - remaining.size
        if (dropped > 0) savePending(c, remaining)
        val kept = (rejectedIds(c) + drop).distinct().takeLast(50)
        val a = JSONArray()
        kept.forEach { a.put(it) }
        prefs(c).edit().putString(KEY_REJECTED_IDS, a.toString()).apply()
        return dropped
    }

    // ---------- Emisores por operación ----------

    /**
     * Campos de una venta (A1, auditoría 2026-12-27): D=ticket,
     * P=código:cantidad,... TOT=total, EMP, TUR. La venta libre viaja
     * en P como `SENELIBRE:<renglones>` y cada renglón en LIB1, LIB2...
     * como `nombre~centavos`, para que el detalle llegue a SeneAdmin y
     * el evento nunca salga sin productos. Devuelve null si algún
     * código o cantidad es inválido (B3).
     */
    fun saleFields(ticketId: String, items: List<Pair<String, Int>>, total: Double,
                   employeeId: String, shiftId: String,
                   freeItems: List<Pair<String, Long>> = emptyList(),
                   catalog: List<Triple<String, String, Pair<Double, String>>> = emptyList()
    ): List<Pair<String, String>>? {
        val real = items.filter { it.second > 0 }
        if (real.any { !SeneSyncCore.isValidProductCode(it.first) || !SeneSyncCore.isValidQty(it.second) }) return null
        if (freeItems.any { it.second <= 0L }) return null
        if (real.isEmpty() && freeItems.isEmpty()) return null
        val parts = real.map { it.first + ":" + it.second } +
            (if (freeItems.isNotEmpty()) listOf(SeneSyncCore.FREE_SALE_CODE + ":" + freeItems.size) else emptyList())
        val det = SeneSyncCore.catalogDetailField(catalog)
        return listOf(
            "D" to ticketId, "P" to parts.joinToString(","),
            "TOT" to SeneSyncCore.money(total), "EMP" to employeeId, "TUR" to shiftId
        ) + SeneSyncCore.freeSaleFields(freeItems) +
            (if (det.isNotBlank()) listOf("DET" to det) else emptyList())
    }

    /** Venta: ver [saleFields]. */
    fun emitSale(c: Context, ticketId: String, items: List<Pair<String, Int>>, total: Double, employeeId: String, shiftId: String, ts: Long,
                 freeItems: List<Pair<String, Long>> = emptyList()): String? {
        val fields = saleFields(ticketId, items, total, employeeId, shiftId, freeItems) ?: return null
        return emit(c, SeneSyncCore.T_SALE, ts, fields)
    }

    /** Corrección de venta (F-06): devolución o cambio de producto. Es un
     * evento V con el mismo D del ticket original, cantidades negativas en
     * P y total negativo o cero: devuelve unidades al inventario y corrige
     * el total vendido en SeneAdmin. Devolución: [(código, -1)], total =
     * -precio. Cambio: [(viejo, -1), (nuevo, +1)], total = precioNuevo -
     * precioViejo. No es un tipo nuevo: el servidor solo ve una V. Lleva
     * la marca COR=1 (M30) para distinguirla de una venta normal: sin
     * ella solo el signo la delataba y SeneAdmin tenía que netear por
     * ticket para no contarla como venta. */
    fun emitSaleCorrection(c: Context, ticketId: String, items: List<Pair<String, Int>>, total: Double, employeeId: String, shiftId: String, ts: Long): String? {
        val line = saleCorrectionLine(c, ticketId, items, total, employeeId, shiftId, ts) ?: return null
        return if (enqueue(c, line)) line else null
    }

    /** Línea de corrección de venta sin encolar (diario de venta, M4). */
    fun saleCorrectionLine(c: Context, ticketId: String, items: List<Pair<String, Int>>, total: Double, employeeId: String, shiftId: String, ts: Long): String? {
        val valid = items.filter { it.second != 0 }
        if (valid.isEmpty() || valid.any {
                !SeneSyncCore.isValidProductCode(it.first) || kotlin.math.abs(it.second) > SeneSyncCore.MAX_QTY
            }) return null
        val p = valid.joinToString(",") { it.first + ":" + it.second }
        return buildEventLine(c, SeneSyncCore.T_SALE, ts, listOf(
            "D" to ticketId, "P" to p, "TOT" to SeneSyncCore.money(total),
            "EMP" to employeeId, "TUR" to shiftId, "COR" to "1"))
    }

    /**
     * Entrada de inventario: P=código, Q=cantidad, EMP (quien lo registró).
     * PAG (F-29): pago al proveedor en pesos, solo cuando se pagó algo al
     * recibir la mercancía; sin pago no viaja PAG y SeneAdmin no inventa
     * ninguno. No es un tipo nuevo: el servidor solo ve una IE.
     */
    fun emitInventoryIn(c: Context, code: String, qty: Int, employeeId: String = "", payment: Double = 0.0,
                        name: String = "", price: Double = 0.0, category: String = "",
                        photo: String? = null): String? {
        if (!SeneSyncCore.isValidProductCode(code) || !SeneSyncCore.isValidQty(qty)) return null
        val now = System.currentTimeMillis()
        // A2 (auditoría 2026-12-27): NOM/PRC/CAT opcionales. Si
        // SeneAdmin no conoce el código, da de alta el producto con
        // estos datos antes de sumar Q; si ya existe, no pisa su
        // precio ni su categoría por una entrada.
        return emit(c, SeneSyncCore.T_INVENTORY_IN, now, listOfNotNull(
            "P" to code, "Q" to qty.toString(), "EMP" to employeeId,
            if (payment > 0.0) "PAG" to SeneSyncCore.money(payment) else null,
            if (name.isNotBlank() && price > 0.0) "NOM" to name else null,
            if (name.isNotBlank() && price > 0.0) "PRC" to SeneSyncCore.money(price) else null,
            if (name.isNotBlank() && price > 0.0) "CAT" to category else null,
            // FOTO preparado, apagado hoy (ver PHOTO_SYNC_ENABLED).
            SeneSyncCore.photoFieldIfEnabled(photo)))
    }

    /** Salida de inventario: P=código, Q=cantidad, EMP. */
    fun emitInventoryOut(c: Context, code: String, qty: Int, employeeId: String = ""): String? {
        if (!SeneSyncCore.isValidProductCode(code) || !SeneSyncCore.isValidQty(qty)) return null
        val now = System.currentTimeMillis()
        return emit(c, SeneSyncCore.T_INVENTORY_OUT, now, listOf(
            "P" to code, "Q" to qty.toString(), "EMP" to employeeId))
    }

    /** Stock inicial (primer inventario): fija la existencia en SeneAdmin (no suma). */
    fun emitStockInitial(c: Context, code: String, name: String, price: Double, category: String, stock: Int,
                         photo: String? = null): String? {
        if (!SeneSyncCore.isValidProductCode(code) || name.isBlank() || price <= 0.0 ||
            stock !in 0..SeneSyncCore.MAX_QTY) return null
        val now = System.currentTimeMillis()
        return emit(c, SeneSyncCore.T_STOCK_INITIAL, now, listOfNotNull(
            "P" to code, "NOM" to name, "PRC" to SeneSyncCore.money(price),
            "CAT" to category, "STOCK" to stock.toString(),
            // FOTO preparado, apagado hoy (ver PHOTO_SYNC_ENABLED).
            SeneSyncCore.photoFieldIfEnabled(photo)))
    }

    /** Producto eliminado por el patrón: P=código del producto. SeneAdmin
     * lo quita de su inventario (las ventas ya hechas no se borran). */
    fun emitProductDeleted(c: Context, code: String): String? {
        if (!SeneSyncCore.isValidProductCode(code)) return null
        val now = System.currentTimeMillis()
        return emit(c, SeneSyncCore.T_PRODUCT_DELETED, now, listOf("P" to code))
    }

    /**
     * Cambio en el catálogo (precio y/o categoría actuales). NOM
     * opcional (A2): si SeneAdmin no conoce el código, lo da de alta
     * con nombre, precio y categoría.
     */
    fun emitCatalog(c: Context, code: String, price: Double, category: String, name: String = "",
                    photo: String? = null): String? {
        if (!SeneSyncCore.isValidProductCode(code) || price <= 0.0) return null
        val now = System.currentTimeMillis()
        return emit(c, SeneSyncCore.T_CATALOG, now, listOfNotNull(
            "P" to code, "PRC" to SeneSyncCore.money(price), "CAT" to category,
            if (name.isNotBlank()) "NOM" to name else null,
            // FOTO preparado, apagado hoy (ver PHOTO_SYNC_ENABLED). Solo
            // lo manda quien cambió la foto; precio/categoría no lo
            // reenvían para no cargar cada MC con ~60 KB.
            SeneSyncCore.photoFieldIfEnabled(photo)))
    }

    /** Producto dañado: P=código, Q, M=motivo, D=ticket relacionado, EMP. */
    fun emitDamaged(c: Context, code: String, qty: Int, reason: String, ticketId: String, employeeId: String = ""): String? {
        if (!SeneSyncCore.isValidProductCode(code) || !SeneSyncCore.isValidQty(qty)) return null
        val now = System.currentTimeMillis()
        return emit(c, SeneSyncCore.T_DAMAGED, now, listOf(
            "P" to code, "Q" to qty.toString(), "M" to reason,
            "D" to ticketId, "EMP" to employeeId))
    }

    /** Línea de producto dañado sin encolar (diario de venta, M4). */
    fun damagedLine(c: Context, code: String, qty: Int, reason: String, ticketId: String, employeeId: String = ""): String? {
        if (!SeneSyncCore.isValidProductCode(code) || !SeneSyncCore.isValidQty(qty)) return null
        val now = System.currentTimeMillis()
        return buildEventLine(c, SeneSyncCore.T_DAMAGED, now, listOf(
            "P" to code, "Q" to qty.toString(), "M" to reason,
            "D" to ticketId, "EMP" to employeeId))
    }

    /** Apertura de caja: TUR=turno, INI=efectivo inicial contado.
     * TAR=minutos de retardo al iniciar el turno (solo si llegó tarde:
     * lo que la hora real pasa de la hora de entrada más la tolerancia). */
    fun emitCashOpen(c: Context, shiftId: String, initial: Double, ts: Long, lateMinutes: Int = 0): String? =
        emit(c, SeneSyncCore.T_CASH_OPEN, ts, listOfNotNull(
            "TUR" to shiftId, "INI" to SeneSyncCore.money(initial),
            if (lateMinutes > 0) "TAR" to lateMinutes.toString() else null))

    /** Cierre de caja: TUR=turno, ESP=efectivo esperado, CON=efectivo contado (si se capturó). */
    fun emitCashClose(c: Context, shiftId: String, expected: Double, ts: Long, counted: Double? = null): String? =
        emit(c, SeneSyncCore.T_CASH_CLOSE, ts, listOfNotNull(
            "TUR" to shiftId, "ESP" to SeneSyncCore.money(expected),
            counted?.let { "CON" to SeneSyncCore.money(it) }))

    /**
     * Aviso de asistencia con reintento persistente (nómina
     * 2026-12-27, decisión del dueño 4): AE y AS no se pierden si
     * encolar falla. El aviso se anota en una lista ordenada y se
     * intenta encolar en ese orden: un AS nunca se encola antes que
     * un AE anterior que sigue sin encolar. La clave
     * tipo|trabajador|hora hace el reintento idempotente: si ese
     * aviso ya se encoló, no se duplica. Devuelve la clave si quedó
     * encolado (o ya estaba), null si sigue en la lista de espera.
     */
    @Synchronized
    private fun queueAttendanceNotice(
        c: Context, type: String, employeeId: String, shiftId: String,
        ts: Long, lateMinutes: Int, reason: String
    ): String? {
        val key = type + "|" + employeeId + "|" + ts
        val sent = attendanceSentKeys(c)
        if (key in sent) return key
        val retries = attendanceRetries(c).toMutableList()
        if (retries.none { it.optString("key") == key }) {
            retries.add(JSONObject()
                .put("key", key).put("type", type).put("emp", employeeId)
                .put("shift", shiftId).put("ts", ts)
                .put("late", lateMinutes).put("reason", reason))
            if (!saveAttendanceRetries(c, retries)) {
                // Ni siquiera se pudo anotar el reintento: intentar
                // encolar directo como último recurso.
                val line = emitAttendanceLine(c, type, employeeId, shiftId, ts, lateMinutes, reason)
                if (line != null) markAttendanceSent(c, key)
                return line?.let { key }
            }
        }
        flushAttendanceRetries(c)
        return if (key in attendanceSentKeys(c)) key else null
    }

    private fun emitAttendanceLine(
        c: Context, type: String, employeeId: String, shiftId: String,
        ts: Long, lateMinutes: Int, reason: String
    ): String? = if (type == SeneSyncCore.T_ATTENDANCE_IN) {
        emit(c, type, ts, listOfNotNull(
            "EMP" to employeeId, "H" to SeneSyncCore.hourMinute(ts), "TUR" to shiftId,
            if (lateMinutes > 0) "TAR" to lateMinutes.toString() else null))
    } else {
        emit(c, type, ts, listOf(
            "EMP" to employeeId, "H" to SeneSyncCore.hourMinute(ts),
            "TUR" to shiftId, "MOT" to reason))
    }

    private fun attendanceRetries(c: Context): List<JSONObject> = try {
        val a = JSONArray(prefs(c).getString(KEY_ATTENDANCE_RETRIES, "[]") ?: "[]")
        buildList { for (i in 0 until a.length()) a.optJSONObject(i)?.let { add(it) } }
    } catch (_: Exception) { emptyList() }

    private fun saveAttendanceRetries(c: Context, items: List<JSONObject>): Boolean {
        val a = JSONArray(); items.forEach { a.put(it) }
        return prefs(c).edit().putString(KEY_ATTENDANCE_RETRIES, a.toString()).commit()
    }

    private fun attendanceSentKeys(c: Context): List<String> = try {
        val a = JSONArray(prefs(c).getString(KEY_ATTENDANCE_SENT, "[]") ?: "[]")
        List(a.length()) { a.optString(it) }.filter { it.isNotBlank() }
    } catch (_: Exception) { emptyList() }

    private fun markAttendanceSent(c: Context, key: String) {
        val kept = (attendanceSentKeys(c) + key).distinct().takeLast(500)
        val a = JSONArray(); kept.forEach { a.put(it) }
        prefs(c).edit().putString(KEY_ATTENDANCE_SENT, a.toString()).commit()
    }

    /**
     * Reintenta encolar los avisos AE/AS guardados, EN ORDEN: si uno
     * no se puede encolar, los siguientes esperan (un AS no adelanta
     * a su AE). Se llama al construir cada paquete y al emitir.
     */
    @Synchronized
    fun flushAttendanceRetries(c: Context) {
        var retries = attendanceRetries(c)
        while (retries.isNotEmpty()) {
            val first = retries.first()
            val key = first.optString("key")
            if (key in attendanceSentKeys(c)) {
                retries = retries.drop(1)
                saveAttendanceRetries(c, retries)
                continue
            }
            val line = emitAttendanceLine(
                c, first.optString("type"), first.optString("emp"),
                first.optString("shift"), first.optLong("ts"),
                first.optInt("late"), first.optString("reason"))
            if (line == null) break
            markAttendanceSent(c, key)
            retries = retries.drop(1)
            saveAttendanceRetries(c, retries)
        }
    }

    /** Entrada de asistencia: EMP, H=HH:mm, TUR=turno.
     * TAR=minutos de retardo al iniciar el turno (solo si llegó tarde:
     * lo que la hora real pasa de la hora de entrada más la tolerancia).
     * Con reintento persistente e idempotente (ver queueAttendanceNotice). */
    fun emitAttendanceIn(c: Context, employeeId: String, shiftId: String, ts: Long, lateMinutes: Int = 0): String? =
        queueAttendanceNotice(c, SeneSyncCore.T_ATTENDANCE_IN, employeeId, shiftId, ts, lateMinutes, "")

    /** Salida de asistencia: EMP, H=HH:mm, TUR=turno, MOT=motivo de cierre.
     * Con reintento persistente e idempotente, detrás de su AE. */
    fun emitAttendanceOut(c: Context, employeeId: String, shiftId: String, ts: Long, reason: String = ""): String? =
        queueAttendanceNotice(c, SeneSyncCore.T_ATTENDANCE_OUT, employeeId, shiftId, ts, 0, reason)

    /** Préstamo a trabajador: D=id del registro, EMP, IMP, M=motivo. */
    fun emitLoan(c: Context, entryId: String, employeeId: String, amountCents: Long, reason: String): String? {
        val now = System.currentTimeMillis()
        return emit(c, SeneSyncCore.T_LOAN, now, listOf(
            "D" to entryId, "EMP" to employeeId,
            "IMP" to SeneSyncCore.moneyCents(amountCents), "M" to reason))
    }

    /** Consumo de trabajador: D=id del registro, EMP, P=código, Q, IMP. */
    fun emitConsumption(c: Context, entryId: String, employeeId: String, code: String, qty: Int, amountCents: Long): String? {
        val now = System.currentTimeMillis()
        return emit(c, SeneSyncCore.T_CONSUMPTION, now, listOf(
            "D" to entryId, "EMP" to employeeId, "P" to code,
            "Q" to qty.toString(), "IMP" to SeneSyncCore.moneyCents(amountCents)))
    }

    /**
     * Pago de nómina: EMP, PER=periodo, NET=neto pagado. M14
     * (auditoría 2026-12-27): si el aviso no se puede encolar, queda
     * guardado para reintentar al construir el próximo paquete; nunca
     * se da por avisado sin estar en la cola.
     */
    fun emitPayroll(c: Context, employeeId: String, period: String, netCents: Long): String? {
        val now = System.currentTimeMillis()
        val line = emit(c, SeneSyncCore.T_PAYROLL, now, listOf(
            "EMP" to employeeId, "PER" to period, "NET" to SeneSyncCore.moneyCents(netCents)))
        if (line == null) {
            try {
                val p = prefs(c)
                val arr = JSONArray(p.getString(KEY_PAYROLL_RETRIES, "[]") ?: "[]")
                val key = "$employeeId|$period"
                var exists = false
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    if (o.optString("employeeId") + "|" + o.optString("period") == key) exists = true
                }
                if (!exists) arr.put(JSONObject()
                    .put("employeeId", employeeId).put("period", period).put("netCents", netCents))
                p.edit().putString(KEY_PAYROLL_RETRIES, arr.toString()).commit()
            } catch (_: Exception) { }
        }
        return line
    }

    /** Reintenta encolar los avisos de nómina que quedaron guardados. */
    @Synchronized
    fun flushPayrollNoticeRetries(c: Context) {
        val p = prefs(c)
        val arr = try { JSONArray(p.getString(KEY_PAYROLL_RETRIES, "[]") ?: "[]") } catch (_: Exception) { JSONArray() }
        if (arr.length() == 0) return
        val left = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val line = emit(c, SeneSyncCore.T_PAYROLL, System.currentTimeMillis(), listOf(
                "EMP" to o.optString("employeeId"), "PER" to o.optString("period"),
                "NET" to SeneSyncCore.moneyCents(o.optLong("netCents"))))
            if (line == null) left.put(o)
        }
        p.edit().putString(KEY_PAYROLL_RETRIES, left.toString()).commit()
    }

    /**
     * M18: confirma a SeneAdmin que lo autorizado ya se entregó:
     * [EC] T=PR|CO|EMP=<trabajador>|D=<id solicitud>|ENT=1 (mismo
     * tipo de la solicitud, sin tipo nuevo). Solo tras entregar el
     * efectivo (préstamo) o autorizar el consumo. Se encola una sola
     * vez por solicitud (ids guardados); true si quedó encolado o ya
     * estaba confirmado. SeneAdmin lo aplica idempotente por D.
     */
    @Synchronized
    fun emitDeliveryConfirmed(c: Context, entryType: String, entryId: String, employeeId: String): Boolean {
        if (entryId.isBlank() || employeeId.isBlank()) return false
        val type = when (entryType) {
            EmployeePayroll.TYPE_LOAN -> SeneSyncCore.T_LOAN
            EmployeePayroll.TYPE_CONSUMPTION -> SeneSyncCore.T_CONSUMPTION
            else -> return false
        }
        val confirmed = try {
            val a = JSONArray(prefs(c).getString(KEY_DELIVERY_CONFIRMED, "[]") ?: "[]")
            List(a.length()) { a.optString(it) }.filter { it.isNotBlank() }
        } catch (_: Exception) { emptyList() }
        if (entryId in confirmed) return true
        val line = emit(c, type, System.currentTimeMillis(), listOf(
            "EMP" to employeeId, "D" to entryId, "ENT" to "1")) ?: return false
        val kept = (confirmed + entryId).distinct().takeLast(500)
        val a = JSONArray(); kept.forEach { a.put(it) }
        // Si guardar la marca falla, el evento ya quedó encolado: un
        // reintento emitiría otro ENT=1 y SeneAdmin lo aplica igual
        // (idempotente por D), así que no se reporta fallo.
        prefs(c).edit().putString(KEY_DELIVERY_CONFIRMED, a.toString()).commit()
        return line.isNotBlank()
    }

    /**
     * M18: confirma la entrega de autorizaciones ya entregadas que
     * aún no se confirmaron (de antes de este cambio, su decisión ya
     * se confirmó y no volverá a bajar). Préstamo: APROBADO con el
     * efectivo ya entregado. Consumo: APROBADO. Una vez por solicitud.
     */
    @Synchronized
    fun flushDeliveryConfirmations(c: Context) {
        for (entry in EmployeePayroll.entries(c)) {
            if (entry.status != EmployeePayroll.STATUS_APPROVED) continue
            if (entry.type == EmployeePayroll.TYPE_LOAN && !entry.cashDelivered) continue
            if (entry.type != EmployeePayroll.TYPE_LOAN &&
                entry.type != EmployeePayroll.TYPE_CONSUMPTION) continue
            emitDeliveryConfirmed(c, entry.type, entry.id, entry.employeeId)
        }
    }

    /**
     * Perfil de trabajador (registro o edición): EMP, NOM, TEL, SUE, DIA,
     * HOR, DLAB, FCH, PUE. El PIN nunca viaja. SeneAdmin crea el perfil
     * si no existe o lo actualiza si ya existe (mismo EMP).
     */
    fun emitWorkerProfile(c: Context, profile: WorkerProfiles.Profile, cfg: EmployeePayroll.Config): String? {
        val now = System.currentTimeMillis()
        // FCH es la fecha de creación del perfil (no la de la nómina):
        // la fecha guardada en el perfil, o la evidencia más antigua.
        // Si no se conoce ninguna, hoy (como antes): nunca se manda 0,
        // que SeneAdmin leería como 1970 y contaría todo como falta.
        val created = EmployeePayroll.effectiveCreatedAt(c, cfg)
            ?: cfg.createdAt.takeIf { it > 0L } ?: now
        val baseFields = SeneSyncCore.workerProfileFields(
            profile.id, profile.name, profile.phone, cfg.weeklySalaryCents, cfg.payDay,
            cfg.dailyHours, cfg.workDaysOfWeek, created, profile.role)
        // VER es la versión de LOS DATOS, no de la emisión: reemitir
        // el mismo perfil al iniciar turno lleva la misma versión y
        // no pisa una edición más nueva de SeneAdmin. Solo sube
        // cuando los datos cambiaron en este teléfono (huella nueva)
        // o la primera vez que se emite.
        val fingerprint = SeneSyncCore.profileFingerprint(baseFields)
        val stored = EmployeePayroll.profileVersion(c, profile.id)
        val version = when {
            stored == null -> now
            stored.second == fingerprint -> stored.first
            else -> maxOf(now, stored.first + 1)
        }
        EmployeePayroll.storeProfileVersion(c, profile.id, version, fingerprint)
        return emit(c, SeneSyncCore.T_WORKER_PROFILE, now, SeneSyncCore.workerProfileFields(
            profile.id, profile.name, profile.phone, cfg.weeklySalaryCents, cfg.payDay,
            cfg.dailyHours, cfg.workDaysOfWeek, created, profile.role, version))
    }
}
