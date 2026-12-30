package me.happin.kmp.shared

class Greeting {
    fun greet(): String = "Hello from KMP shared (${platformName()})"
}

expect fun platformName(): String