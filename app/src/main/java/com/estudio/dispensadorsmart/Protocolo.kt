package com.estudio.dispensadorsmart

import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Formato de los mensajes entre la app y el ESP32.
 * Cada mensaje viaja cifrado (TLS) y ademas va firmado con HMAC-SHA256,
 * para detectar cualquier alteracion de sus datos.
 * Los textos firmados deben ser identicos a los del firmware.
 */
object Protocolo {
    val claveConfigurada: Boolean get() = BuildConfig.CLAVE_FIRMA.length >= 32

    private fun firmar(texto: String): String {
        val clave = BuildConfig.CLAVE_FIRMA.ifEmpty { "sin-clave" }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(clave.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(texto.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    fun nuevoId(prefijo: String): String =
        prefijo + UUID.randomUUID().toString().replace("-", "").take(20)

    fun orden(id: String, tipo: String, gramos: Int, ts: Long, uid: String): Map<String, Any> = mapOf(
        "id" to id, "tipo" to tipo, "gramos" to gramos, "ts" to ts, "uid" to uid,
        "firma" to firmar("CMD|$id|$tipo|$gramos|$ts|$uid")
    )

    fun firmaHorario(id: String, hora: String, dias: Int, gramos: Int, activo: Boolean): String =
        firmar("HOR|$id|$hora|$dias|$gramos|${if (activo) 1 else 0}")

    fun eventoIntegro(e: Evento): Boolean =
        firmar("EVT|${e.id}|${e.gramos}|${e.origen}|${e.resultado}|${e.ts}|${e.uid}|${e.distanciaMm}") == e.firma
}

data class Evento(
    val id: String, val gramos: Int, val origen: String, val resultado: String,
    val ts: Long, val uid: String, val distanciaMm: Long, val firma: String
)

data class Horario(val id: String, val hora: String, val dias: Int, val gramos: Int, val activo: Boolean) {
    val firma: String get() = Protocolo.firmaHorario(id, hora, dias, gramos, activo)

    fun comoMapa(): Map<String, Any> = mapOf(
        "hora" to hora, "dias" to dias, "gramos" to gramos, "activo" to activo, "firma" to firma
    )

    val textoDias: String
        get() = when (dias) {
            127 -> "Todos los días"
            31 -> "Lunes a viernes"
            96 -> "Fin de semana"
            else -> "Días seleccionados"
        }
}
