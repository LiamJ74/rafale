package com.liam.rafale

import org.junit.Assert.assertEquals
import org.junit.Test

class NameTest {
    @Test fun names() {
        val gh = "https://release-assets.githubusercontent.com/github-production-release-asset/1/09b31c63-01c0?X-Amz=1&response-content-disposition=attachment%3B%20filename%3DDextop.apk&x=2"
        assertEquals("Dextop.apk", nameFromUrl(gh))
        assertEquals("09b31c63-01c0", urlSegment(gh))
        assertEquals("a b.zip", nameFromUrl("https://x.org/dl/a%20b.zip?t=1"))
        assertEquals("é.txt", filenameFrom("attachment; filename*=UTF-8''%C3%A9.txt"))
    }
}
