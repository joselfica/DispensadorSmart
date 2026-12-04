package com.estudio.dispensadorsmart

import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/** Android 15 o superior dibuja bajo las barras del sistema: se deja el margen necesario. */
fun AppCompatActivity.respetarBarrasDelSistema() {
    val raiz = findViewById<View>(android.R.id.content)
    ViewCompat.setOnApplyWindowInsetsListener(raiz) { vista, insets ->
        val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
        vista.setPadding(b.left, b.top, b.right, b.bottom)
        insets
    }
}
