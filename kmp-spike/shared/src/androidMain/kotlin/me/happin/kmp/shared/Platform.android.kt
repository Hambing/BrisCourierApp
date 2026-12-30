package me.happin.kmp.shared

import io.ktor.client.HttpClient
import io.ktor.client.engine.android.Android

actual fun platformName(): String = "Android ${android.os.Build.VERSION.SDK_INT}"

internal actual fun createHttpClient(): HttpClient = HttpClient(Android)
