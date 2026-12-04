package com.estudio.dispensadorsmart

import android.graphics.Color
import android.os.Bundle
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.DatabaseError
import com.google.firebase.database.FirebaseDatabase
import com.google.firebase.database.ValueEventListener
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Query
import kotlin.math.ceil

class HorariosHistorialActivity : AppCompatActivity() {

    private lateinit var db: FirebaseFirestore

    private lateinit var etHoraHorario: EditText
    private lateinit var spDiasHorario: Spinner
    private lateinit var spPorcionHorario: Spinner
    private lateinit var btnGuardarHorario: Button
    private lateinit var lvHorarios: ListView
    private lateinit var tvTotalHistorial: TextView
    private lateinit var contenedorHistorial: LinearLayout
    private lateinit var btnAnterior: Button
    private lateinit var btnSiguiente: Button
    private lateinit var tvPaginaActual: TextView
    private lateinit var btnVolverHorarios: Button

    private val horarios = ArrayList<Horario>()
    private lateinit var local: HistorialLocalDb
    private lateinit var sincronizador: Sincronizador
    private var conectadoNube = false
    private var escuchaConexion: ValueEventListener? = null
    private var escuchaHorarios: ValueEventListener? = null
    private var escuchaHistorial: ListenerRegistration? = null
    private val base = FirebaseDatabase.getInstance()
    private val listaVisualHorarios = ArrayList<String>()
    private lateinit var adapterHorarios: ArrayAdapter<String>

    // Lista en memoria para paginación fluida
    private val todosLosRegistros = ArrayList<String>()
    private var paginaActual = 1
    private val elementosPorPagina = 5

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_horarios_historial)

        respetarBarrasDelSistema()
        db = FirebaseFirestore.getInstance()
        local = HistorialLocalDb(this)
        sincronizador = Sincronizador(this)

        etHoraHorario = findViewById(R.id.etHoraHorario)
        spDiasHorario = findViewById(R.id.spDiasHorario)
        spPorcionHorario = findViewById(R.id.spPorcionHorario)
        btnGuardarHorario = findViewById(R.id.btnGuardarHorario)
        lvHorarios = findViewById(R.id.lvHorarios)
        tvTotalHistorial = findViewById(R.id.tvTotalHistorial)
        contenedorHistorial = findViewById(R.id.contenedorHistorial)
        btnAnterior = findViewById(R.id.btnAnterior)
        btnSiguiente = findViewById(R.id.btnSiguiente)
        tvPaginaActual = findViewById(R.id.tvPaginaActual)
        btnVolverHorarios = findViewById(R.id.btnVolverHorarios)

        val porciones = arrayOf("30g (Porción pequeña)", "50g (Porción mediana)", "100g (Porción grande)")
        spPorcionHorario.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, porciones)

        adapterHorarios = ArrayAdapter(this, android.R.layout.simple_list_item_1, listaVisualHorarios)
        lvHorarios.adapter = adapterHorarios

        val opcionesDias = arrayOf("Todos los días", "Lunes a viernes", "Fin de semana")
        val valoresDias = intArrayOf(127, 31, 96)  // un bit por dia, lunes = 1
        spDiasHorario.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, opcionesDias)

        // Guardar horario: primero en el telefono, luego en la nube
        btnGuardarHorario.setOnClickListener {
            val texto = etHoraHorario.text.toString().trim()
            if (!Regex("^([01]?\\d|2[0-3]):[0-5]\\d$").matches(texto)) {
                Toast.makeText(this, "Hora inválida. Usa el formato 08:30", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (horarios.size >= 10) {
                Toast.makeText(this, "Máximo 10 horarios", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val horario = Horario(
                id = Protocolo.nuevoId("h"),
                hora = texto.padStart(5, '0'),
                dias = valoresDias[spDiasHorario.selectedItemPosition],
                gramos = spPorcionHorario.selectedItem.toString().substringBefore("g").toInt(),
                activo = true
            )
            local.guardarHorario(horario)
            etHoraHorario.setText("")
            aplicarCambio()
        }

        // Activar o pausar horario al tocarlo
        lvHorarios.setOnItemClickListener { _, _, position, _ ->
            val horario = horarios[position]
            local.guardarHorario(horario.copy(activo = !horario.activo))
            aplicarCambio()
        }

        // Mantener presionado para eliminar
        lvHorarios.setOnItemLongClickListener { _, _, position, _ ->
            val horario = horarios[position]
            AlertDialog.Builder(this)
                .setTitle("Eliminar horario")
                .setMessage("¿Eliminar el horario de las ${horario.hora}?")
                .setPositiveButton("Eliminar") { _, _ ->
                    local.guardarHorario(horario, borrado = true)
                    aplicarCambio()
                }
                .setNegativeButton("Cancelar", null)
                .show()
            true
        }

        // Botones de paginación
        btnAnterior.setOnClickListener {
            if (paginaActual > 1) {
                paginaActual--
                renderizarPagina()
            }
        }

        btnSiguiente.setOnClickListener {
            val totalPaginas = ceil(todosLosRegistros.size.toDouble() / elementosPorPagina).toInt()
            if (paginaActual < totalPaginas) {
                paginaActual++
                renderizarPagina()
            }
        }

        btnVolverHorarios.setOnClickListener { finish() }
    }

    override fun onStart() {
        super.onStart()
        mostrarHorarios()
        cargarHistorialPaginado()

        escuchaConexion = base.getReference(".info/connected").addValueEventListener(object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                conectadoNube = snapshot.getValue(Boolean::class.java) ?: false
                if (conectadoNube) sincronizador.enviarPendientes { mostrarHorarios() }
            }

            override fun onCancelled(error: DatabaseError) {}
        })

        escuchaHorarios = base.getReference("dispensador/horarios").addValueEventListener(object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                if (!conectadoNube) return  // sin conexion manda la copia local
                val servidor = snapshot.children.mapNotNull { s ->
                    Horario(
                        id = s.key ?: return@mapNotNull null,
                        hora = s.child("hora").getValue(String::class.java) ?: return@mapNotNull null,
                        dias = s.child("dias").getValue(Int::class.java) ?: return@mapNotNull null,
                        gramos = s.child("gramos").getValue(Int::class.java) ?: return@mapNotNull null,
                        activo = s.child("activo").getValue(Boolean::class.java) ?: false
                    )
                }
                local.reemplazarDesdeServidor(servidor)
                mostrarHorarios()
            }

            override fun onCancelled(error: DatabaseError) {}
        })
    }

    override fun onStop() {
        super.onStop()
        escuchaConexion?.let { base.getReference(".info/connected").removeEventListener(it) }
        escuchaHorarios?.let { base.getReference("dispensador/horarios").removeEventListener(it) }
        escuchaHistorial?.remove()
    }

    private fun aplicarCambio() {
        mostrarHorarios()
        if (conectadoNube) {
            sincronizador.enviarPendientes { mostrarHorarios() }
        } else {
            Toast.makeText(this, "Sin conexión: se guardó y se enviará al reconectar", Toast.LENGTH_LONG).show()
        }
    }

    private fun mostrarHorarios() {
        horarios.clear()
        listaVisualHorarios.clear()
        for ((h, pendiente) in local.horarios()) {
            val estado = if (h.activo) "ACTIVO" else "PAUSADO"
            val aviso = if (pendiente) " · por sincronizar" else ""
            horarios.add(h)
            listaVisualHorarios.add("${h.hora} | ${h.textoDias} | ${h.gramos}g [$estado]$aviso")
        }
        adapterHorarios.notifyDataSetChanged()
    }

    private fun cargarHistorialPaginado() {
        escuchaHistorial = db.collection("historial")
            .orderBy("timestamp", Query.Direction.DESCENDING)
            .addSnapshotListener { documentos, error ->
                if (error != null || documentos == null) {
                    tvTotalHistorial.text = "Error al cargar el historial"
                    return@addSnapshotListener
                }

                todosLosRegistros.clear()
                var totalGramos = 0
                val totalEventos = documentos.size()
                var entregados = 0

                if (totalEventos == 0) {
                    tvTotalHistorial.text = "📊 Total: 0 dispensados (0g acumulados)"
                    renderizarPagina()
                    return@addSnapshotListener
                }

                for ((index, doc) in documentos.withIndex()) {
                    val fechaHora = doc.getString("fecha_hora") ?: "Sin fecha"
                    val cantidad = doc.getString("cantidad") ?: "0g"
                    val origen = doc.getString("origen") ?: "Desconocido"

                    val gramos = cantidad.substringBefore("g").trim().toIntOrNull() ?: 0
                    totalGramos += gramos
                    if (gramos > 0) entregados++

                    val numero = totalEventos - index
                    val textoTarjeta = "#$numero  •  $fechaHora\nCantidad: $cantidad\nOrigen: $origen"
                    todosLosRegistros.add(textoTarjeta)
                }

                // Resumen global siempre visible
                tvTotalHistorial.text = "📊 Total: $entregados dispensados  |  ${totalGramos}g servidos"

                // Reiniciar a página 1 al recibir datos nuevos y dibujar
                paginaActual = 1
                renderizarPagina()
            }
    }

    private fun renderizarPagina() {
        contenedorHistorial.removeAllViews()

        val totalEventos = todosLosRegistros.size
        val totalPaginas = if (totalEventos == 0) 1 else ceil(totalEventos.toDouble() / elementosPorPagina).toInt()

        if (paginaActual > totalPaginas) paginaActual = totalPaginas

        val indiceInicio = (paginaActual - 1) * elementosPorPagina
        val indiceFin = minOf(indiceInicio + elementosPorPagina, totalEventos)

        for (i in indiceInicio until indiceFin) {
            val tarjetaItem = TextView(this).apply {
                text = todosLosRegistros[i]
                setTextColor(Color.parseColor("#1E293B"))
                textSize = 14f
                setLineSpacing(4f, 1f)
                setBackgroundResource(R.drawable.bg_input)

                val params = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                params.setMargins(0, 0, 0, 14)
                layoutParams = params
            }
            contenedorHistorial.addView(tarjetaItem)
        }

        // Actualizar indicador y estado de botones
        tvPaginaActual.text = "Pág. $paginaActual de $totalPaginas"
        btnAnterior.isEnabled = paginaActual > 1
        btnAnterior.alpha = if (btnAnterior.isEnabled) 1.0f else 0.4f

        btnSiguiente.isEnabled = paginaActual < totalPaginas
        btnSiguiente.alpha = if (btnSiguiente.isEnabled) 1.0f else 0.4f
    }
}