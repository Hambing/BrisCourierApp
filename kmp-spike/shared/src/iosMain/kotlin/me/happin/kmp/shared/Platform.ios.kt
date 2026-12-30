package me.happin.kmp.shared

import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin

actual fun platformName(): String = "iOS"

internal actual fun createHttpClient(): HttpClient = HttpClient(Darwin)