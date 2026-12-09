package com.hongguotv.core

import okhttp3.Cookie
import okhttp3.HttpUrl
import org.junit.Assert.*
import org.junit.Test

class MemoryCookiesTest {
    private fun cookie(
        name: String,
        value: String,
        host: String,
        expiresAt: Long = System.currentTimeMillis() + 60_000,
    ) = Cookie.Builder().name(name).value(value).domain(host).path("/").expiresAt(expiresAt).build()

    @Test
    fun savedCookiesAreLoadedForLaterRequestsOnTheSameHost() {
        val jar = MemoryCookies()
        val url = HttpUrl.parse("https://hongguoduanju.com/rank/hot-drama")!!
        jar.saveFromResponse(url, listOf(cookie("ttwid", "abc", "hongguoduanju.com")))
        val loaded = jar.loadForRequest(HttpUrl.parse("https://hongguoduanju.com/rank/hot-real-drama")!!)
        assertEquals(listOf("ttwid" to "abc"), loaded.map { it.name() to it.value() })
    }

    @Test
    fun cookiesAreIsolatedPerHost() {
        val jar = MemoryCookies()
        jar.saveFromResponse(
            HttpUrl.parse("https://hongguoduanju.com/rank/hot-drama")!!,
            listOf(cookie("ttwid", "site", "hongguoduanju.com")),
        )
        assertTrue(jar.loadForRequest(HttpUrl.parse("https://api5-normal-sinfonlinea.fqnovel.com/x")!!).isEmpty())
    }

    @Test
    fun expiredCookiesAreNotSent() {
        val jar = MemoryCookies()
        val url = HttpUrl.parse("https://hongguoduanju.com/")!!
        jar.saveFromResponse(
            url,
            listOf(cookie("ttwid", "old", "hongguoduanju.com", expiresAt = System.currentTimeMillis() - 1)),
        )
        assertTrue(jar.loadForRequest(url).isEmpty())
    }

    @Test
    fun resavingTheSameNameReplacesTheOldValue() {
        val jar = MemoryCookies()
        val url = HttpUrl.parse("https://hongguoduanju.com/")!!
        jar.saveFromResponse(url, listOf(cookie("ttwid", "first", "hongguoduanju.com")))
        jar.saveFromResponse(url, listOf(cookie("ttwid", "second", "hongguoduanju.com")))
        val loaded = jar.loadForRequest(url)
        assertEquals(1, loaded.size)
        assertEquals("second", loaded.single().value())
    }
}
