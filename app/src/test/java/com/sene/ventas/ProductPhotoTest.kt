package com.sene.ventas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// Foto de producto (2026-12-27): solo lógica pura (tamaños, validación
// base64 y campo FOTO preparado). Sin teléfono, sin red, sin servidor.
// El envío FOTO hoy está apagado (SeneSyncCore.PHOTO_SYNC_ENABLED): estas
// pruebas fijan que, cuando se active, una foto válida viaje completa,
// una inválida o enorme no viaje y nada se recorte a la mitad.
class ProductPhotoTest {

    // JPEG mínimo de mentira: solo importa el arranque /9j/ y el alfabeto.
    private fun fakeJpegBase64(chars: Int): String {
        val body = "/9j/" + "A".repeat(chars - 4)
        return body
    }

    @Test
    fun validPhotoBase64() {
        assertTrue(ProductPhotoCore.isValidPhotoBase64(fakeJpegBase64(4000)))
        assertTrue(ProductPhotoCore.isValidPhotoBase64("/9j/abcdefghijk="))
        assertTrue(ProductPhotoCore.isValidPhotoBase64("/9j/abcdefghij=="))
    }

    @Test
    fun invalidPhotoBase64() {
        assertFalse(ProductPhotoCore.isValidPhotoBase64(""))
        assertFalse(ProductPhotoCore.isValidPhotoBase64("no-es-jpeg"))
        // PNG en base64 no es la foto JPEG que guarda la app.
        assertFalse(ProductPhotoCore.isValidPhotoBase64("iVBORw0KGgoAAAANSUhEUg=="))
        // Separador del protocolo y espacios: nunca dentro de FOTO.
        assertFalse(ProductPhotoCore.isValidPhotoBase64("/9j/abc|def="))
        assertFalse(ProductPhotoCore.isValidPhotoBase64("/9j/abc def="))
        assertFalse(ProductPhotoCore.isValidPhotoBase64("/9j/abc\ndef="))
        // Largo no múltiplo de 4 y relleno en medio.
        assertFalse(ProductPhotoCore.isValidPhotoBase64("/9j/abc"))
        assertFalse(ProductPhotoCore.isValidPhotoBase64("/9j/ab=c"))
    }

    @Test
    fun photoTooLargeIsRejected() {
        val tooLarge = fakeJpegBase64(ProductPhotoCore.MAX_BASE64_CHARS + 4)
        assertFalse(ProductPhotoCore.isValidPhotoBase64(tooLarge))
        assertNull(SeneSyncCore.photoField(tooLarge))
        val atLimit = fakeJpegBase64(ProductPhotoCore.MAX_BASE64_CHARS)
        assertTrue(ProductPhotoCore.isValidPhotoBase64(atLimit))
        assertTrue(ProductPhotoCore.decodedSize(atLimit) <= ProductPhotoCore.MAX_JPEG_BYTES)
    }

    @Test
    fun photoFieldSemantics() {
        // Sin cambio de foto: no viaja campo.
        assertNull(SeneSyncCore.photoField(null))
        // Foto quitada: FOTO=- (como VAC=- en el TR).
        assertEquals("FOTO" to "-", SeneSyncCore.photoField(""))
        // Foto nueva válida: FOTO=<base64 completo>.
        val photo = fakeJpegBase64(4000)
        assertEquals("FOTO" to photo, SeneSyncCore.photoField(photo))
        // Inválida: no viaja, el resto del evento no se toca.
        assertNull(SeneSyncCore.photoField("basura"))
    }

    @Test
    fun photoSyncIsOffToday() {
        // El servidor rechaza campos de más de 500 caracteres: mandar
        // FOTO hoy invalidaría el MC/SI/IE completo. Debe seguir apagado
        // hasta que servidor y SeneAdmin acepten el campo.
        assertFalse(SeneSyncCore.PHOTO_SYNC_ENABLED)
        assertNull(SeneSyncCore.photoFieldIfEnabled(fakeJpegBase64(4000)))
        assertNull(SeneSyncCore.photoFieldIfEnabled(""))
    }

    @Test
    fun buildEventNeverTruncatesPhoto() {
        val photo = fakeJpegBase64(4000)
        val line = SeneSyncCore.buildEvent(
            "E1-001", "MC",
            listOf(
                "TS" to "1000", "P" to "750123", "PRC" to "25.00",
                "CAT" to "Bebidas", "FOTO" to photo
            )
        )
        assertTrue(line.endsWith("|FOTO=" + photo))
        assertTrue(line.contains("|P=750123|PRC=25.00|CAT=Bebidas|"))
    }

    @Test
    fun buildEventOmitsInvalidPhotoButKeepsEvent() {
        val line = SeneSyncCore.buildEvent(
            "E1-001", "MC",
            listOf(
                "TS" to "1000", "P" to "750123", "PRC" to "25.00",
                "CAT" to "Bebidas", "FOTO" to "esto no es una foto valida"
            )
        )
        assertEquals("[EC] ID=E1-001|T=MC|TS=1000|P=750123|PRC=25.00|CAT=Bebidas", line)
    }

    @Test
    fun buildEventPhotoRemoved() {
        val line = SeneSyncCore.buildEvent(
            "E1-001", "MC",
            listOf("TS" to "1000", "P" to "750123", "PRC" to "25.00", "CAT" to "Bebidas", "FOTO" to "-")
        )
        assertTrue(line.endsWith("|FOTO=-"))
    }

    @Test
    fun scaledSizeKeepsProportionAndNeverGrows() {
        assertEquals(512 to 384, ProductPhotoCore.scaledSize(4000, 3000))
        assertEquals(384 to 512, ProductPhotoCore.scaledSize(3000, 4000))
        assertEquals(512 to 512, ProductPhotoCore.scaledSize(512, 512))
        assertEquals(200 to 100, ProductPhotoCore.scaledSize(200, 100))
        assertEquals(0 to 0, ProductPhotoCore.scaledSize(0, 100))
    }

    @Test
    fun sampleSizeIsPowerOfTwoNearTarget() {
        assertEquals(1, ProductPhotoCore.sampleSize(512, 384, 512))
        assertEquals(4, ProductPhotoCore.sampleSize(4000, 3000, 512))
        assertEquals(8, ProductPhotoCore.sampleSize(4000, 3000, 256))
        assertEquals(1, ProductPhotoCore.sampleSize(0, 0, 512))
    }

    @Test
    fun fileNameForCodeIsStableAndSafe() {
        val a = ProductPhotoCore.fileNameForCode("750123")
        assertEquals(a, ProductPhotoCore.fileNameForCode("750123"))
        assertTrue(ProductPhotoCore.isPhotoFileName(a))
        // Códigos con caracteres que no sirven como archivo igual dan
        // un nombre seguro, sin rutas.
        val weird = ProductPhotoCore.fileNameForCode("../coca/600")
        assertTrue(ProductPhotoCore.isPhotoFileName(weird))
        assertFalse(weird.contains("/"))
        assertFalse(ProductPhotoCore.isPhotoFileName("../etc/passwd"))
        assertFalse(ProductPhotoCore.isPhotoFileName("foto.jpg"))
    }
}
