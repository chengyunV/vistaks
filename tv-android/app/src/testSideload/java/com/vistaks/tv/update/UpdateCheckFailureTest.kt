package com.vistaks.tv.update

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/** What the quiet manifest check records as its failure (ADR-0105): only a transport error is `network`. */
class UpdateCheckFailureTest {
    @Test
    fun aStatusOtherThan200IsFailedWithTheStatus() {
        assertEquals(mapOf("failure" to "failed", "httpStatus" to 404), UpdateCheckFailure.of(UpdateException(UpdateFailure.NETWORK, "HTTP 404"), 404))
        assertEquals(mapOf("failure" to "failed", "httpStatus" to 503), UpdateCheckFailure.of(UpdateException(UpdateFailure.NETWORK, "HTTP 503"), 503))
    }

    @Test
    fun aTransportErrorIsNetwork() {
        assertEquals(mapOf("failure" to "network"), UpdateCheckFailure.of(UnknownHostException("x"), null))
        assertEquals(mapOf("failure" to "network"), UpdateCheckFailure.of(SocketTimeoutException("x"), null))
        assertEquals(mapOf("failure" to "network"), UpdateCheckFailure.of(IOException("reset"), 200))
    }

    @Test
    fun anythingElseIsFailed() {
        assertEquals(mapOf("failure" to "failed"), UpdateCheckFailure.of(UpdateException(UpdateFailure.NETWORK, "no body"), 200))
        assertEquals(mapOf("failure" to "failed"), UpdateCheckFailure.of(IllegalStateException("x"), null))
    }
}
