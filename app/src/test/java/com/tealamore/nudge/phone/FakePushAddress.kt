package com.tealamore.nudge.phone

/** A build without google-services.json. */
object NoPushes : PushAddress {
    override val available = false
    override fun get(): String? = null
    override fun forget() = Unit
}

class FakePushAddress(@Volatile var token: String? = "token-1") : PushAddress {
    override val available = true
    override fun get(): String? = token
    override fun forget() {
        token = null
    }
}
