package com.open360.core.firmware

import com.open360.core.model.Insta360CameraModel
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.util.concurrent.TimeUnit

class FirmwareListingTest {

    // Shaped as Insta360's reply for the GO 3S on 2026-12-10, cut down to three releases
    private val reply = """
        {"code":0,"data":{"app":{"deviceType":"go3s","key":"go3s_firmware","main_name":"Insta360 GO 3S Firmware","items":[
          {"version":"1.3.59","is_test":false,"website_visible":true,"release_time":1778746344000,"update_time":1777364189000,
           "extraVersion":"{\"box1\":\"v9.0.37\",\"box2\":\"v0.7.0\",\"cameraBle\":\"v8.0.4.11\",\"camera\":\"v9.0.59\",\"boxBle\":\"v8.0.4.6\"}",
           "description":"<p>1. Works with the Retro Viewfinder.</p>\n<p>2.  Quick startup &amp; more.</p>",
           "channels":[{"download_url":"https://file.insta360.com/static/abc/Insta360GO3SFW.pkg","file_size":113017969,"file_md5":"c594"}]},
          {"version":"1.0.80","is_test":false,"website_visible":true,"update_time":1754464485000,"extraVersion":"","description":"Improved stability.","channels":[]},
          {"version":"1.2.3","is_test":false,"website_visible":true,"extraVersion":"not json","description":"","channels":[{"download_url":"ftp://elsewhere/x.pkg"}]},
          {"version":"1.4.0","is_test":true,"website_visible":true,"description":"A test build"},
          {"version":"1.5.0","is_test":false,"website_visible":false,"description":"Not shown on the site"},
          {"version":"","description":"No version"}
        ]}}}
    """.trimIndent()

    @Test
    fun releasesAreReadOldestFirstWithoutTestOrHiddenOnes() {
        val releases = FirmwareListing.parse(reply)
        assertEquals(listOf("1.0.80", "1.2.3", "1.3.59"), releases.map { it.version })

        val latest = releases.last()
        assertEquals("v9.0.59", latest.parts["camera"])
        assertEquals("v8.0.4.11", latest.parts["cameraBle"])
        assertEquals(setOf("box1", "box2", "cameraBle", "camera", "boxBle"), latest.parts.keys)
        assertEquals("1. Works with the Retro Viewfinder.\n2.  Quick startup & more.", latest.notes)
        assertEquals(1778746344000, latest.releasedAtMs)
        assertEquals("https://file.insta360.com/static/abc/Insta360GO3SFW.pkg", latest.downloadUrl)
        assertEquals(113017969L, latest.sizeBytes)
    }

    @Test
    fun whatAReleaseLeavesOutIsLeftOut() {
        val releases = FirmwareListing.parse(reply)
        val old = releases.first()
        assertTrue(old.parts.isEmpty())
        assertEquals(1754464485000, old.releasedAtMs)
        assertNull(old.downloadUrl)
        assertNull(old.sizeBytes)

        // Parts that are not JSON give none, and only an https address counts as a download
        val middle = releases[1]
        assertTrue(middle.parts.isEmpty())
        assertNull(middle.downloadUrl)
        assertNull(middle.releasedAtMs)
    }

    @Test
    fun aReplyThatIsNotAListGivesNoReleases() {
        assertTrue(FirmwareListing.parse("").isEmpty())
        assertTrue(FirmwareListing.parse("<html>Bad Gateway</html>").isEmpty())
        assertTrue(FirmwareListing.parse("""{"code":-1,"msg":"Bad Request"}""").isEmpty())
        assertTrue(FirmwareListing.parse("""{"code":0,"data":{"app":{"items":[]}}}""").isEmpty())
    }

    @Test
    fun versionsAreComparedNumberByNumber() {
        assertEquals(0, FirmwareListing.compare("v1.3.59", "1.3.59"))
        assertTrue(FirmwareListing.compare("1.3.59", "1.3.60") < 0)
        assertTrue(FirmwareListing.compare("1.10.0", "1.9.21") > 0)
        assertTrue(FirmwareListing.compare("1.3", "1.3.1") < 0)
        assertEquals(0, FirmwareListing.compare("1.3", "1.3.0"))
        assertTrue(FirmwareListing.compare("v8.0.4.11", "v8.0.4.9") > 0)
    }

    @Test
    fun theCamerasVersionIsJudgedAgainstTheNewestListed() {
        val latest = FirmwareRelease("1.3.59")
        assertEquals(FirmwareVerdict.UP_TO_DATE, FirmwareListing.verdict("v1.3.59", latest))
        assertEquals(FirmwareVerdict.UPDATE_AVAILABLE, FirmwareListing.verdict("v1.3.52", latest))
        assertEquals(FirmwareVerdict.NEWER_THAN_LISTED, FirmwareListing.verdict("v1.4.2", latest))
        assertNull(FirmwareListing.verdict(null, latest))
        assertNull(FirmwareListing.verdict("  ", latest))
        assertNull(FirmwareListing.verdict("unknown", latest))
    }

    @Test
    fun everyCameraHasAListAndAPageOfItsOwn() {
        val urls = Insta360CameraModel.entries.map { FirmwareListing.url(it) }
        val pages = Insta360CameraModel.entries.map { FirmwareListing.downloadPage(it) }
        assertTrue(urls.all { it != null })
        assertEquals(urls.size, urls.toSet().size)
        assertEquals(pages.size, pages.toSet().size)
        assertEquals("https://www.insta360.com/download/insta360-go3s", FirmwareListing.downloadPage(Insta360CameraModel.GO_3S))
        assertTrue(FirmwareListing.url(Insta360CameraModel.GO_3S)!!.endsWith("?key=go3s_firmware&X-Language=en-us"))
    }

    /**
     * Asks Insta360's real service, from the PC. Skipped unless OPEN360_LIVE_FIRMWARE is 1. The
     * GO 3S held firmware 1.3.59 when this was written, the newest listed then.
     */
    @Test
    fun theRealListIsReadForEveryCamera() {
        Assume.assumeTrue(System.getenv("OPEN360_LIVE_FIRMWARE") == "1")
        val client = OkHttpClient.Builder().callTimeout(30, TimeUnit.SECONDS).build()

        val go3s = FirmwareListing.check(client, Insta360CameraModel.GO_3S, "v1.3.59")
        println("GO 3S: $go3s".take(400))
        assertTrue(go3s is FirmwareCheckResult.Listed)
        go3s as FirmwareCheckResult.Listed
        assertTrue(FirmwareListing.compare(go3s.latest.version, "1.3.59") >= 0)
        assertNotNull(go3s.verdict)
        assertTrue(go3s.latest.parts.containsKey("camera"))
        assertTrue(go3s.latest.notes.isNotEmpty())

        for (model in Insta360CameraModel.entries) {
            val result = FirmwareListing.check(client, model, null)
            val line = when (result) {
                is FirmwareCheckResult.Listed -> "${result.latest.version} ${result.latest.parts}"
                else -> result.toString()
            }
            println("${model.name}: $line")
            assertTrue("${model.name}: $result", result is FirmwareCheckResult.Listed)
            Thread.sleep(500)
        }
    }
}
