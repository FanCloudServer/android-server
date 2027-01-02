package com.fancloud.androidserver.core.runtime

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

object AppRuntime {
    /** Application-wide scope for short background HTTP tasks (survives translucent Activity finish). */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Shared OkHttpClient for REST calls and newBuilder() WebSocket derivation (reuses Dispatcher & ConnectionPool). */
    val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    /** Derived OkHttpClient with relaxed I/O timeouts for up to 100 MiB media / long-text transfers. */
    val mediaHttpClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}
