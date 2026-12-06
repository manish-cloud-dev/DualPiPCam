package com.example.dualcammjpegpip

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

class MjpegStreamReader(
    private val onFrame: (Bitmap) -> Unit,
    private val onStatus: (String) -> Unit
) {
    private var job: Job? = null

    fun start(scope: CoroutineScope, streamUrl: String) {
        stop()
        job = scope.launch(Dispatchers.IO) {
            var connection: HttpURLConnection? = null
            try {
                onStatus("Connecting MJPEG...")
                connection = (URL(streamUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 8000
                    setRequestProperty("User-Agent", "DualCamMjpegPip/1.0")
                    connect()
                }
                if (connection.responseCode !in 200..299) {
                    onStatus("HTTP ${connection.responseCode}")
                    return@launch
                }
                onStatus("MJPEG Live")
                val input = BufferedInputStream(connection.inputStream, 16384)
                val frameBuffer = ByteArrayOutputStream(65536)
                var prevByte = -1
                var inJpeg = false

                while (isActive) {
                    val currByte = input.read()
                    if (currByte == -1) break

                    if (!inJpeg) {
                        if (prevByte == 0xFF && currByte == 0xD8) {
                            inJpeg = true
                            frameBuffer.reset()
                            frameBuffer.write(0xFF)
                            frameBuffer.write(0xD8)
                        }
                    } else {
                        frameBuffer.write(currByte)
                        if (prevByte == 0xFF && currByte == 0xD9) {
                            inJpeg = false
                            val bytes = frameBuffer.toByteArray()
                            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                            if (bmp != null) {
                                onFrame(bmp)
                            }
                        }
                    }
                    prevByte = currByte
                }
            } catch (e: Exception) {
                if (isActive) {
                    onStatus("Stream error: ${e.localizedMessage ?: "disconnected"}")
                }
            } finally {
                connection?.disconnect()
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }
}
