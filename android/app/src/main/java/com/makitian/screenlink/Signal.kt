package com.makitian.screenlink

import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Keeps the phone connected to the server that introduces viewers. All callbacks run on the main thread. */
class Signal(
    private val server: String,
    private val key: String,
    private val onMessage: (JSONObject) -> Unit,
    private val onOnline: (Boolean) -> Unit,
    private val onFatal: (String) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).connectTimeout(10, TimeUnit.SECONDS).build()
    private var socket: WebSocket? = null
    private var tries = 0
    private var closed = false
    var code = ""

    fun connect() {
        if (closed) return
        val request = try {
            Request.Builder().url("$server/ws/host?code=$code").header("Authorization", "Bearer $key").build()
        } catch (e: IllegalArgumentException) {
            return onFatal("The server address or host key has characters that aren't allowed.")
        }
        socket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) = on(webSocket) { tries = 0; onOnline(true) }
            override fun onMessage(webSocket: WebSocket, text: String) = on(webSocket) {
                if (text != "pong") onMessage(JSONObject(text))
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                on(webSocket) { if (code == 4001) onFatal("Sharing was started from another device.") else retry() }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val status = response?.code
                on(webSocket) {
                    when (status) {
                        401 -> onFatal("The host key is wrong. Check it in Server settings.")
                        404 -> onFatal("No ScreenLink server at that address.")
                        503 -> onFatal("The server has no HOST_KEY yet. Add it in GitHub and deploy again.")
                        else -> retry()
                    }
                }
            }
        })
    }

    private fun on(source: WebSocket, block: () -> Unit) {
        main.post { if (!closed && source === socket) block() }
    }

    private fun retry() {
        socket = null
        onOnline(false)
        main.postDelayed({ connect() }, minOf(8000L, 500L shl minOf(tries++, 5)))
    }

    fun send(type: String, id: String? = null, fill: JSONObject.() -> Unit = {}) {
        socket?.send(JSONObject().put("t", type).apply { id?.let { put("id", it) }; fill() }.toString())
    }

    fun close() {
        send("end")
        closed = true
        main.removeCallbacksAndMessages(null)
        socket?.close(1000, null)
        http.dispatcher.executorService.shutdown()
    }
}
