package com.github.damontecres.wholphin.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerOriginTest {
    private val server = "http://192.168.1.10:8096"

    @Test
    fun `Same server matches`() {
        assertTrue(isSameOrigin("http://192.168.1.10:8096/Items/abc/Images/Primary", server))
        assertTrue(isSameOrigin("http://192.168.1.10:8096", "$server/"))
    }

    @Test
    fun `Host is case insensitive`() {
        assertTrue(isSameOrigin("https://Jellyfin.Example.com/Items", "https://jellyfin.example.com"))
    }

    @Test
    fun `Default port is the same as an explicit default port`() {
        assertTrue(isSameOrigin("https://jellyfin.example.com:443/Items", "https://jellyfin.example.com"))
    }

    @Test
    fun `Other hosts do not match`() {
        assertFalse(isSameOrigin("https://image.tmdb.org/t/p/w500/poster.jpg", server))
        assertFalse(isSameOrigin("http://iptv.example.net:8080/live/1.ts", server))
        assertFalse(isSameOrigin("http://192.168.1.10.evil.example/Items", server))
    }

    @Test
    fun `Different scheme or port does not match`() {
        assertFalse(isSameOrigin("https://192.168.1.10:8096/Items", server))
        assertFalse(isSameOrigin("http://192.168.1.10:8920/Items", server))
    }

    @Test
    fun `Missing or invalid input does not match`() {
        assertFalse(isSameOrigin("http://192.168.1.10:8096/Items", null))
        assertFalse(isSameOrigin("http://192.168.1.10:8096/Items", "not a url"))
        assertFalse(isSameOrigin(null as String?, server))
    }
}
