package me.erguotou.homehub.data

import com.wireguard.android.backend.Tunnel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import me.erguotou.homehub.wireguard.TunnelManager
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.io.IOException
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * 冷启动网络就绪门闩。
 *
 * 隧道是异步拨的，而相册/文件/监控的首屏请求在 Activity 组合完成时就发出。
 * 旧做法是「先发请求 → 失败 → 等 Tunnel.State.UP → 重试」，但 UP 只代表
 * 接口建立、握手未必完成，且第一次发送可能卡满 connectTimeout。用户看到的
 * 就是：自动加载一直转，期间点刷新反而秒开（那次请求发在隧道真正可用之后）。
 *
 * 现在由启动流程在确认「服务器真实可达」后再开门，读请求先等门、一次就中，
 * 自动加载和手动刷新走的是同一条路，不再有时差。门只在冷启动关着；一旦
 * 打开就常开，后续请求没有任何额外等待。
 */
object NetworkGate {
    private val _armed = MutableStateFlow(false)
    val armed: StateFlow<Boolean> = _armed.asStateFlow()

    private val _ready = MutableStateFlow(false)
    val ready: StateFlow<Boolean> = _ready.asStateFlow()

    /** 启动流程确认要拨隧道时武装：首屏读请求先等门，再发。 */
    fun arm() {
        _ready.value = false
        _armed.value = true
    }

    /** 直连可达、隧道健康或超时兜底时放行；此后常开，不再拦任何请求。 */
    fun open() {
        _armed.value = false
        _ready.value = true
    }

    suspend fun await(timeoutMs: Long): Boolean =
        withTimeoutOrNull(timeoutMs) { _ready.first { it }; true } ?: false
}

/**
 * Builds the OkHttp client used for every HomeHub request.
 *
 * The old app trusted *all* certificates. Here TLS works like this:
 *  * `trustCustomCert = false` -> normal system trust (used for plain HTTP
 *    inside the WireGuard tunnel, and for public CAs)
 *  * `trustCustomCert = true`  -> only the certificate configured in the
 *    settings screen is trusted (self-signed servers)
 */
object HttpClientFactory {

    /** Upper bound for a cold-start retry: never hang forever on a bad tunnel. */
    private const val TUNNEL_WAIT_MS = 15_000L

    /**
     * 启动流程等「服务器真正可达」的上限。`Tunnel.State.UP` 只代表接口已建立，
     * WireGuard 握手和首包可能还要几秒；超时就放行，让请求正常报错而不是把
     * 首屏永久卡在门口。要比拦截器里的等待略短，前者先放行。
     */
    const val TUNNEL_READY_TIMEOUT_MS = 12_000L

    /** 探测服务器是否已可达的超时。同网段直连应在 3s 内完成握手。 */
    private const val PROBE_TIMEOUT_MS = 3_000L

    /** 轮询隧道握手用的更短超时，避免每次探测都吃满 3s。 */
    private const val PROBE_POLL_TIMEOUT_MS = 1_200L

    suspend fun waitUntilReachable(prefs: Prefs, timeoutMs: Long = TUNNEL_READY_TIMEOUT_MS): Boolean =
        withTimeoutOrNull(timeoutMs) {
            while (!probeReachable(prefs, PROBE_POLL_TIMEOUT_MS)) delay(300)
            true
        } ?: false

    /**
     * 启动时探测「当前网络（未经隧道）能否直连服务器」。用一个独立的短超时
     * client，绝不装下面那个「等隧道 UP」拦截器——否则探测本身会在隧道没拨时
     * 空等 15s，失去快速判断同网段的意义。
     */
    fun probeReachable(prefs: Prefs, timeoutMs: Long = PROBE_TIMEOUT_MS): Boolean {
        if (!prefs.isServerConfigured()) return false
        val builder = OkHttpClient.Builder()
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        if (prefs.trustCustomCert && prefs.serverCertPem.isNotBlank()) {
            val (socketFactory, trustManager) = trustCustomCertificate(prefs.serverCertPem)
            if (socketFactory != null && trustManager != null) {
                builder.sslSocketFactory(socketFactory, trustManager)
            }
        }
        val request = Request.Builder()
            .url(prefs.baseUrl().trimEnd('/') + "/api/health")
            .get()
            .build()
        val client = builder.build()
        return try {
            client.newCall(request).execute().use { it.isSuccessful }
        } catch (e: Exception) {
            false
        } finally {
            // 一次性 client：释放探测用的连接池和线程池，别让启动探测留下常驻线程。
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    fun create(prefs: Prefs, verbose: Boolean = false): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)

        builder.addInterceptor(object : Interceptor {
            override fun intercept(chain: Interceptor.Chain): okhttp3.Response {
                val request = chain.request()
                val idempotent = request.method == "GET" || request.method == "HEAD"
                if (!idempotent || !prefs.isWireGuardConfigured()) {
                    return chain.proceed(request)
                }

                // Cold start: the first request used to go out before the VPN
                // existed, hang on a dead socket, then retry on Tunnel.State.UP
                // alone — but UP only means the interface was created, the
                // handshake may still be in flight. That retry then failed and
                // the page stayed empty, while a manual refresh a moment later
                // (after the handshake) worked fine. MainActivity now arms a
                // gate and opens it only once /api/health really answers through
                // the tunnel. Wait for that gate *before* the first send so the
                // automatic load and a manual refresh leave at the same instant.
                if (NetworkGate.armed.value) {
                    runBlocking { NetworkGate.await(TUNNEL_WAIT_MS) }
                }

                val upBeforeAttempt = TunnelManager.isConnected
                return try {
                    chain.proceed(request)
                } catch (e: IOException) {
                    // A real failure after the gate opened (or while the tunnel
                    // was already up) isn't a startup race — don't replay it.
                    if (upBeforeAttempt || NetworkGate.ready.value) throw e
                    // Background-only process with no gate armed: keep the old
                    // UP-wait fallback so a cold upload can still recover.
                    val cameUp = runBlocking {
                        withTimeoutOrNull(TUNNEL_WAIT_MS) {
                            TunnelManager.state.first { it == Tunnel.State.UP }
                            delay(150)
                            true
                        }
                    }
                    if (cameUp != true) throw e
                    return try {
                        chain.proceed(request)
                    } catch (second: IOException) {
                        Thread.sleep(300)
                        chain.proceed(request)
                    }
                }
            }
        })

        if (prefs.trustCustomCert && prefs.serverCertPem.isNotBlank()) {
            val (socketFactory, trustManager) = trustCustomCertificate(prefs.serverCertPem)
            if (socketFactory != null && trustManager != null) {
                builder.sslSocketFactory(socketFactory, trustManager)
            }
        }

        if (verbose) {
            builder.addInterceptor(
                HttpLoggingInterceptor().apply { level = HttpLoggingInterceptor.Level.BASIC }
            )
        }
        return builder.build()
    }

    fun retrofit(client: OkHttpClient, baseUrl: String): Retrofit =
        Retrofit.Builder()
            .baseUrl(withTrailingSlash(baseUrl))
            .client(client)
            .addConverterFactory(GsonConverterFactory.create())
            .build()

    fun withTrailingSlash(url: String): String =
        if (url.endsWith("/")) url else "$url/"

    /** Build an SSLContext that trusts a single PEM certificate. */
    fun trustCustomCertificate(pem: String): Pair<javax.net.ssl.SSLSocketFactory?, X509TrustManager?> {
        return try {
            val factory = java.security.cert.CertificateFactory.getInstance("X.509")
            val cert = pem.byteInputStream().use { factory.generateCertificate(it) } as X509Certificate

            val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                setCertificateEntry("homehub", cert)
            }
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                init(keyStore)
            }
            val trustManager = tmf.trustManagers.firstNotNullOf { it as? X509TrustManager }
            val sslContext = SSLContext.getInstance("TLS").apply {
                init(null, tmf.trustManagers, SecureRandom())
            }
            sslContext.socketFactory to trustManager
        } catch (e: Exception) {
            null to null
        }
    }
}
