package app.fototin.data

import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream

/**
 * Lectura y escritura de los índices (`photos.json`, `albums.json`) a prueba de cortes: se escribe
 * en un archivo aparte, se asegura en el disco y recién ahí se reemplaza el anterior. De cada
 * índice que se lee bien queda una copia `.bak`, que se usa si el principal aparece dañado.
 */
internal object JsonStore {

    fun write(file: File, text: String) {
        val tmp = File(file.path + ".tmp")
        FileOutputStream(tmp).use { out ->
            out.write(text.toByteArray())
            out.flush()
            runCatching { out.fd.sync() }
        }
        // Si no se pudo renombrar, se escribe directo antes que perder el cambio.
        if (!tmp.renameTo(file)) {
            file.writeText(text)
            tmp.delete()
        }
    }

    /** El arreglo guardado en [file], o el de su copia si está dañado. Null si no hay nada legible. */
    fun readArray(file: File): JSONArray? {
        val backup = File(file.path + ".bak")
        val main = parse(file)
        if (main != null) {
            runCatching { file.copyTo(backup, overwrite = true) }
            return main
        }
        return parse(backup)
    }

    private fun parse(file: File): JSONArray? =
        if (file.exists()) runCatching { JSONArray(file.readText()) }.getOrNull() else null
}
