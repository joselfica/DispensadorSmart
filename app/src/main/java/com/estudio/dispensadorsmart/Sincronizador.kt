package com.estudio.dispensadorsmart

import android.content.Context
import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.FirebaseDatabase
import com.google.firebase.firestore.FirebaseFirestore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Mueve los datos entre el ESP32 (Realtime Database), SQLite y Firestore. */
class Sincronizador(context: Context) {

    private val local = HistorialLocalDb(context)
    private val aliasGuardados = context.applicationContext.getSharedPreferences("alias", Context.MODE_PRIVATE)
    private val rtdb = FirebaseDatabase.getInstance().getReference("dispensador")
    private val firestore = FirebaseFirestore.getInstance()

    /** Alias de cada usuario (evita enviar correos al dispositivo). */
    fun cargarAlias() {
        FirebaseDatabase.getInstance().getReference("roles").get().addOnSuccessListener { roles ->
            val editor = aliasGuardados.edit()
            for (r in roles.children) {
                editor.putString(r.key, r.child("alias").getValue(String::class.java) ?: "usuario")
            }
            editor.apply()
        }
    }

    /** Llamar solo con conexion: envia todo lo que quedo pendiente en el telefono. */
    fun enviarPendientes(alTerminarHorario: () -> Unit = {}) {
        for ((horario, borrado) in local.horariosPendientes()) {
            val ref = rtdb.child("horarios").child(horario.id)
            val tarea = if (borrado) ref.removeValue() else ref.setValue(horario.comoMapa())
            tarea.addOnSuccessListener {
                local.confirmarHorario(horario, borrado)
                alTerminarHorario()
            }
        }
        for (registro in local.registrosPendientes()) subirRegistro(registro)
    }

    /** Procesa un evento que el ESP32 dejo en la nube. Devuelve el mensaje si es nuevo. */
    fun recibirEvento(s: DataSnapshot): String? {
        val evento = leerEvento(s)
        if (evento == null || !Protocolo.eventoIntegro(evento)) {
            // Dato incompleto o alterado: no entra al historial y queda auditado
            val clave = s.key ?: return null
            firestore.collection("auditoria_seguridad").add(
                mapOf(
                    "evento" to "EVENTO CON FIRMA INVALIDA", "usuario" to clave,
                    "fecha_hora" to formatear(System.currentTimeMillis()),
                    "timestamp" to System.currentTimeMillis()
                )
            )
            rtdb.child("eventos").child(clave).removeValue()
            return null
        }

        if (local.estaSincronizado(evento.id)) {
            rtdb.child("eventos").child(evento.id).removeValue()
            return null
        }

        val registro = aRegistro(evento)
        val esNuevo = local.guardarRegistro(registro)
        subirRegistro(registro)
        if (!esNuevo) return null
        return if (evento.resultado == "OK") "Se dispensaron ${evento.gramos}g (${registro.origen})."
        else "No se dispensó: ${evento.resultado} (${registro.origen})."
    }

    private fun subirRegistro(r: RegistroLocal) {
        val datos = mapOf(
            "fecha_hora" to r.fechaHora, "cantidad" to r.cantidad,
            "origen" to r.origen, "timestamp" to r.timestamp
        )
        // El mismo id en cada reintento: nunca se duplica un registro
        firestore.collection("historial").document(r.id).set(datos).addOnSuccessListener {
            local.marcarRegistroSincronizado(r.id)
            rtdb.child("eventos").child(r.id).removeValue()
        }
    }

    private fun leerEvento(s: DataSnapshot): Evento? {
        return Evento(
            id = s.child("id").getValue(String::class.java) ?: return null,
            gramos = s.child("gramos").getValue(Int::class.java) ?: return null,
            origen = s.child("origen").getValue(String::class.java) ?: return null,
            resultado = s.child("resultado").getValue(String::class.java) ?: return null,
            ts = s.child("ts").getValue(Long::class.java) ?: return null,
            uid = s.child("uid").getValue(String::class.java) ?: return null,
            distanciaMm = s.child("distancia_mm").getValue(Long::class.java) ?: return null,
            firma = s.child("firma").getValue(String::class.java) ?: return null
        )
    }

    private fun aRegistro(e: Evento): RegistroLocal {
        val momento = if (e.ts > 0) e.ts * 1000 else System.currentTimeMillis()
        var origen = when (e.origen) {
            "APP" -> "Manual (${aliasGuardados.getString(e.uid, "usuario")})"
            "HORARIO" -> "Programado"
            else -> "Local por USB"
        }
        if (e.resultado != "OK") origen += " · NO entregado: ${e.resultado}"
        val cantidad = if (e.resultado == "OK") "${e.gramos}g" else "0g"
        return RegistroLocal(e.id, formatear(momento), cantidad, origen, momento)
    }

    private fun formatear(ms: Long): String =
        SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale.getDefault()).format(Date(ms))
}
