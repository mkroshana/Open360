package com.open360.core.firmware

import com.open360.core.model.Insta360CameraModel
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException

/**
 * One firmware release as Insta360 lists it for a camera: its version, as Insta360 numbers
 * firmware (a GO 3S reports the same number as its update package, option 110), the versions of
 * the parts it holds by Insta360's own names (for a GO 3S: camera, cameraBle, box1, box2 and
 * boxBle), and the release notes as plain text.
 */
data class FirmwareRelease(
    val version: String,
    val parts: Map<String, String> = emptyMap(),
    val notes: String = "",
    val releasedAtMs: Long? = null,
    val downloadUrl: String? = null,
    val sizeBytes: Long? = null
)

/** How the camera's firmware stands against the newest one listed. */
enum class FirmwareVerdict {
    UP_TO_DATE,
    UPDATE_AVAILABLE,
    NEWER_THAN_LISTED
}

sealed interface FirmwareCheckResult {
    /** The newest release listed, and how the camera's own version compares when it is known. */
    data class Listed(val latest: FirmwareRelease, val verdict: FirmwareVerdict?) : FirmwareCheckResult

    /** Insta360 lists no firmware for the camera. */
    data object NothingListed : FirmwareCheckResult

    data class Failed(val reason: String) : FirmwareCheckResult
}

/**
 * Insta360's public list of firmware releases, the one its download pages are filled from
 * (www.insta360.com/download/insta360-go3s). A request names the product and nothing else: no
 * account, no serial number and nothing about the phone goes with it.
 *
 * The app itself uses only [downloadPage], which it opens in the browser. Nothing in the app
 * calls [check]: the privacy policy says Open360 makes no internet requests, and asking
 * Insta360 from inside the app would change that, which is the owner's decision. Until then
 * [check] is run only by FirmwareListingLiveTest.
 *
 * Read for the GO 3S on 2026-12-10: seven releases from 1.0.47 to 1.3.59, the last holding
 * camera v9.0.59, cameraBle v8.0.4.11, box1 v9.0.37, box2 v0.7.0 and boxBle v8.0.4.6. The keys of
 * the other cameras were read from the same service that day; none of them has been compared
 * with a camera.
 */
object FirmwareListing {

    private const val SERVICE = "https://service-g.insta360.com/app-service/app/appDownload/getApp"

    /** The listing's key and the download page's name for each camera. */
    private val products: Map<Insta360CameraModel, Pair<String, String>> = mapOf(
        Insta360CameraModel.GO_3S to ("go3s_firmware" to "insta360-go3s"),
        Insta360CameraModel.GO_ULTRA to ("goultra_firmware" to "insta360-goultra"),
        Insta360CameraModel.GO_3 to ("go3_firmware" to "insta360-go3"),
        Insta360CameraModel.GO_2 to ("go2_firmware" to "insta360-go2"),
        Insta360CameraModel.X5 to ("x5_firmware" to "insta360-x5"),
        Insta360CameraModel.X6 to ("x6_firmware" to "insta360-x6"),
        Insta360CameraModel.X4_AIR to ("x4air_firmware" to "insta360-x4air"),
        Insta360CameraModel.X4 to ("x4_firmware" to "insta360-x4"),
        Insta360CameraModel.X3 to ("x3_firmware" to "insta360-x3"),
        Insta360CameraModel.ONE_X2 to ("onex2_firmware" to "insta360-onex2"),
        Insta360CameraModel.ONE_X to ("onex_firmware" to "insta360-onex"),
        Insta360CameraModel.ONE_RS to ("oners_firmware" to "insta360-oners"),
        Insta360CameraModel.ONE_R to ("oner_firmware" to "insta360-oner"),
        Insta360CameraModel.ACE_PRO_3 to ("acepro3_firmware" to "insta360-acepro3"),
        Insta360CameraModel.ACE_PRO_2 to ("acepro2_firmware" to "insta360-acepro2"),
        Insta360CameraModel.ACE_PRO to ("acepro_firmware" to "insta360-acepro"),
        Insta360CameraModel.ACE to ("ace_firmware" to "insta360-ace"),
        Insta360CameraModel.SPHERE to ("sphere_firmware" to "insta360-sphere"),
        Insta360CameraModel.LUNA_ULTRA to ("z03_firmware" to "insta360-lunaultra"),
        Insta360CameraModel.LUNA_PRO to ("z05_firmware" to "insta360-lunapro")
    )

    /** The address of the camera's list, or null for a camera Insta360 lists nothing for. */
    fun url(model: Insta360CameraModel): String? =
        products[model]?.let { "$SERVICE?key=${it.first}&X-Language=en-us" }

    /** Insta360's own page for the camera's downloads, where the firmware file and its steps are. */
    fun downloadPage(model: Insta360CameraModel): String? =
        products[model]?.let { "https://www.insta360.com/download/${it.second}" }

    /**
     * The releases in a reply, oldest first, leaving out test builds and ones not shown on
     * Insta360's site. A reply that is not the expected list gives none.
     */
    fun parse(json: String): List<FirmwareRelease> {
        val items = try {
            JSONObject(json).optJSONObject("data")?.optJSONObject("app")?.optJSONArray("items")
        } catch (e: Exception) {
            null
        } ?: return emptyList()
        val releases = ArrayList<FirmwareRelease>()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val version = item.optString("version").trim()
            if (version.isEmpty() || numbers(version).isEmpty()) continue
            if (item.optBoolean("is_test") || !item.optBoolean("website_visible", true)) continue
            val channel = item.optJSONArray("channels")?.optJSONObject(0)
            releases += FirmwareRelease(
                version = version,
                parts = parts(item.optString("extraVersion")),
                notes = plainText(item.optString("description")),
                releasedAtMs = item.optLong("release_time").takeIf { it > 0 }
                    ?: item.optLong("update_time").takeIf { it > 0 },
                downloadUrl = channel?.optString("download_url")?.takeIf { it.startsWith("https://") },
                sizeBytes = channel?.optLong("file_size")?.takeIf { it > 0 }
            )
        }
        return releases.sortedWith { a, b -> compare(a.version, b.version) }
    }

    /** The parts of a release, given as JSON in a string; none when there are none. */
    private fun parts(extraVersion: String): Map<String, String> {
        if (extraVersion.isBlank()) return emptyMap()
        return try {
            val json = JSONObject(extraVersion)
            json.keys().asSequence().associateWith { json.optString(it) }.filterValues { it.isNotBlank() }
        } catch (e: Exception) {
            emptyMap()
        }
    }

    /**
     * Compares two versions number by number, whatever stands before the first digit ("v1.3.59"
     * and "1.3.59" are the same) and with a missing number counting as 0.
     */
    fun compare(a: String, b: String): Int {
        val x = numbers(a)
        val y = numbers(b)
        for (i in 0 until maxOf(x.size, y.size)) {
            val difference = (x.getOrNull(i) ?: 0L).compareTo(y.getOrNull(i) ?: 0L)
            if (difference != 0) return difference
        }
        return 0
    }

    private fun numbers(version: String): List<Long> =
        Regex("\\d+").findAll(version).mapNotNull { it.value.toLongOrNull() }.toList()

    /** How [installed], the camera's own version, stands against the newest of [releases]. */
    fun verdict(installed: String?, latest: FirmwareRelease): FirmwareVerdict? {
        if (installed.isNullOrBlank() || numbers(installed).isEmpty()) return null
        val difference = compare(installed, latest.version)
        return when {
            difference < 0 -> FirmwareVerdict.UPDATE_AVAILABLE
            difference > 0 -> FirmwareVerdict.NEWER_THAN_LISTED
            else -> FirmwareVerdict.UP_TO_DATE
        }
    }

    /** Release notes as lines of plain text: paragraphs and breaks become lines, tags go. */
    fun plainText(html: String): String =
        html.replace(Regex("(?i)</p>|<br\\s*/?>|</li>"), "\n")
            .replace(Regex("<[^>]+>"), "")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#x27;", "'")
            .replace("&#39;", "'")
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")

    /**
     * Asks Insta360 for the camera's releases over [client] and compares the newest with
     * [installed]. Blocking: call it off the main thread.
     */
    fun check(client: OkHttpClient, model: Insta360CameraModel, installed: String?): FirmwareCheckResult {
        val url = url(model) ?: return FirmwareCheckResult.NothingListed
        val body = try {
            client.newCall(Request.Builder().url(url).header("Accept", "application/json").build()).execute().use { response ->
                if (!response.isSuccessful) return FirmwareCheckResult.Failed("Insta360 answered ${response.code}.")
                response.body?.string().orEmpty()
            }
        } catch (e: IOException) {
            return FirmwareCheckResult.Failed("Insta360 could not be reached.")
        }
        val latest = parse(body).lastOrNull() ?: return FirmwareCheckResult.NothingListed
        return FirmwareCheckResult.Listed(latest, verdict(installed, latest))
    }
}
