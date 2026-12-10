package com.open360.core.control

import com.open360.core.ble.Go2BleProtocol
import com.open360.core.socket.CameraSocketClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test

/**
 * Lists, describes and deletes files on a real GO 3S over its Wi-Fi, from a PC joined to the
 * camera's network. It takes one photo and deletes only what that photo added to the list, then
 * puts the camera back in the mode it was in. Skipped unless OPEN360_LIVE_CAMERA is 1.
 */
class CameraFilesLiveTest {

    private fun name(path: String) = path.substringAfterLast('/')

    @Test
    fun listsDescribesAndDeletesAPhotoItTook() = runBlocking<Unit> {
        Assume.assumeTrue(System.getenv("OPEN360_LIVE_CAMERA") == "1")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val socket = CameraSocketClient("192.168.42.1", 6666)
        try {
            socket.connect(scope)
            val channel = TransportCommandChannel(socket)
            val files = CameraFileClient(channel)
            val settings = CameraSettingsClient { channel }
            val modeSpecs = listOf(CameraOptions.PHOTO_SUB_MODE, CameraOptions.VIDEO_SUB_MODE)
            val modeBefore = checkNotNull(settings.readOptions(modeSpecs)) { "the camera's mode was not read" }
            println("sub-modes at the start: " + modeBefore.entries.joinToString { "${it.key.name} = ${it.value}" })

            val before = checkNotNull(files.list()) { "the file list was not read" }
            println("files at the start: ${before.size}")

            // What the camera says about one file of each kind it already holds
            for (suffix in listOf(".mp4", ".lrv", ".jpg")) {
                val path = before.firstOrNull { it.endsWith(suffix, ignoreCase = true) } ?: continue
                val details = files.details(path)
                assertNotNull("no details for ${name(path)}", details)
                val lines = CameraFileDetailLines.lines(details, null, isVideo = suffix != ".jpg")
                println("${name(path)}: " + lines.joinToString { "${it.label} = ${it.value}" })
            }

            var added = emptyList<String>()
            try {
                val shot = channel.request(Go2BleProtocol.CMD_TAKE_PICTURE, ByteArray(0), 20_000)
                assertEquals("the photo was not taken", 200, shot?.status)
                // The new file is listed a moment after the camera answers
                for (attempt in 1..10) {
                    delay(500)
                    added = checkNotNull(files.list()) - before.toSet()
                    if (added.isNotEmpty()) break
                }
                println("the photo added: " + added.map(::name))
                assertTrue("the photo added no file", added.isNotEmpty())
                assertTrue("something other than a photo was added", added.all { name(it).startsWith("IMG_") })

                val details = files.details(added.first())
                assertNotNull("no details for the new photo", details)
                println("its details: " + CameraFileDetailLines.lines(details, null, isVideo = false).joinToString { "${it.label} = ${it.value}" })

                val result = files.delete(added)
                println("delete: $result".replace("/DCIM/Camera01/", ""))
                assertEquals(CameraDeleteResult.Checked(removed = added, remaining = emptyList()), result)
                assertEquals("the list differs from the start", before, files.list())
                added = emptyList()
            } finally {
                if (added.isNotEmpty()) println("left on the camera, delete by hand: " + added.map(::name))
                // A plain photo command puts the camera in Photo; put back the mode it was in
                val photo = (modeBefore[CameraOptions.PHOTO_SUB_MODE] as? CameraValue.Number)?.value?.toInt() ?: 100
                val video = (modeBefore[CameraOptions.VIDEO_SUB_MODE] as? CameraValue.Number)?.value?.toInt() ?: 100
                val payload = if (video != 100) Go2BleProtocol.buildSetSubModePayload(photo = false, subMode = video)
                else Go2BleProtocol.buildSetSubModePayload(photo = true, subMode = photo)
                val set = channel.request(Go2BleProtocol.CMD_SET_OPTIONS, payload)
                delay(1500)
                val modeAfter = settings.readOptions(modeSpecs)
                println("mode put back: status ${set?.status}, sub-modes now " + modeAfter?.entries?.joinToString { "${it.key.name} = ${it.value}" })
                assertEquals("the camera is not in the mode it was in", modeBefore, modeAfter)
            }
        } finally {
            socket.disconnect()
            scope.cancel()
        }
    }
}
