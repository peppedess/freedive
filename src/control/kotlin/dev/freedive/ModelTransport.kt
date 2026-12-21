package dev.freedive

import com.google.mlkit.genai.prompt.GenerativeModel
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request

// A selection owns its warm connections and all requests that can still use them.
internal class ModelTransport(private var client: OkHttpClient? = null) : AutoCloseable {
    private var phone: GenerativeModel? = null
    private val active = mutableSetOf<PlannerClient>()
    private var closed = false

    @Synchronized
    fun begin(turn: PlannerClient): Boolean = !closed && active.add(turn)

    @Synchronized
    fun end(turn: PlannerClient) {
        active.remove(turn)
    }

    @Synchronized
    fun call(request: Request, provider: ModelProvider): Call {
        if (closed) throw ProviderFailure(PlannerError.CANCELLED)
        val http = client ?: OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            // The turn deadline covers the entire stream, including token refresh.
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .apply {
                if (!request.url.isHttps) proxy(Proxy.NO_PROXY)
                if (!request.url.isHttps || provider == ModelProvider.CUSTOM) {
                    // Some model servers retire idle sockets after five seconds.
                    connectionPool(ConnectionPool(2, 3, TimeUnit.SECONDS))
                }
            }
            .build().also { client = it }
        return http.newCall(request)
    }

    @Synchronized
    fun phone(): GenerativeModel {
        if (closed) throw ProviderFailure(PlannerError.CANCELLED)
        // Uses the variant that phoneModelSetup found AVAILABLE.
        return phone ?: phoneClient().also { phone = it }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        active.toList().forEach(PlannerClient::cancel)
        active.clear()
        val pool = client?.connectionPool
        val device = phone
        client = null
        phone = null
        // Closing an idle TLS socket may write to the network.
        if (pool != null || device != null) Dispatchers.IO.asExecutor().execute {
            pool?.evictAll()
            device?.close()
        }
    }
}
