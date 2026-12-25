package com.github.damontecres.wholphin.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class CrashReportRedactionTest {
    @Test
    fun `Query parameter keys are masked`() {
        assertEquals(
            "http://h:8096/Videos/x/stream?static=true&api_key=REDACTED&x=1",
            redactSecrets("http://h:8096/Videos/x/stream?static=true&api_key=abc123def&x=1"),
        )
        assertEquals("ApiKey=REDACTED access_token=REDACTED", redactSecrets("ApiKey=XYZ789 access_token=QQQ"))
    }

    @Test
    fun `Authorization header token is masked`() {
        assertEquals(
            "Authorization: MediaBrowser Token=\"REDACTED\", Device=\"tv\"",
            redactSecrets("Authorization: MediaBrowser Token=\"deadbeef\", Device=\"tv\""),
        )
    }

    @Test
    fun `JSON-escaped header token is masked`() {
        val json = """{"LOGCAT":"Authorization: MediaBrowser Client=\"W\", Token=\"deadbeef\""}"""
        val result = redactSecrets(json)
        assertFalse(result.contains("deadbeef"))
    }

    @Test
    fun `Bearer token is masked`() {
        assertEquals("Bearer REDACTED", redactSecrets("Bearer abc.def-ghi"))
    }
}
