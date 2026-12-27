package com.sene.ventas

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Base64
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Foto de producto (2026-12-27, solo VENTAS local por ahora).
 *
 * Dónde vive la foto y por qué: NO va como base64 dentro del JSON del
 * producto. Los productos viven en SharedPreferences y se reescriben
 * completos en cada venta (Store.saveProducts) y además se duplican en
 * "master_products"; meter ~40 KB por producto ahí haría cada cobro más
 * pesado. Peor: al abrir turno el inventario se reemplaza desde el TXT
 * maestro (que no lleva fotos), así que una foto guardada solo en el JSON
 * se perdería en cada turno.
 *
 * En su lugar la foto es un JPEG pequeño en un archivo interno del
 * teléfono (filesDir/product_photos/<sha256(código)>.jpg) y el producto
 * guarda solo la referencia en su campo "photo" (el nombre del archivo).
 * Como el archivo se busca también por código, la foto sobrevive aunque
 * el TXT reemplace el JSON sin la referencia. Sin foto, el producto queda
 * exactamente como hoy (sin campo "photo").
 *
 * Si en el futuro SeneAdmin manda una foto, el campo "photo" también
 * acepta el JPEG en base64 directo (ver [ProductPhoto.bitmapFor]).
 */
object ProductPhotoCore {
    /** Lado mayor de la foto guardada, en píxeles. */
    const val MAX_SIDE = 512

    /** Tope del JPEG ya comprimido. En base64 son ~60 000 caracteres. */
    const val MAX_JPEG_BYTES = 45_000

    /** Tope del base64 que algún día viajaría en el campo FOTO. */
    const val MAX_BASE64_CHARS = 60_000

    /**
     * Base64 válido para foto: JPEG (empieza con /9j/), alfabeto base64
     * estándar sin espacios ni separadores del protocolo (| = solo como
     * relleno final), largo múltiplo de 4 y dentro del tope. Pura.
     */
    fun isValidPhotoBase64(value: String): Boolean {
        if (value.length < 16 || value.length > MAX_BASE64_CHARS) return false
        if (value.length % 4 != 0) return false
        if (!value.startsWith("/9j/")) return false
        val padding = when {
            value.endsWith("==") -> 2
            value.endsWith("=") -> 1
            else -> 0
        }
        val body = value.dropLast(padding)
        return body.all {
            it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '+' || it == '/'
        }
    }

    /** Bytes que ocuparía el base64 ya decodificado (estimado exacto). Pura. */
    fun decodedSize(value: String): Int {
        if (value.isEmpty()) return 0
        val padding = when {
            value.endsWith("==") -> 2
            value.endsWith("=") -> 1
            else -> 0
        }
        return value.length / 4 * 3 - padding
    }

    /** Tamaño destino conservando proporción, sin agrandar. Pura. */
    fun scaledSize(width: Int, height: Int, maxSide: Int = MAX_SIDE): Pair<Int, Int> {
        if (width <= 0 || height <= 0 || maxSide <= 0) return 0 to 0
        val longest = max(width, height)
        if (longest <= maxSide) return width to height
        val factor = maxSide.toDouble() / longest
        return max(1, (width * factor).roundToInt()) to
            max(1, (height * factor).roundToInt())
    }

    /** inSampleSize (potencia de 2) para decodificar cerca del destino. Pura. */
    fun sampleSize(width: Int, height: Int, maxSide: Int): Int {
        if (width <= 0 || height <= 0 || maxSide <= 0) return 1
        var sample = 1
        while (max(width, height) / (sample * 2) >= maxSide) sample *= 2
        return sample
    }

    /**
     * Nombre del archivo de la foto de un código: SHA-256 del código.
     * El código puede traer caracteres que no sirven como nombre de
     * archivo; la huella siempre es segura y estable. Pura.
     */
    fun fileNameForCode(code: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(code.trim().toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) } + ".jpg"
    }

    /** Una referencia guardada solo vale si es un nombre de esos. Pura. */
    fun isPhotoFileName(value: String): Boolean =
        value.length == 68 && value.endsWith(".jpg") &&
            value.dropLast(4).all { it in '0'..'9' || it in 'a'..'f' }
}

object ProductPhoto {
    private const val FOLDER = "product_photos"

    // Caché de miniaturas: la cuadrícula de venta se redibuja en cada
    // tecla de búsqueda y al agregar al ticket; decodificar el JPEG cada
    // vez se sentiría en teléfonos débiles. ~12 MB máximo.
    private val cache = object : LruCache<String, Bitmap>(12 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            max(1, value.byteCount / 1024)
    }

    fun fileForCode(context: Context, code: String): File =
        File(File(context.filesDir, FOLDER), ProductPhotoCore.fileNameForCode(code))

    private fun fileForItem(context: Context, item: JSONObject): File? {
        val ref = item.optString("photo")
        if (ProductPhotoCore.isPhotoFileName(ref)) {
            val byRef = File(File(context.filesDir, FOLDER), ref)
            if (byRef.isFile) return byRef
        }
        // Respaldo por código: el TXT de inventario no lleva la referencia
        // y al abrir turno reemplaza el JSON; el archivo sigue aquí.
        val code = item.optString("code")
        if (code.isBlank()) return null
        val byCode = fileForCode(context, code)
        return if (byCode.isFile) byCode else null
    }

    fun hasPhoto(context: Context, item: JSONObject?): Boolean {
        if (item == null) return false
        if (ProductPhotoCore.isValidPhotoBase64(item.optString("photo"))) return true
        return fileForItem(context, item) != null
    }

    /** Base64 listo para el campo FOTO, o null si no hay foto segura. */
    fun base64ForSync(context: Context, item: JSONObject): String? {
        val direct = item.optString("photo")
        if (ProductPhotoCore.isValidPhotoBase64(direct)) return direct
        val file = fileForItem(context, item) ?: return null
        return try {
            if (file.length() <= 0L || file.length() > ProductPhotoCore.MAX_JPEG_BYTES) {
                null
            } else {
                Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
                    .takeIf { ProductPhotoCore.isValidPhotoBase64(it) }
            }
        } catch (_: Exception) {
            null
        }
    }

    fun deleteForCode(context: Context, code: String) {
        try {
            val file = fileForCode(context, code)
            if (file.isFile) file.delete()
        } catch (_: Exception) {
        }
    }

    /** Miniatura lista para mostrar, o null si el producto no tiene foto. */
    fun bitmapFor(context: Context, item: JSONObject, maxSide: Int = 512): Bitmap? {
        val direct = item.optString("photo")
        if (ProductPhotoCore.isValidPhotoBase64(direct)) {
            val key = "b64|" + direct.length + "|" + direct.hashCode() + "|" + maxSide
            cache.get(key)?.let { return it }
            val bitmap = try {
                decodeSampled(Base64.decode(direct, Base64.NO_WRAP), maxSide)
            } catch (_: Exception) {
                null
            }
            if (bitmap != null) cache.put(key, bitmap)
            return bitmap
        }
        val file = fileForItem(context, item) ?: return null
        val key = file.absolutePath + "|" + file.lastModified() + "|" +
            file.length() + "|" + maxSide
        cache.get(key)?.let { return it }
        val bitmap = decodeSampledFile(file, maxSide)
        if (bitmap != null) cache.put(key, bitmap)
        return bitmap
    }

    fun bitmapFromBase64(photo: String, maxSide: Int = 512): Bitmap? {
        if (!ProductPhotoCore.isValidPhotoBase64(photo)) return null
        return try {
            decodeSampled(Base64.decode(photo, Base64.NO_WRAP), maxSide)
        } catch (_: Exception) {
            null
        }
    }

    /** ImageView con la foto del producto, o null si no tiene foto. */
    fun imageView(
        activity: Activity,
        item: JSONObject,
        heightDp: Int,
        maxSide: Int = 512
    ): ImageView? {
        val bitmap = bitmapFor(activity, item, maxSide) ?: return null
        return ImageView(activity).apply {
            setImageBitmap(bitmap)
            scaleType = ImageView.ScaleType.CENTER_CROP
            adjustViewBounds = false
            contentDescription = "Foto de " + item.optString("name", "producto")
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (heightDp * resources.displayMetrics.density).toInt()
            )
        }
    }

    private fun decodeSampled(bytes: ByteArray, maxSide: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = ProductPhotoCore.sampleSize(bounds.outWidth, bounds.outHeight, maxSide)
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    private fun decodeSampledFile(file: File, maxSide: Int): Bitmap? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            null
        } else {
            val opts = BitmapFactory.Options().apply {
                inSampleSize = ProductPhotoCore.sampleSize(
                    bounds.outWidth, bounds.outHeight, maxSide
                )
            }
            BitmapFactory.decodeFile(file.absolutePath, opts)
        }
    } catch (_: Exception) {
        null
    }

    /**
     * Lee una imagen elegida (galería o cámara), la gira según su EXIF,
     * la reduce a máximo 512 px y la deja en JPEG calidad ~70 (bajando
     * calidad/tamaño solo si pasa del tope). Devuelve el base64 o null.
     * Se llama fuera del hilo principal.
     */
    fun compressUri(context: Context, uri: Uri): String? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        try {
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, bounds)
            } ?: return null
        } catch (_: Exception) {
            return null
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = ProductPhotoCore.sampleSize(
                bounds.outWidth, bounds.outHeight, ProductPhotoCore.MAX_SIDE * 2
            )
        }
        val decoded = try {
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, opts)
            }
        } catch (_: Exception) {
            null
        } ?: return null
        val rotated = rotateByExif(decoded, exifDegrees(context, uri))
        return compressBitmap(rotated)
    }

    fun compressFile(file: File): String? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = ProductPhotoCore.sampleSize(
                bounds.outWidth, bounds.outHeight, ProductPhotoCore.MAX_SIDE * 2
            )
        }
        val decoded = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
        val degrees = try {
            exifDegrees(ExifInterface(file.absolutePath))
        } catch (_: Exception) {
            0
        }
        return compressBitmap(rotateByExif(decoded, degrees))
    }

    private fun exifDegrees(context: Context, uri: Uri): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return 0
        return try {
            context.contentResolver.openInputStream(uri)?.use {
                exifDegrees(ExifInterface(it))
            } ?: 0
        } catch (_: Exception) {
            0
        }
    }

    private fun exifDegrees(exif: ExifInterface): Int =
        when (exif.getAttributeInt(
            ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
        )) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90
            ExifInterface.ORIENTATION_ROTATE_180 -> 180
            ExifInterface.ORIENTATION_ROTATE_270 -> 270
            else -> 0
        }

    private fun rotateByExif(bitmap: Bitmap, degrees: Int): Bitmap {
        if (degrees == 0) return bitmap
        return try {
            val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
            val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
            if (rotated !== bitmap) bitmap.recycle()
            rotated
        } catch (_: Exception) {
            bitmap
        }
    }

    private fun compressBitmap(source: Bitmap): String? {
        try {
            // 512 px calidad 70 primero; solo si el JPEG pasa del tope se
            // baja calidad y, en último caso, el tamaño. Así la foto que
            // algún día viaje en FOTO nunca pasa de ~60 KB en base64.
            val attempts = listOf(
                ProductPhotoCore.MAX_SIDE to 70,
                ProductPhotoCore.MAX_SIDE to 55,
                384 to 60,
                384 to 45,
                256 to 55,
                256 to 40
            )
            for ((maxSide, quality) in attempts) {
                val (w, h) = ProductPhotoCore.scaledSize(source.width, source.height, maxSide)
                if (w <= 0 || h <= 0) return null
                val scaled = if (w == source.width && h == source.height) {
                    source
                } else {
                    Bitmap.createScaledBitmap(source, w, h, true)
                }
                try {
                    val out = ByteArrayOutputStream()
                    if (!scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)) continue
                    val bytes = out.toByteArray()
                    if (bytes.size <= ProductPhotoCore.MAX_JPEG_BYTES) {
                        return Base64.encodeToString(bytes, Base64.NO_WRAP)
                            .takeIf { ProductPhotoCore.isValidPhotoBase64(it) }
                    }
                } finally {
                    if (scaled !== source) scaled.recycle()
                }
            }
            return null
        } catch (_: Exception) {
            return null
        } finally {
            source.recycle()
        }
    }

    /** Guarda el JPEG (base64) como archivo del producto. */
    fun saveBase64(context: Context, code: String, photo: String): Boolean {
        if (!ProductPhotoCore.isValidPhotoBase64(photo)) return false
        return try {
            val file = fileForCode(context, code)
            val folder = file.parentFile ?: return false
            if (!folder.exists() && !folder.mkdirs()) return false
            val bytes = Base64.decode(photo, Base64.NO_WRAP)
            if (bytes.isEmpty() || bytes.size > ProductPhotoCore.MAX_JPEG_BYTES) return false
            // Escritura a temporal + renombre: si el teléfono muere a mitad,
            // no queda un JPEG cortado como foto del producto.
            val temp = File(folder, file.name + ".tmp")
            temp.writeBytes(bytes)
            if (file.exists()) file.delete()
            val ok = temp.renameTo(file)
            if (!ok) temp.delete()
            ok && file.isFile && file.length() == bytes.size.toLong()
        } catch (_: Exception) {
            false
        }
    }
}

/**
 * Selector de foto para una pantalla: galería o cámara.
 *
 * La galería usa ACTION_GET_CONTENT (igual que el QR en
 * QrConnectActivity) y la cámara ACTION_IMAGE_CAPTURE con FileProvider
 * sobre cache/compartidos (ya declarado en file_paths.xml): ninguno de
 * los dos pide permiso nuevo; el permiso CAMERA del manifiesto es del
 * escáner y aquí la foto la toma la app de cámara del teléfono.
 */
class ProductPhotoPicker(private val activity: Activity) {
    private var pending: ((String) -> Unit)? = null
    private var cameraFile: File? = null

    fun choose(onPicked: (String) -> Unit) {
        AlertDialog.Builder(activity)
            .setTitle("Foto del producto")
            .setItems(arrayOf("Elegir de la galería", "Tomar foto con la cámara")) { _, which ->
                pending = onPicked
                if (which == 0) openGallery() else openCamera()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun openGallery() {
        try {
            val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                type = "image/*"
                addCategory(Intent.CATEGORY_OPENABLE)
            }
            activity.startActivityForResult(intent, GALLERY_REQUEST)
        } catch (_: Exception) {
            pending = null
            toast("No se pudo abrir la galería.")
        }
    }

    private fun openCamera() {
        try {
            val folder = File(activity.cacheDir, "compartidos")
            if (!folder.exists()) folder.mkdirs()
            val file = File(folder, "foto-producto-temp.jpg")
            cameraFile = file
            val uri = FileProvider.getUriForFile(
                activity, activity.packageName + ".fileprovider", file
            )
            val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
                putExtra(MediaStore.EXTRA_OUTPUT, uri)
                addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            activity.startActivityForResult(intent, CAMERA_REQUEST)
        } catch (_: Exception) {
            pending = null
            cameraFile = null
            toast("No se pudo abrir la cámara. Elige la foto de la galería.")
        }
    }

    /** True si el resultado era de este selector (aunque se cancelara). */
    fun handleResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != GALLERY_REQUEST && requestCode != CAMERA_REQUEST) return false
        val callback = pending
        pending = null
        if (resultCode != Activity.RESULT_OK || callback == null) {
            cameraFile = null
            return true
        }
        val uri = if (requestCode == GALLERY_REQUEST) data?.data else null
        val file = if (requestCode == CAMERA_REQUEST) cameraFile else null
        cameraFile = null
        if (uri == null && file == null) {
            toast("No se eligió ninguna foto.")
            return true
        }
        Thread {
            val photo = try {
                if (uri != null) ProductPhoto.compressUri(activity, uri)
                else ProductPhoto.compressFile(file!!)
            } catch (_: Exception) {
                null
            }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                if (photo == null) {
                    toast("No se pudo leer esa foto. Prueba con otra imagen.")
                } else {
                    callback(photo)
                }
            }
        }.start()
        return true
    }

    private fun toast(message: String) =
        Toast.makeText(activity, message, Toast.LENGTH_LONG).show()

    companion object {
        // Libres junto a los demás de App.kt (7412-7421 ya están usados).
        const val GALLERY_REQUEST = 7422
        const val CAMERA_REQUEST = 7423
    }
}

/**
 * Bloque "Foto del producto" para los formularios de agregar/editar:
 * vista previa, elegir/cambiar y quitar. No guarda nada por sí solo;
 * la pantalla llama [applyTo] al guardar el producto.
 */
class ProductPhotoEditor(
    activity: Activity,
    private val picker: ProductPhotoPicker,
    initialItem: JSONObject? = null
) : LinearLayout(activity) {

    private val preview = ImageView(activity)
    private val chooseButton = Button(activity)
    private val removeButton = Button(activity)
    private var initialItem: JSONObject? = initialItem
    private var pendingPhoto: String? = null
    private var removed = false

    /** True si el usuario eligió otra foto o quitó la que había. */
    var changed: Boolean = false
        private set

    init {
        orientation = VERTICAL
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        addView(TextView(activity).apply {
            text = "Foto del producto (opcional)"
            textSize = 14f
            setTextColor(0xFF1C2B23.toInt())
            setPadding(dp(4), dp(10), dp(4), dp(6))
        })
        preview.scaleType = ImageView.ScaleType.CENTER_CROP
        preview.adjustViewBounds = false
        preview.contentDescription = "Vista previa de la foto del producto"
        addView(preview, LayoutParams(LayoutParams.MATCH_PARENT, dp(170)).apply {
            bottomMargin = dp(8)
        })
        val row = LinearLayout(activity).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        chooseButton.apply {
            textSize = 14f
            isAllCaps = false
            minHeight = dp(50)
            setOnClickListener {
                picker.choose { photo ->
                    pendingPhoto = photo
                    removed = false
                    changed = true
                    refresh()
                }
            }
        }
        removeButton.apply {
            text = "QUITAR FOTO"
            textSize = 14f
            isAllCaps = false
            minHeight = dp(50)
            setOnClickListener {
                pendingPhoto = null
                removed = true
                changed = true
                refresh()
            }
        }
        row.addView(chooseButton, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(8)
        })
        row.addView(removeButton, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        addView(row)
        refresh()
    }

    /** Muestra la foto actual de un producto ya guardado (al buscarlo). */
    fun setExisting(item: JSONObject?) {
        initialItem = item
        pendingPhoto = null
        removed = false
        changed = false
        refresh()
    }

    fun reset() = setExisting(null)

    /**
     * Valor para el campo FOTO preparado: base64 si se eligió foto nueva,
     * "" si se quitó (viajaría como FOTO=-) y null si no cambió nada.
     */
    fun syncPhotoValue(): String? = when {
        removed -> ""
        pendingPhoto != null -> pendingPhoto
        else -> null
    }

    /**
     * Aplica la foto al producto que se va a guardar (su código ya debe
     * estar puesto). False solo si no se pudo guardar el archivo; en ese
     * caso la pantalla no debe guardar el producto a medias.
     */
    fun applyTo(context: Context, product: JSONObject): Boolean {
        val code = product.optString("code")
        if (code.isBlank()) return false
        val pending = pendingPhoto
        return when {
            removed -> {
                ProductPhoto.deleteForCode(context, code)
                product.remove("photo")
                true
            }
            pending != null -> {
                if (!ProductPhoto.saveBase64(context, code, pending)) {
                    false
                } else {
                    product.put("photo", ProductPhotoCore.fileNameForCode(code))
                    true
                }
            }
            else -> {
                // Sin cambio: si el archivo existe se repone la referencia
                // (el TXT pudo haberla borrado del JSON); si la referencia
                // quedó huérfana se limpia. La foto en base64 directa
                // (futura, de SeneAdmin) se conserva tal cual.
                val ref = product.optString("photo")
                when {
                    ProductPhotoCore.isValidPhotoBase64(ref) -> true
                    ProductPhoto.fileForCode(context, code).isFile -> {
                        product.put("photo", ProductPhotoCore.fileNameForCode(code))
                        true
                    }
                    ref.isNotBlank() -> {
                        product.remove("photo")
                        true
                    }
                    else -> true
                }
            }
        }
    }

    private fun refresh() {
        val bitmap = when {
            removed -> null
            pendingPhoto != null -> ProductPhoto.bitmapFromBase64(pendingPhoto!!)
            initialItem != null -> ProductPhoto.bitmapFor(context, initialItem!!)
            else -> null
        }
        if (bitmap == null) {
            preview.setImageBitmap(null)
            preview.visibility = View.GONE
            removeButton.visibility = View.GONE
            chooseButton.text = "ELEGIR FOTO"
        } else {
            preview.setImageBitmap(bitmap)
            preview.visibility = View.VISIBLE
            removeButton.visibility = View.VISIBLE
            chooseButton.text = "CAMBIAR FOTO"
        }
    }
}
