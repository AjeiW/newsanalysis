package cn.newsanalysis.brief

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class UpdateTest {
    private val manifest = """{"versionCode":10,"versionName":"1.0","minSupportedVersion":1,
        "fileSize":3,"downloadUrl":"/api/v1/app/brief-10.apk","changelog":["更新"],
        "sha256":"ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"}"""

    @Test fun releaseAndMinimum() {
        val release = parseRelease(manifest)
        assertEquals("• 更新", release.changes)
        assertFalse(release.required)
        assertThrows(IllegalArgumentException::class.java) { parseRelease(manifest.replace(":1,", ":11,")) }
        assertThrows(IllegalArgumentException::class.java) { parseRelease(manifest.replace(":3,", ":0,")) }
    }

    @Test fun rejectForeignUrlsAndTraversal() {
        for (path in listOf("https://example.org", "/api/v1/app/..", "//host", "/api/v1/app/%2e")) {
            assertThrows(IllegalArgumentException::class.java) {
                parseRelease(manifest.replace("/api/v1/app", path))
            }
        }
    }

    @Test fun resumeOnlyAtExactBoundary() {
        assertEquals(0L, resumeOffset(200, null, 2, 5))
        assertEquals(2L, resumeOffset(206, "bytes 2-4/5", 2, 5))
        assertThrows(IllegalStateException::class.java) { resumeOffset(206, "bytes 1-4/5", 2, 5) }
        assertThrows(IllegalStateException::class.java) { resumeOffset(416, null, 2, 5) }
    }

    @Test fun cachedFileMustMatchSizeAndDigest() {
        val apk = File.createTempFile("test", ".apk")
        try {
            val release = parseRelease(manifest)
            apk.writeText("abc")
            assertTrue(validDigest(apk, release))
            apk.writeText("abd")
            assertFalse(validDigest(apk, release))
            apk.writeText("ab")
            assertFalse(validDigest(apk, release))
        } finally {
            apk.delete()
        }
    }
}
