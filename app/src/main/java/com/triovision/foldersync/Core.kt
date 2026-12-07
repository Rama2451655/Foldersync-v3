package com.triovision.foldersync

import android.content.Context
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.util.concurrent.TimeUnit

/** Network + sign-in objects shared by the screen and the background upload service. */
class Core private constructor(ctx: Context) {
    // Many parallel connections, HTTP/2, generous limits: this is what makes uploads fast.
    val http: OkHttpClient = OkHttpClient.Builder()
        .dispatcher(Dispatcher().apply { maxRequests = 128; maxRequestsPerHost = 64 })
        .connectionPool(ConnectionPool(32, 5, TimeUnit.MINUTES))
        .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .build()
    val store = TokenStore(ctx)
    val auth = AuthManager(store, http)
    val graph = GraphClient(http, auth)

    companion object {
        @Volatile private var inst: Core? = null

        fun get(c: Context): Core =
            inst ?: synchronized(this) { inst ?: Core(c.applicationContext).also { inst = it } }
    }
}

/** State of the current / last upload, shared between the service (writer) and the screen (reader). */
object UploadHub {
    @Volatile var running = false
    @Volatile var uploader: Uploader? = null
    @Volatile var plan: Uploader.Plan? = null
    @Volatile var speed = 0.0
    @Volatile var message = ""
    @Volatile var logText = ""
    private val lines = ArrayDeque<String>()

    @Synchronized
    fun prepare() {
        running = true
        uploader = null
        plan = null
        speed = 0.0
        message = ""
        lines.clear()
        logText = ""
    }

    @Synchronized
    fun addLog(newLines: List<String>) {
        if (newLines.isEmpty()) return
        lines.addAll(newLines)
        while (lines.size > 300) lines.removeFirst()
        logText = lines.joinToString("\n")
    }
}
