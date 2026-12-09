package de.duve.claudeauto

import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/** Ab Android 15 zeichnen Apps unter Status- und Navigationsleiste: Abstand dafür einziehen. */
fun View.padForSystemBars(): View {
    val l = paddingLeft; val t = paddingTop; val r = paddingRight; val b = paddingBottom
    ViewCompat.setOnApplyWindowInsetsListener(this) { v, insets ->
        val i = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
        v.setPadding(l + i.left, t + i.top, r + i.right, b + i.bottom)
        insets
    }
    return this
}
