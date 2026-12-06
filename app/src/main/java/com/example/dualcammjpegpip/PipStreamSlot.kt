package com.example.dualcammjpegpip

import android.graphics.Bitmap
import java.util.concurrent.atomic.AtomicReference

data class PipStreamSlot(
    val id: Int,
    val url: String,
    var reader: MjpegStreamReader? = null,
    val pendingBitmap: AtomicReference<Bitmap?> = AtomicReference(null),
    var texId: Int = 0,
    var hasFrame: Boolean = false,
    // Normalized screen bounds [0..1]
    var left: Float = 0.05f,
    var top: Float = 0.15f,
    var width: Float = 0.42f,
    var height: Float = 0.42f,
    var isSquare: Boolean = false
)
