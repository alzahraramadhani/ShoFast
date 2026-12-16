package com.shofast.app.ui.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant

class ShoFastFormattersTest {

    @Test
    fun formatNextScheduleCountdownWibHandlesMinutesHoursTomorrowAndDueNow() {
        val now = Instant.parse("2026-12-05T12:15:00Z") // 19:15 WIB

        // 45 minutes ahead -> 20:00 WIB (Dalam 45 Menit)
        assertEquals(
            "20:00 WIB (Dalam 45 Menit)",
            ShoFastFormatters.formatNextScheduleCountdownWib("2026-12-05T13:00:00.000000Z", now),
        )

        // 2 hours 15 minutes ahead -> 21:30 WIB (Dalam 2 Jam 15 Menit)
        assertEquals(
            "21:30 WIB (Dalam 2 Jam 15 Menit)",
            ShoFastFormatters.formatNextScheduleCountdownWib("2026-12-05T14:30:00.000000Z", now),
        )

        // Past/due now -> Segera
        assertEquals(
            "19:10 WIB (Segera)",
            ShoFastFormatters.formatNextScheduleCountdownWib("2026-12-05T12:10:00.000000Z", now),
        )

        // Tomorrow -> Besok, 09:15 WIB
        assertEquals(
            "Besok, 09:15 WIB",
            ShoFastFormatters.formatNextScheduleCountdownWib("2026-12-06T02:15:00.000000Z", now),
        )
    }

    @Test
    fun formatQueueScheduleWibHandlesTodayTomorrowYesterday() {
        val now = Instant.parse("2026-12-05T05:00:00Z") // 12:00 WIB

        assertEquals(
            "Hari Ini, 20:00 WIB",
            ShoFastFormatters.formatQueueScheduleWib("2026-12-05T13:00:00.000000Z", now),
        )
        assertEquals(
            "Besok, 11:24 WIB",
            ShoFastFormatters.formatQueueScheduleWib("2026-12-06T04:24:00.000000Z", now),
        )
        assertEquals(
            "Kemarin, 16:00 WIB",
            ShoFastFormatters.formatQueueScheduleWib("2026-12-04T09:00:00.000000Z", now),
        )
    }

    @Test
    fun formatVideoSequenceDurationSizeAndMediaUrl() {
        assertEquals("Video #08", ShoFastFormatters.formatVideoSequenceLabel(8))
        assertEquals("Video #124", ShoFastFormatters.formatVideoSequenceLabel(124))
        assertEquals("0:45", ShoFastFormatters.formatDuration(45))
        assertEquals("1:05", ShoFastFormatters.formatDuration(65))
        assertEquals("0:00", ShoFastFormatters.formatDuration(-3))
        assertEquals("12.5 MB", ShoFastFormatters.formatFileSizeMb((12.5 * 1024 * 1024).toLong()))

        // Absolute ShoFast media URLs rewrite scheme://host:port to configured serverBaseUrl
        // while preserving rawPath and host-agnostic ?exp=&sig= params (fixes LAN/Tailscale localhost mismatch)
        val validSig = "a".repeat(64)
        val rewrittenVideoUrl = ShoFastFormatters.resolveMediaUrl(
            "http://localhost:8000/api/v1/videos/download/sf_0123456789abcdef?exp=1893456000&sig=$validSig",
            "http://192.168.1.10:8000/",
        )
        assertEquals(
            "http://192.168.1.10:8000/api/v1/videos/download/sf_0123456789abcdef?exp=1893456000&sig=$validSig",
            rewrittenVideoUrl,
        )
        org.junit.Assert.assertTrue(
            ClientUrlValidator.isAuthorizedSignedVideoUrl(rewrittenVideoUrl, "http://192.168.1.10:8000"),
        )

        assertEquals(
            "http://100.64.0.5:8000/api/v1/thumbnails/sf_0123456789abcdef?exp=1&sig=ab",
            ShoFastFormatters.resolveMediaUrl(
                "http://127.0.0.1:8000/api/v1/thumbnails/sf_0123456789abcdef?exp=1&sig=ab",
                "http://100.64.0.5:8000",
            ),
        )
        assertEquals(
            "http://192.168.1.10:8000/api/v1/thumbnails/sf_123?exp=1&sig=ab",
            ShoFastFormatters.resolveMediaUrl(
                "https://api.shofast.id/api/v1/thumbnails/sf_123?exp=1&sig=ab",
                "http://192.168.1.10:8000",
            ),
        )
        // Null/blank serverBaseUrl keeps absolute media URL intact
        assertEquals(
            "https://api.shofast.id/api/v1/thumbnails/sf_123?exp=1&sig=ab",
            ShoFastFormatters.resolveMediaUrl(
                "https://api.shofast.id/api/v1/thumbnails/sf_123?exp=1&sig=ab",
                null,
            ),
        )
        // External CDN URLs (e.g., Shopee product thumbnails) and non-media paths stay untouched
        assertEquals(
            "https://down-id.img.susercontent.com/file/id-11134207-7r98o-abc123",
            ShoFastFormatters.resolveMediaUrl(
                "https://down-id.img.susercontent.com/file/id-11134207-7r98o-abc123",
                "http://192.168.1.10:8000",
            ),
        )
        assertEquals(
            "https://cdn.example.com/api/v1/other/asset.jpg",
            ShoFastFormatters.resolveMediaUrl(
                "https://cdn.example.com/api/v1/other/asset.jpg",
                "http://192.168.1.10:8000",
            ),
        )
        // Security: path traversal, multi-segment, and userinfo-spoofed URLs must NEVER rewrite onto serverBaseUrl
        assertEquals(
            "https://evil.com/api/v1/thumbnails/../devices/me",
            ShoFastFormatters.resolveMediaUrl(
                "https://evil.com/api/v1/thumbnails/../devices/me",
                "http://192.168.1.10:8000",
            ),
        )
        assertEquals(
            "https://evil.com/api/v1/thumbnails/a/b",
            ShoFastFormatters.resolveMediaUrl(
                "https://evil.com/api/v1/thumbnails/a/b",
                "http://192.168.1.10:8000",
            ),
        )
        assertEquals(
            "http://attacker@localhost:8000/api/v1/thumbnails/sf_0123456789abcdef",
            ShoFastFormatters.resolveMediaUrl(
                "http://attacker@localhost:8000/api/v1/thumbnails/sf_0123456789abcdef",
                "http://192.168.1.10:8000",
            ),
        )
        // Reverse-proxy subpath preserved & accepted by ClientUrlValidator
        val subpathRewritten = ShoFastFormatters.resolveMediaUrl(
            "http://localhost:8000/api/v1/videos/download/sf_0123456789abcdef?exp=1893456000&sig=$validSig",
            "https://vps.shofast.id/shofast/",
        )
        assertEquals(
            "https://vps.shofast.id/shofast/api/v1/videos/download/sf_0123456789abcdef?exp=1893456000&sig=$validSig",
            subpathRewritten,
        )
        org.junit.Assert.assertTrue(
            ClientUrlValidator.isAuthorizedSignedVideoUrl(subpathRewritten, "https://vps.shofast.id/shofast"),
        )
        // IPv6 host preserved cleanly
        assertEquals(
            "http://[::1]:8000/api/v1/thumbnails/sf_0123456789abcdef?exp=1&sig=ab",
            ShoFastFormatters.resolveMediaUrl(
                "http://localhost:8000/api/v1/thumbnails/sf_0123456789abcdef?exp=1&sig=ab",
                "http://[::1]:8000",
            ),
        )
        // Relative backend media paths resolve against serverBaseUrl
        assertEquals(
            "http://192.168.1.10:8000/api/v1/thumbnails/sf_123?exp=1&sig=ab",
            ShoFastFormatters.resolveMediaUrl(
                "/api/v1/thumbnails/sf_123?exp=1&sig=ab",
                "http://192.168.1.10:8000/",
            ),
        )
        assertNull(ShoFastFormatters.resolveMediaUrl("  ", "http://192.168.1.10:8000"))

        // Stable thumbnail cache keys must ignore rotating exp/sig query params for offline resilience
        val k1 = ShoFastFormatters.thumbnailCacheKey(
            taskId = null,
            resolvedUrl = "http://192.168.1.10:8000/api/v1/thumbnails/sf_0123456789abcdef?exp=100&sig=aaa",
        )
        val k2 = ShoFastFormatters.thumbnailCacheKey(
            taskId = null,
            resolvedUrl = "http://192.168.1.10:8000/api/v1/thumbnails/sf_0123456789abcdef?exp=999&sig=bbb",
        )
        assertEquals("shofast_thumb_sf_0123456789abcdef", k1)
        assertEquals(k1, k2)
        assertEquals(
            "shofast_thumb_sf_explicit_task_01",
            ShoFastFormatters.thumbnailCacheKey("sf_explicit_task_01", null),
        )
    }
}
