package com.litv.tv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** LocalProxySecurity 的纯 JVM 单测：URL 解析、host 白名单、重定向与私网地址防护。 */
class LocalProxySecurityTest {

    private val allowed = setOf("example.com", "*.cdn.example.com")

    @Test
    fun parseHttpUrl_onlyAllowsPlainHttpAndHttps() {
        val parsed = LocalProxySecurity.parseHttpUrl("HTTPS://Example.COM:8443/live/a.m3u8?k=1")
        assertNotNull(parsed)
        val p = parsed!!
        assertEquals("https", p.scheme)
        assertEquals("example.com", p.host)
        assertEquals(8443, p.port)
        assertEquals("1", p.original.substringAfterLast('='))

        assertNull(LocalProxySecurity.parseHttpUrl("file:///data/data/com.litv.tv/files/epg.xml"))
        assertNull(LocalProxySecurity.parseHttpUrl("javascript:alert(1)"))
        assertNull(LocalProxySecurity.parseHttpUrl("data:text/plain,abc"))
        assertNull(LocalProxySecurity.parseHttpUrl("ftp://example.com/a"))
        assertNull(LocalProxySecurity.parseHttpUrl("http://user:pass@example.com/a"))
        assertNull(LocalProxySecurity.parseHttpUrl("http://example.com\\@127.0.0.1/a"))
        assertNull(LocalProxySecurity.parseHttpUrl("http://example.com:0/a"))
        assertNull(LocalProxySecurity.parseHttpUrl("http://example.com:70000/a"))
        assertNull(LocalProxySecurity.parseHttpUrl("http:///no-host"))
        assertNull(LocalProxySecurity.parseHttpUrl("http://example.com/\u0000"))
    }

    @Test
    fun hostAllowed_matchesExactAndWildcardWithoutSuffixTricks() {
        assertTrue(LocalProxySecurity.hostAllowed("example.com", allowed))
        assertTrue(LocalProxySecurity.hostAllowed("EXAMPLE.COM.", allowed))
        assertTrue(LocalProxySecurity.hostAllowed("cdn.example.com", allowed))
        assertTrue(LocalProxySecurity.hostAllowed("a.b.cdn.example.com", allowed))
        assertTrue(LocalProxySecurity.hostAllowed("cctv.cn", LocalProxySecurity.CCTV_ALLOWED_HOSTS))
        assertTrue(LocalProxySecurity.hostAllowed("live.cctv.com", LocalProxySecurity.CCTV_ALLOWED_HOSTS))
        assertTrue(LocalProxySecurity.hostAllowed("a.b.cntv.cn", LocalProxySecurity.CCTV_ALLOWED_HOSTS))

        assertFalse(LocalProxySecurity.hostAllowed("evilcctv.cn", LocalProxySecurity.CCTV_ALLOWED_HOSTS))
        assertFalse(LocalProxySecurity.hostAllowed("cctv.cn.evil.com", LocalProxySecurity.CCTV_ALLOWED_HOSTS))
        assertFalse(LocalProxySecurity.hostAllowed("example.com.evil.com", allowed))
        assertFalse(LocalProxySecurity.hostAllowed("notexample.com", allowed))
        assertFalse(LocalProxySecurity.hostAllowed("", allowed))
        assertFalse(LocalProxySecurity.hostAllowed("cdn.example.com", emptySet()))
    }

    @Test
    fun validateHttpUrl_rejectsInternalAndUnlistedTargets() {
        assertNotNull(LocalProxySecurity.validateHttpUrl("https://cdn.example.com/live.m3u8", allowed))
        assertNull(LocalProxySecurity.validateHttpUrl("http://127.0.0.1:8080/a", allowed))
        assertNull(LocalProxySecurity.validateHttpUrl("http://10.0.0.5/a", allowed))
        assertNull(LocalProxySecurity.validateHttpUrl("http://192.168.1.1/a", allowed))
        assertNull(LocalProxySecurity.validateHttpUrl("http://example.com.evil.com/a", allowed))
        assertNull(LocalProxySecurity.validateHttpUrl("file:///etc/passwd", allowed))
        assertNull(LocalProxySecurity.validateHttpUrl("https://example.com:bad/a", allowed))
    }

    @Test
    fun resolveRedirect_resolvesRelativeButRejectsDangerousLocation() {
        val base = "https://example.com/live/index.m3u8?t=1"
        assertEquals(
            "https://example.com/live/next.m3u8",
            LocalProxySecurity.resolveRedirect(base, "next.m3u8"),
        )
        assertEquals(
            "https://cdn.example.com/other.m3u8?x=1",
            LocalProxySecurity.resolveRedirect(base, "//cdn.example.com/other.m3u8?x=1"),
        )
        assertNull(LocalProxySecurity.resolveRedirect(base, "file:///etc/passwd"))
        assertNull(LocalProxySecurity.resolveRedirect(base, "javascript:alert(1)"))
        assertNull(LocalProxySecurity.resolveRedirect(base, "//user@example.com/x"))
        assertNull(LocalProxySecurity.resolveRedirect(base, "   "))
        assertNull(LocalProxySecurity.resolveRedirect(base, "http://example.com/\r\nX: y"))
    }

    @Test
    fun isPublicMediaHost_blocksPrivateLoopbackAndLocalNames() {
        assertFalse(LocalProxySecurity.isPublicMediaHost("localhost"))
        assertFalse(LocalProxySecurity.isPublicMediaHost("foo.localhost"))
        assertFalse(LocalProxySecurity.isPublicMediaHost("nas.local"))
        assertFalse(LocalProxySecurity.isPublicMediaHost("litv.internal"))
        assertFalse(LocalProxySecurity.isPublicMediaHost("router"))
        assertFalse(LocalProxySecurity.isPublicMediaHost("0.0.0.0"))
        assertFalse(LocalProxySecurity.isPublicMediaHost("127.0.0.1"))
        assertFalse(LocalProxySecurity.isPublicMediaHost("10.2.3.4"))
        assertFalse(LocalProxySecurity.isPublicMediaHost("100.64.0.1"))
        assertFalse(LocalProxySecurity.isPublicMediaHost("169.254.1.1"))
        assertFalse(LocalProxySecurity.isPublicMediaHost("172.16.0.1"))
        assertFalse(LocalProxySecurity.isPublicMediaHost("192.168.0.1"))
        assertTrue(LocalProxySecurity.isPublicMediaHost("8.8.8.8"))
        assertTrue(LocalProxySecurity.isPublicMediaHost("203.0.114.10"))
    }

    @Test
    fun secretComparisonAndGeneration_areStableAndRandom() {
        val a = LocalProxySecurity.newSecret()
        val b = LocalProxySecurity.newSecret()
        assertEquals(32, a.length)
        assertTrue(a != b)
        assertTrue(a.all { it.isLetterOrDigit() || it == '-' || it == '_' })
        assertTrue(LocalProxySecurity.secretEquals(a, a))
        assertFalse(LocalProxySecurity.secretEquals(a, b))
        assertFalse(LocalProxySecurity.secretEquals(null, a))
    }

    @Test
    fun referencedUrls_collectsMediaAndTagUris() {
        val playlist = """
            #EXTM3U
            #EXT-X-KEY:METHOD=AES-128,URI="keys/k.bin"
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:5.0,
            seg-1.ts
            #EXTINF:5.0,
            https://other.example/seg-2.ts
        """.trimIndent()
        val urls = LocalProxySecurity.referencedUrls(playlist, "https://example.com/live/index.m3u8")
        assertTrue("https://example.com/live/keys/k.bin" in urls)
        assertTrue("https://example.com/live/init.mp4" in urls)
        assertTrue("https://example.com/live/seg-1.ts" in urls)
        assertTrue("https://other.example/seg-2.ts" in urls)
    }
}
