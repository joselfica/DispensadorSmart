package com.estudio.dispensadorsmart

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.database.*

class MainActivity : AppCompatActivity() {

    private lateinit var rtdb: DatabaseReference
    private lateinit var sincronizador: Sincronizador

    private lateinit var tvBienvenida: TextView
    private lateinit var tvEstadoDispensador: TextView
    private lateinit var tvNivelAlimento: TextView
    private lateinit var spPorcion: Spinner
    private lateinit var btnDispensar: Button
    private lateinit var btnConsultar: Button
    private lateinit var btnHorariosHistorial: Button
    private lateinit var btnPanelAdmin: Button
    private lateinit var btnCerrarSesion: Button

    private var correoUsuario = ""
    private var rolUsuario = "usuario"

    // Estado de la comunicacion
    private var conectadoNube = false
    private var desfaseServidorMs = 0L
    private var ultimaSenalMs = 0L
    private var habilitado = true
    private var ordenEnCurso: String? = null

    private val reloj = Handler(Looper.getMainLooper())
    private val escuchas = ArrayList<Pair<Query, ValueEventListener>>()
    private var escuchaEventos: ChildEventListener? = null

    // Revisa cada 5 s si el ESP32 dejo de reportar
    private val revisarSenal = object : Runnable {
        override fun run() {
            actualizarVista()
            reloj.postDelayed(this, 5_000)
        }
    }

    private val sinRespuesta = Runnable {
        if (ordenEnCurso != null) {
            ordenEnCurso = null
            actualizarVista()
            avisar("Sin confirmación del dispensador. Revisa el historial antes de reintentar.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        respetarBarrasDelSistema()

        // Pedir permiso de notificaciones en Android 13+ (RF-13)
        pedirPermisoNotificaciones()

        // Recuperar datos enviados desde LoginActivity
        rolUsuario = intent.getStringExtra("ROL_USUARIO") ?: "usuario"
        correoUsuario = intent.getStringExtra("CORREO_USUARIO") ?: ""

        rtdb = FirebaseDatabase.getInstance().getReference("dispensador")
        sincronizador = Sincronizador(this)

        tvBienvenida = findViewById(R.id.tvBienvenida)
        tvEstadoDispensador = findViewById(R.id.tvEstadoDispensador)
        tvNivelAlimento = findViewById(R.id.tvNivelAlimento)
        spPorcion = findViewById(R.id.spPorcion)
        btnDispensar = findViewById(R.id.btnDispensar)
        btnConsultar = findViewById(R.id.btnConsultar)
        btnHorariosHistorial = findViewById(R.id.btnHorariosHistorial)
        btnPanelAdmin = findViewById(R.id.btnPanelAdmin)
        btnCerrarSesion = findViewById(R.id.btnCerrarSesion)

        tvBienvenida.text = "Conectado como: $correoUsuario ($rolUsuario)"
        // Ultimo dato conocido, disponible aun sin conexion
        tvNivelAlimento.text = getSharedPreferences("estado", MODE_PRIVATE)
            .getString("nivel", "Depósito: sin datos todavía")

        // RF-05: Mostrar botón Panel Admin solo si el rol es "admin"
        btnPanelAdmin.visibility = if (rolUsuario == "admin") View.VISIBLE else View.GONE

        // RF-10: Configurar selector de porciones
        val opcionesPorcion = arrayOf("30g (Porción pequeña)", "50g (Porción mediana)", "100g (Porción grande)")
        spPorcion.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, opcionesPorcion)

        // RF-09: Acción de dispensado manual
        btnDispensar.setOnClickListener {
            val gramos = spPorcion.selectedItem.toString().substringBefore("g").toInt()
            enviarOrden("DISPENSAR", gramos)
        }
        btnConsultar.setOnClickListener { enviarOrden("ESTADO", 0) }

        btnHorariosHistorial.setOnClickListener {
            startActivity(Intent(this, HorariosHistorialActivity::class.java))
        }

        btnPanelAdmin.setOnClickListener {
            startActivity(Intent(this, AdminActivity::class.java))
        }

        btnCerrarSesion.setOnClickListener {
            FirebaseAuth.getInstance().signOut()
            startActivity(Intent(this, LoginActivity::class.java))
            finish()
        }

        if (!Protocolo.claveConfigurada) avisar("Falta CLAVE_FIRMA en local.properties")
    }

    // Los listeners solo viven mientras la pantalla esta visible (ahorro de bateria)
    override fun onStart() {
        super.onStart()
        val base = FirebaseDatabase.getInstance()
        sincronizador.cargarAlias()

        escuchar(base.getReference(".info/serverTimeOffset")) { s ->
            desfaseServidorMs = (s.value as? Number)?.toLong() ?: 0L
        }
        // Reconexion: el SDK reintenta solo; al volver se envia lo pendiente
        escuchar(base.getReference(".info/connected")) { s ->
            conectadoNube = s.getValue(Boolean::class.java) ?: false
            if (conectadoNube) sincronizador.enviarPendientes()
            actualizarVista()
        }
        escuchar(rtdb.child("telemetria")) { s -> recibirTelemetria(s) }
        escuchar(rtdb.child("config").child("habilitado")) { s ->
            habilitado = s.getValue(Boolean::class.java) ?: true
            actualizarVista()
        }
        escuchar(rtdb.child("respuesta")) { s -> recibirRespuesta(s) }

        val eventos = object : ChildEventListener {
            override fun onChildAdded(s: DataSnapshot, anterior: String?) {
                sincronizador.recibirEvento(s)?.let { lanzarNotificacionLocal("Dispensador Smart", it) }
            }

            override fun onChildChanged(s: DataSnapshot, anterior: String?) {}
            override fun onChildRemoved(s: DataSnapshot) {}
            override fun onChildMoved(s: DataSnapshot, anterior: String?) {}
            override fun onCancelled(error: DatabaseError) {}
        }
        rtdb.child("eventos").addChildEventListener(eventos)
        escuchaEventos = eventos

        reloj.post(revisarSenal)
    }

    override fun onStop() {
        super.onStop()
        for ((ref, escucha) in escuchas) ref.removeEventListener(escucha)
        escuchas.clear()
        escuchaEventos?.let { rtdb.child("eventos").removeEventListener(it) }
        escuchaEventos = null
        reloj.removeCallbacks(revisarSenal)
    }

    override fun onDestroy() {
        reloj.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun escuchar(ref: Query, alCambiar: (DataSnapshot) -> Unit) {
        val escucha = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) = alCambiar(snapshot)
            override fun onCancelled(error: DatabaseError) {
                tvEstadoDispensador.text = "● Sin permiso o error de red"
            }
        }
        ref.addValueEventListener(escucha)
        escuchas.add(ref to escucha)
    }

    private fun recibirTelemetria(s: DataSnapshot) {
        ultimaSenalMs = s.child("ts").getValue(Long::class.java) ?: 0L
        val estado = s.child("estado").getValue(String::class.java) ?: return
        val cm = (s.child("distancia_cm").value as? Number)?.toDouble() ?: -1.0
        // Validacion de integridad del dato recibido
        if (cm != -1.0 && cm !in 2.0..400.0) return

        val texto = when (estado) {
            "LISTO" -> "Depósito con alimento · $cm cm"
            "VACIO" -> "Depósito VACÍO · $cm cm"
            "SIN_LECTURA" -> "Sensor sin lectura"
            else -> "Dispensador deshabilitado"
        }
        tvNivelAlimento.text = texto
        getSharedPreferences("estado", MODE_PRIVATE).edit()
            .putString("nivel", "Último dato: $texto").apply()
        actualizarVista()
    }

    private fun dispositivoEnLinea(): Boolean {
        val ahoraServidor = System.currentTimeMillis() + desfaseServidorMs
        return conectadoNube && ultimaSenalMs > 0 && ahoraServidor - ultimaSenalMs < 60_000
    }

    private fun actualizarVista() {
        val (texto, color) = when {
            !conectadoNube -> "● Sin conexión" to "#D32F2F"
            !dispositivoEnLinea() -> "● Desconectado" to "#D32F2F"
            !habilitado -> "● Deshabilitado" to "#B45309"
            else -> "● En línea" to "#2E7D32"
        }
        tvEstadoDispensador.text = texto
        tvEstadoDispensador.setTextColor(Color.parseColor(color))

        val libre = dispositivoEnLinea() && ordenEnCurso == null
        btnDispensar.isEnabled = libre && habilitado
        btnConsultar.isEnabled = libre
        btnDispensar.text = if (ordenEnCurso == null) "DISPENSAR AHORA" else "ENVIANDO ORDEN..."
    }

    private fun enviarOrden(tipo: String, gramos: Int) {
        val uid = FirebaseAuth.getInstance().currentUser?.uid
        if (uid == null || !dispositivoEnLinea()) {
            // Nunca se encola un dispensado manual: podria ejecutarse horas despues
            avisar("El dispensador está desconectado")
            return
        }
        val id = Protocolo.nuevoId("c")
        val ts = (System.currentTimeMillis() + desfaseServidorMs) / 1000
        ordenEnCurso = id
        actualizarVista()
        reloj.postDelayed(sinRespuesta, 15_000)

        rtdb.child("comando").setValue(Protocolo.orden(id, tipo, gramos, ts, uid))
            .addOnFailureListener {
                ordenEnCurso = null
                reloj.removeCallbacks(sinRespuesta)
                actualizarVista()
                avisar("No se pudo enviar la orden")
            }
    }

    private fun recibirRespuesta(s: DataSnapshot) {
        val id = s.child("id").getValue(String::class.java) ?: return
        if (id != ordenEnCurso) return
        ordenEnCurso = null
        reloj.removeCallbacks(sinRespuesta)
        actualizarVista()
        val mensaje = when (s.child("resultado").getValue(String::class.java)) {
            "OK" -> "Orden ejecutada"
            "VACIO" -> "No se dispensó: depósito vacío"
            "SIN_LECTURA" -> "No se dispensó: el sensor no responde"
            "EXPIRADA" -> "Orden rechazada por antigua"
            "FIRMA_INVALIDA" -> "Orden rechazada: firma inválida"
            "DESHABILITADO" -> "El administrador deshabilitó el equipo"
            else -> "Orden rechazada"
        }
        avisar(mensaje)
    }

    private fun avisar(mensaje: String) = Toast.makeText(this, mensaje, Toast.LENGTH_LONG).show()

    // RF-13: Notificación local
    private fun lanzarNotificacionLocal(titulo: String, mensaje: String) {
        val channelId = "canal_dispensador_smart"
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "Notificaciones Dispensador",
                NotificationManager.IMPORTANCE_HIGH
            )
            notificationManager.createNotificationChannel(channel)
        }

        val builder = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(titulo)
            .setContentText(mensaje)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)

        notificationManager.notify(System.currentTimeMillis().toInt(), builder.build())
    }

    private fun pedirPermisoNotificaciones() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    101
                )
            }
        }
    }
}