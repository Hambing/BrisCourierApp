package me.happin.kmp.shared

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText

/**
 * 最小网络探针：用 Ktor 走 HTTPS GET，验证双端共享层能正常发起网络请求。
 * Android 用 OkHttp 引擎，iOS 用 Darwin 引擎（见各平台 actual）。
 */
class ApiClient {
    private val client: HttpClient = createHttpClient()

    suspend fun fetchZen(): String = client.get(ZEN_URL).bodyAsText()

    fun close() {
        client.close()
    }

    companion object {
        const val ZEN_URL = "https://api.github.com/zen"
    }
}

internal expect fun createHttpClient(): HttpClient