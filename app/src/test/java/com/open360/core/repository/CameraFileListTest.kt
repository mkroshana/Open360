package com.open360.core.repository

import com.open360.core.model.CameraMediaFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraFileListTest {

    private val base = "http://192.168.42.1"

    @Test
    fun testClipsTakeTheirLowResolutionCopyAsPreview() {
        // The start of a GO 3S file list, newest first
        val files = CameraFileList.toMediaFiles(
            listOf(
                "/DCIM/Camera01/PRO_LRV_20261015_181505_01_095.lrv",
                "/DCIM/Camera01/PRO_VID_20261015_181505_00_095.mp4",
                "/DCIM/Camera01/LRV_20261012_163049_01_066.lrv",
                "/DCIM/Camera01/VID_20261012_163049_00_066.mp4",
                "/DCIM/Camera01/IMG_20261010_202841_00_001.jpg"
            ),
            base
        )

        assertEquals(
            listOf("PRO_VID_20261015_181505_00_095.mp4", "VID_20261012_163049_00_066.mp4", "IMG_20261010_202841_00_001.jpg"),
            files.map { it.name }
        )

        val pro = files[0]
        assertEquals("http://192.168.42.1/DCIM/Camera01/PRO_VID_20261015_181505_00_095.mp4", pro.fileUrl)
        assertEquals("http://192.168.42.1/DCIM/Camera01/PRO_LRV_20261015_181505_01_095.lrv", pro.previewUrl)
        assertEquals("2026-10-15 18:15:05", pro.dateTime)
        assertEquals("15 Oct 2026, 18:15", pro.displayDateTime)
        // Not on the phone yet, so the low-resolution copy is what plays
        assertEquals(pro.previewUrl, pro.streamUri)
        assertTrue(pro.isVideo)
        assertEquals("PRO_VID_20261015_181505_00_095", pro.baseNameWithoutExtension)
        // What deleting the clip from the camera removes: the clip and its copy
        assertEquals(
            listOf("/DCIM/Camera01/PRO_VID_20261015_181505_00_095.mp4", "/DCIM/Camera01/PRO_LRV_20261015_181505_01_095.lrv"),
            pro.cameraPaths
        )

        assertEquals("http://192.168.42.1/DCIM/Camera01/LRV_20261012_163049_01_066.lrv", files[1].previewUrl)

        val photo = files[2]
        assertFalse(photo.isVideo)
        assertNull(photo.previewUrl)
        assertEquals(listOf("/DCIM/Camera01/IMG_20261010_202841_00_001.jpg"), photo.cameraPaths)
        assertEquals("2026-10-10 20:28:41", photo.dateTime)
    }

    @Test
    fun testAnEntryWithoutAPathOfItsOwnIsLeftOut() {
        // As while the first clip is being recorded
        val clips = listOf("/DCIM/Camera01/VID_20261227_115203_00_261.mp4", "/DCIM/Camera01/VID_20261227_115136_00_260.mp4")
        val nameless = listOf("", "/", "/DCIM/Camera01/", "/DCIM/Camera01/ ", "/DCIM/Camera01/\u0000\u0000")
        // What was in the camera's memory: seen on 2026-12-27 much like the first, and what else it could be
        val leftover = listOf("_1551.994_0.218\uFFFD\uFFFD\uFFFDfC", "_1551.994_0.218", "/DCIM/Camera01/\u0001\u0002.mp4", clips[0], clips[1], clips[1].drop(1))
        for (entry in nameless + leftover) {
            val files = CameraFileList.toMediaFiles(listOf(clips[0], entry, clips[1]), base)
            assertEquals(listOf("VID_20261227_115203_00_261.mp4", "VID_20261227_115136_00_260.mp4"), files.map { it.name })
            assertNull(files[0].previewUrl)
            assertEquals(listOf(clips[0]), files[0].cameraPaths)
        }
    }

    @Test
    fun testCopiesWithoutTheirClipAndOtherNamesAreKept() {
        val files = CameraFileList.toMediaFiles(
            listOf(
                // A PRO copy does not go with a clip that is not PRO
                "/DCIM/Camera01/PRO_LRV_20261012_163049_01_066.lrv",
                "/DCIM/Camera01/VID_20261012_163049_00_066.mp4",
                "/DCIM/Camera01/notes.txt",
                // The same name in another folder is another file
                "/DCIM/Camera02/notes.txt",
                "/DCIM/Camera01/Été 1.INSV"
            ),
            base
        )

        assertEquals(
            listOf("PRO_LRV_20261012_163049_01_066.lrv", "VID_20261012_163049_00_066.mp4", "notes.txt", "notes.txt", "Été 1.INSV"),
            files.map { it.name }
        )
        assertTrue(files[0].isVideo)
        assertNull(files[1].previewUrl)
        assertFalse(files[2].isVideo)
        assertEquals("", files[2].dateTime)
        assertNull(files[2].displayDateTime)
        // A clip without a copy plays in full
        assertEquals(files[1].fileUrl, files[1].streamUri)
    }

    @Test
    fun testParseDateTimeFromNameAndEpochDisplayDateTime() {
        assertEquals("2026-10-15 18:15:05", CameraFileList.parseDateTimeFromName("PRO_VID_20261015_181505_00_095.mp4"))
        assertEquals("2026-10-10 20:28:41", CameraFileList.parseDateTimeFromName("IMG_20261010_202841_00_001.jpg"))
        assertNull(CameraFileList.parseDateTimeFromName("notes.txt"))
        val epochFile = CameraMediaFile(name = "clip.mp4", fileUrl = "content://x", dateTime = "1760552105")
        assertNotNull(epochFile.displayDateTime)
    }
}
