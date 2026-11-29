package com.liam.rafale

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RulesTest {
    private fun m(h: Int, min: Int = 0) = h * 60 + min

    @Test fun slotsAcrossMidnight() {
        val night = Slot(m(23), m(7), 0)
        assertTrue(night.contains(m(23))); assertTrue(night.contains(m(0))); assertTrue(night.contains(m(6, 59)))
        assertFalse(night.contains(m(7))); assertFalse(night.contains(m(12)))
        val day = Slot(m(1), m(7), 0)
        assertTrue(day.contains(m(1))); assertFalse(day.contains(m(7))); assertFalse(day.contains(m(0, 59)))
        assertTrue(Slot(m(5), m(5), 1).contains(m(17)))     // début = fin : toute la journée
    }

    @Test fun limitAndOffPeak() {
        // 01:00–07:00 sans limite, sinon 5 Mo/s
        val s = Settings(speedLimitKBs = 5120, slots = listOf(Slot(m(1), m(7), 0)))
        assertEquals(0, limitAt(s, m(3)))
        assertEquals(5120, limitAt(s, m(12)))
        assertTrue(mayStart(s, m(12)))                       // option inactive
        val only = s.copy(offPeakOnly = true)
        assertFalse(mayStart(only, m(12))); assertTrue(mayStart(only, m(2)))
        assertTrue(mayStart(only.copy(slots = emptyList()), m(12)))
        // persistance
        val back = Settings.from(JSONObject(only.toJson().toString()))
        assertEquals(only.slots, back.slots); assertTrue(back.offPeakOnly); assertTrue(back.hashOnDone)
    }

    @Test fun expandPatterns() {
        val l = expandLinks("https://x/img[001-200].jpg")!!
        assertEquals(200, l.size)
        assertEquals("https://x/img001.jpg", l.first()); assertEquals("https://x/img200.jpg", l.last())
        assertEquals(listOf("https://x/1.jpg", "https://x/2.jpg", "https://x/3.jpg"), expandLinks("https://x/[1-3].jpg"))
        assertEquals(listOf("https://x/a/09", "https://x/a/10", "https://x/b/09", "https://x/b/10"), expandLinks("https://x/[a-b]/[09-10]"))
        // plusieurs lignes, doublons et lignes invalides ignorés, IPv6 intact
        assertEquals(listOf("https://a/1", "http://[::1]:8080/f"), expandLinks(" https://a/1 \n\nfoo\nhttps://a/1\nhttp://[::1]:8080/f"))
        assertNull(expandLinks("https://x/[1-10001]"))
        assertNull(expandLinks("https://x/[1-200]/[1-100]"))
        assertEquals(10_000, expandLinks("https://x/[1-100]/[1-100]")!!.size)
    }

    @Test fun siteRules() {
        val c411 = SiteRule("c411.org", filter = "torrent", dest = "dav", folder = "X", auto = true)
        assertTrue(c411.matches("https://c411.org/t/1.torrent", "1.torrent", null))
        assertTrue(c411.matches("https://www.c411.org/get?id=3", "film.torrent", null))
        assertFalse(c411.matches("https://evilc411.org/a.torrent", "a.torrent", null))
        assertFalse(c411.matches("https://c411.org.evil.com/a.torrent", "a.torrent", null))
        // .torrent servi par un autre domaine : le referrer compte
        assertTrue(c411.matches("https://cdn.other.net/dl/42.torrent", "42.torrent", "https://c411.org/torrents/42"))
        assertTrue(c411.matches("magnet:?xt=urn:btih:abc&dn=x", "x", "https://tracker.c411.org/"))
        // filtre torrent : un .zip du même site ne correspond pas
        assertFalse(c411.matches("https://c411.org/a.zip", "a.zip", null))
        val video = SiteRule("https://www.example.com/page", filter = Category.VIDEO.name)
        assertTrue(video.matches("https://media.example.com/v.mkv", "v.mkv", null))
        assertFalse(video.matches("https://example.com/v.pdf", "v.pdf", null))
        // première qui correspond
        val all = SiteRule("c411.org", dir = "/sdcard/Other")
        assertEquals(c411, ruleFor(listOf(c411, all), "https://c411.org/a.torrent", "a.torrent", null))
        assertEquals(all, ruleFor(listOf(c411, all), "https://c411.org/a.zip", "a.zip", null))
        assertNull(ruleFor(listOf(c411, all), "https://other.org/a.zip", "a.zip", null))
        val back = Settings.from(JSONObject(Settings(siteRules = listOf(c411, all)).toJson().toString())).siteRules
        assertEquals(listOf(c411, all), back)
    }

    @Test fun sums() {
        val f = File.createTempFile("sum", ".txt").apply { writeText("abc"); deleteOnExit() }
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", digest(f))
        assertEquals("900150983cd24fb0d6963f7d28e17f72", digest(f, "MD5"))
        assertEquals("SHA-256" to "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            parseSum("BA7816BF8F01CFEA414140DE5DAE2223B00361A396177A9CB410FF61F20015AD  file.iso"))
        assertEquals("MD5", parseSum("MD5 (f) = 900150983cd24fb0d6963f7d28e17f72")?.first)
        assertEquals("SHA-1", parseSum("a9993e364706816aba3e25717850c26c9cd0d89d")?.first)
        assertEquals("SHA-512", parseSum("a".repeat(128))?.first)
        assertNull(parseSum("pas une somme 1234"))
    }
}
