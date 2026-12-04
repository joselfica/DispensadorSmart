package com.estudio.dispensadorsmart

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class RegistroLocal(
    val id: String, val fechaHora: String, val cantidad: String, val origen: String, val timestamp: Long
)

/**
 * Almacenamiento temporal en el telefono. Las filas "pendientes" se guardan aqui
 * hasta que el almacenamiento externo (Firebase) confirma que las recibio.
 */
class HistorialLocalDb(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "dispensador_local.db", null, 2) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE historial_local (id TEXT PRIMARY KEY, fecha_hora TEXT, cantidad TEXT, " +
                    "origen TEXT, timestamp INTEGER, sincronizado INTEGER NOT NULL DEFAULT 0)"
        )
        db.execSQL(
            "CREATE TABLE horarios_local (id TEXT PRIMARY KEY, hora TEXT, dias INTEGER, gramos INTEGER, " +
                    "activo INTEGER, pendiente INTEGER NOT NULL DEFAULT 0, borrado INTEGER NOT NULL DEFAULT 0)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS historial_local")
        db.execSQL("DROP TABLE IF EXISTS horarios_local")
        onCreate(db)
    }

    // ---------- Historial ----------

    /** Devuelve true si el registro es nuevo (no se habia recibido antes). */
    fun guardarRegistro(r: RegistroLocal): Boolean {
        val valores = ContentValues().apply {
            put("id", r.id)
            put("fecha_hora", r.fechaHora)
            put("cantidad", r.cantidad)
            put("origen", r.origen)
            put("timestamp", r.timestamp)
        }
        return writableDatabase.insertWithOnConflict(
            "historial_local", null, valores, SQLiteDatabase.CONFLICT_IGNORE
        ) != -1L
    }

    fun registrosPendientes(): List<RegistroLocal> {
        val lista = ArrayList<RegistroLocal>()
        readableDatabase.rawQuery(
            "SELECT id, fecha_hora, cantidad, origen, timestamp FROM historial_local WHERE sincronizado = 0", null
        ).use { c ->
            while (c.moveToNext()) {
                lista.add(RegistroLocal(c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getLong(4)))
            }
        }
        return lista
    }

    fun estaSincronizado(id: String): Boolean =
        readableDatabase.rawQuery(
            "SELECT 1 FROM historial_local WHERE id = ? AND sincronizado = 1", arrayOf(id)
        ).use { it.moveToFirst() }

    fun marcarRegistroSincronizado(id: String) {
        val valores = ContentValues().apply { put("sincronizado", 1) }
        writableDatabase.update("historial_local", valores, "id = ?", arrayOf(id))
    }

    // ---------- Horarios ----------

    fun guardarHorario(h: Horario, borrado: Boolean = false) {
        writableDatabase.insertWithOnConflict(
            "horarios_local", null, valores(h, pendiente = true, borrado = borrado), SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    private fun valores(h: Horario, pendiente: Boolean, borrado: Boolean) = ContentValues().apply {
        put("id", h.id)
        put("hora", h.hora)
        put("dias", h.dias)
        put("gramos", h.gramos)
        put("activo", if (h.activo) 1 else 0)
        put("pendiente", if (pendiente) 1 else 0)
        put("borrado", if (borrado) 1 else 0)
    }

    /** Horarios visibles, con un indicador de si aun falta sincronizarlos. */
    fun horarios(): List<Pair<Horario, Boolean>> = consultarHorarios("borrado = 0").map { it.first to it.second }

    /** Cambios por enviar: horario y si se trata de un borrado. */
    fun horariosPendientes(): List<Pair<Horario, Boolean>> =
        consultarHorarios("pendiente = 1").map { it.first to it.third }

    private fun consultarHorarios(filtro: String): List<Triple<Horario, Boolean, Boolean>> {
        val lista = ArrayList<Triple<Horario, Boolean, Boolean>>()
        readableDatabase.rawQuery(
            "SELECT id, hora, dias, gramos, activo, pendiente, borrado FROM horarios_local WHERE $filtro ORDER BY hora",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val h = Horario(c.getString(0), c.getString(1), c.getInt(2), c.getInt(3), c.getInt(4) == 1)
                lista.add(Triple(h, c.getInt(5) == 1, c.getInt(6) == 1))
            }
        }
        return lista
    }

    /** Solo confirma si la fila no cambio mientras se enviaba. */
    fun confirmarHorario(h: Horario, borrado: Boolean) {
        val args = arrayOf(h.id, h.hora, h.dias.toString(), h.gramos.toString(), if (h.activo) "1" else "0")
        val filtro = "id = ? AND hora = ? AND dias = ? AND gramos = ? AND activo = ?"
        if (borrado) {
            writableDatabase.delete("horarios_local", "$filtro AND borrado = 1", args)
        } else {
            val v = ContentValues().apply { put("pendiente", 0) }
            writableDatabase.update("horarios_local", v, "$filtro AND borrado = 0", args)
        }
    }

    /** Copia lo que hay en la nube sin pisar los cambios locales pendientes. */
    fun reemplazarDesdeServidor(servidor: List<Horario>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("horarios_local", "pendiente = 0", null)
            for (h in servidor) {
                db.insertWithOnConflict(
                    "horarios_local", null, valores(h, pendiente = false, borrado = false),
                    SQLiteDatabase.CONFLICT_IGNORE
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
}
