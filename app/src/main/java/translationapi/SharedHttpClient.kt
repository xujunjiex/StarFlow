package translationapi

import okhttp3.OkHttpClient

/**
 * Process-wide shared OkHttpClient base for cloud translation providers.
 *
 * Callers derive per-instance clients via [newBuilder] so every translator instance keeps
 * independent timeouts, cookie jars, and cancellation scopes while sharing the underlying
 * ConnectionPool, HTTP/2 multiplexing, TLS sessions, and Dispatcher thread pool.
 */
object SharedHttpClient {
    val base: OkHttpClient = OkHttpClient.Builder().build()

    fun newBuilder(): OkHttpClient.Builder = base.newBuilder()
}
