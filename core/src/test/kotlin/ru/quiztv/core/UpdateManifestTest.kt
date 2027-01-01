package ru.quiztv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateManifestTest {
    private val sha = "a".repeat(64)
    private val valid = """
        {
          "versionCode": 10200,
          "versionName": "1.2.0",
          "apkUrl": "https://github.com/lanetsky/taproom-quiz/releases/latest/download/taproom-quiz-armeabi-v7a.apk",
          "sha256": "$sha",
          "size": 3672540,
          "notes": "Новые вопросы и пауза",
          "publishedAt": "2027-01-02T10:00:00Z"
        }
    """.trimIndent()

    @Test
    fun `parses a valid update manifest`() {
        val info = UpdateManifestCodec.parse(valid)
        assertEquals(10200, info.versionCode)
        assertEquals("1.2.0", info.versionName)
        assertTrue(info.apkUrl.startsWith("https://github.com/lanetsky/taproom-quiz/"))
        assertEquals(sha, info.sha256)
        assertEquals(3672540L, info.size)
        assertEquals("Новые вопросы и пауза", info.notes)
    }

    @Test
    fun `compares version codes monotonically`() {
        assertTrue(UpdateManifestCodec.isNewer(10100, 1))
        assertTrue(UpdateManifestCodec.isNewer(10101, 10100))
        assertFalse(UpdateManifestCodec.isNewer(10100, 10100))
        assertFalse(UpdateManifestCodec.isNewer(10100, 10200))
    }

    @Test
    fun `rejects malformed or insecure manifests`() {
        assertInvalid(valid.replace(Regex("\"versionCode\": \\d+"), "\"versionCode\": 0"))
        assertInvalid(valid.replace("\"versionName\": \"1.2.0\",", ""))
        assertInvalid(valid.replace("https://github.com", "http://github.com"))
        assertInvalid(valid.replace(sha, "abc123"))
        assertInvalid(valid.replace("\"versionCode\": 10200,", ""))
        assertInvalid("not json at all")
    }

    private fun assertInvalid(json: String) {
        try {
            UpdateManifestCodec.parse(json)
            throw AssertionError("Manifest should have been rejected")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }
}
