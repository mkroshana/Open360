package com.open360.ui.footage

import com.open360.core.control.CameraDeleteResult
import com.open360.core.model.CameraMediaFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraFileActionsTest {

    private fun clip(n: Int, imported: Boolean = false, video: Boolean = true) = CameraMediaFile(
        name = if (video) "VID_$n.mp4" else "IMG_$n.jpg",
        fileUrl = "http://cam/$n",
        isVideo = video,
        isImported = imported,
        cameraPaths = if (video) listOf("/DCIM/VID_$n.mp4", "/DCIM/LRV_$n.lrv") else listOf("/DCIM/IMG_$n.jpg")
    )

    private val mixed = listOf(clip(1), clip(2, video = false), clip(3), clip(4, video = false))

    @Test
    fun aDownloadThatHasEndedIsMarkedAndPlaysFromThePhone() {
        val onPhone = "content://media/external/downloads/7"
        val marked = CameraFileActions.withDownloaded(mixed, mapOf("http://cam/3" to onPhone))
        assertEquals(listOf(false, false, true, false), marked.map { it.isImported })
        assertEquals(onPhone, marked[2].streamUri)
        assertEquals("the others are left as they are", mixed - mixed[2], marked - marked[2])
        assertEquals(emptyList<CameraMediaFile>(), CameraFileActions.toDownload(marked, setOf("http://cam/3")))
    }

    @Test
    fun aDownloadNoLongerListedIsNotAddedBack() {
        assertEquals(mixed, CameraFileActions.withDownloaded(mixed, mapOf("http://cam/9" to "content://media/external/downloads/7")))
        assertEquals(mixed, CameraFileActions.withDownloaded(mixed, emptyMap()))
    }

    @Test
    fun shownFiltersByKind() {
        assertEquals(mixed, CameraFileActions.shown(mixed, CameraFileFilter.ALL))
        assertEquals(listOf("VID_1.mp4", "VID_3.mp4"), CameraFileActions.shown(mixed, CameraFileFilter.VIDEOS).map { it.name })
        assertEquals(listOf("IMG_2.jpg", "IMG_4.jpg"), CameraFileActions.shown(mixed, CameraFileFilter.PHOTOS).map { it.name })
    }

    @Test
    fun anotherFilterStartsAtItsFirstFile() {
        val all = ListTop(CameraFileFilter.ALL, "http://cam/9")
        val videos = ListTop(CameraFileFilter.VIDEOS, "http://cam/6")
        assertEquals(true, CameraFileActions.goesToTop(all, videos, isAtTop = true))
        assertEquals(true, CameraFileActions.goesToTop(videos, all, isAtTop = true))
        assertEquals("also from further down", true, CameraFileActions.goesToTop(videos, all, isAtTop = false))
        assertEquals(true, CameraFileActions.goesToTop(all, ListTop(CameraFileFilter.PHOTOS, null), isAtTop = true))
    }

    @Test
    fun aNewFileIsShownUnlessTheListHasBeenScrolled() {
        val before = ListTop(CameraFileFilter.ALL, "http://cam/9")
        val now = ListTop(CameraFileFilter.ALL, "http://cam/10")
        assertEquals(true, CameraFileActions.goesToTop(before, now, isAtTop = true))
        assertEquals(false, CameraFileActions.goesToTop(before, now, isAtTop = false))
        assertEquals("nothing new", false, CameraFileActions.goesToTop(before, before, isAtTop = true))
    }

    @Test
    fun aReadingTakesDownOnlyWhatAReadingSaid() {
        val refused = "The camera refused to delete (status 500)"
        val unreached = "Could not reach camera"
        assertEquals("a refused delete's message stays", refused, CameraFileActions.messageAfterReading(refused, null, null, true))
        assertEquals(refused, CameraFileActions.messageAfterReading(refused, unreached, null, true))
        assertNull("one that works takes down the last one's", CameraFileActions.messageAfterReading(unreached, unreached, null, true))
        assertNull(CameraFileActions.messageAfterReading(null, unreached, null, true))
    }

    @Test
    fun aReadingThatFailsSaysSoUnlessAnotherMessageIsUp() {
        val refused = "The camera refused to delete (status 500)"
        assertEquals("not reached", CameraFileActions.messageAfterReading(null, null, "not reached", true))
        assertEquals("not reached again", CameraFileActions.messageAfterReading("not reached", "not reached", "not reached again", true))
        assertEquals(refused, CameraFileActions.messageAfterReading(refused, null, "not reached", true))
    }

    @Test
    fun withNoFilesListedOnlyTheReadingIsSpokenOf() {
        assertNull(CameraFileActions.messageAfterReading("Import failed", null, null, false))
        assertEquals("not reached", CameraFileActions.messageAfterReading("Import failed", null, "not reached", false))
    }

    @Test
    fun toDownloadKeepsListOrderAndSkipsImported() {
        val files = listOf(clip(1), clip(2, imported = true), clip(3), clip(4))
        val picked = CameraFileActions.toDownload(files, setOf("http://cam/4", "http://cam/2", "http://cam/1"))
        assertEquals(listOf("VID_1.mp4", "VID_4.mp4"), picked.map { it.name })
        assertEquals(emptyList<CameraMediaFile>(), CameraFileActions.toDownload(files, emptySet()))
    }

    @Test
    fun aFileDownloadedSinceItWasPickedCountsAsDownloaded() {
        val picked = listOf(clip(1), clip(2))
        val listed = listOf(clip(3), clip(2), clip(1, imported = true))
        assertEquals(listOf(clip(1, imported = true), clip(2)), CameraFileActions.asListed(picked, listed))
        assertEquals("one the camera no longer lists stays as it was", listOf(clip(4)), CameraFileActions.asListed(listOf(clip(4)), listed))
        assertEquals(
            "Remove VID_1.mp4 from the camera's card? This cannot be undone.",
            CameraFileActions.deleteQuestion(CameraFileActions.asListed(listOf(clip(1)), listed))
        )
    }

    @Test
    fun deleteQuestionForOneFile() {
        assertEquals(
            "Remove VID_1.mp4 from the camera's card? This cannot be undone.",
            CameraFileActions.deleteQuestion(listOf(clip(1, imported = true)))
        )
        assertEquals(
            "Remove VID_1.mp4 from the camera's card? This cannot be undone. It is not downloaded to this phone.",
            CameraFileActions.deleteQuestion(listOf(clip(1)))
        )
    }

    @Test
    fun deleteQuestionForSeveralFiles() {
        val all = listOf(clip(1, true), clip(2, true), clip(3, true))
        assertEquals(
            "Remove 3 files from the camera's card? This cannot be undone.",
            CameraFileActions.deleteQuestion(all)
        )
        assertEquals(
            "Remove 3 files from the camera's card? This cannot be undone. 2 of them are not downloaded to this phone.",
            CameraFileActions.deleteQuestion(listOf(clip(1, true), clip(2), clip(3)))
        )
        assertEquals(
            "Remove 3 files from the camera's card? This cannot be undone. 1 of them is not downloaded to this phone.",
            CameraFileActions.deleteQuestion(listOf(clip(1, true), clip(2, true), clip(3)))
        )
        assertEquals(
            "Remove 2 files from the camera's card? This cannot be undone. None of them are downloaded to this phone.",
            CameraFileActions.deleteQuestion(listOf(clip(1), clip(2)))
        )
    }

    @Test
    fun outcomeWhenEverythingIsGone() {
        val files = listOf(clip(1), clip(2), clip(3))
        val removed = files.flatMap { it.cameraPaths }
        val outcome = CameraFileActions.deleteOutcome(files, CameraDeleteResult.Checked(removed, emptyList()))
        assertEquals("Deleted 3 files from the camera", outcome.notice)
        assertNull(outcome.error)
        val single = CameraFileActions.deleteOutcome(listOf(clip(1)), CameraDeleteResult.Checked(clip(1).cameraPaths, emptyList()))
        assertEquals("Deleted VID_1.mp4 from the camera", single.notice)
    }

    @Test
    fun outcomeWhenCameraKeepsSome() {
        val files = listOf(clip(1), clip(2), clip(3))
        val result = CameraDeleteResult.Checked(
            removed = clip(1).cameraPaths + clip(3).cameraPaths,
            remaining = clip(2).cameraPaths
        )
        val outcome = CameraFileActions.deleteOutcome(files, result)
        assertNull(outcome.notice)
        assertEquals("The camera kept 1 of 3 files: VID_2.mp4", outcome.error)
    }

    @Test
    fun anEntryWithOnlyOneOfItsPathsGoneCountsAsKept() {
        val files = listOf(clip(1), clip(2))
        val result = CameraDeleteResult.Checked(
            removed = clip(1).cameraPaths + clip(2).cameraPaths.first(),
            remaining = clip(2).cameraPaths.drop(1)
        )
        assertEquals("The camera kept 1 of 2 files: VID_2.mp4", CameraFileActions.deleteOutcome(files, result).error)
    }

    @Test
    fun outcomeNamesAtMostThreeFiles() {
        val files = (1..6).map { clip(it) }
        val outcome = CameraFileActions.deleteOutcome(files, CameraDeleteResult.Checked(emptyList(), files.flatMap { it.cameraPaths }))
        assertEquals("The camera kept 6 of 6 files: VID_1.mp4, VID_2.mp4, VID_3.mp4 and 3 more", outcome.error)
    }

    @Test
    fun outcomeForRefusedNoAnswerAndUnconfirmed() {
        val files = listOf(clip(1))
        assertEquals(
            "The camera refused to delete (status 500)",
            CameraFileActions.deleteOutcome(files, CameraDeleteResult.Refused(500)).error
        )
        assertEquals(
            "The camera did not answer. Check the list to see what was deleted.",
            CameraFileActions.deleteOutcome(files, CameraDeleteResult.NoAnswer).error
        )
        val unconfirmed = CameraFileActions.deleteOutcome(files, CameraDeleteResult.Unconfirmed)
        assertEquals("The camera took the delete, but its file list could not be read to confirm it.", unconfirmed.notice)
        assertNull(unconfirmed.error)
    }

    @Test
    fun gpsStartCorrectedNoticeWording() {
        assertNull(CameraFileActions.gpsStartCorrectedNotice(emptyMap()))
        assertEquals(
            "Corrected the GPS start time of PRO_VID_20261222_100100_00_001.mp4. The camera had saved a wrong one.",
            CameraFileActions.gpsStartCorrectedNotice(mapOf("PRO_VID_20261222_100100_00_001.mp4" to false))
        )
        assertEquals(
            "Corrected the GPS start time of PRO_VID_20261222_100100_00_001.mp4. The camera had saved a wrong one. The copy on this phone still has the wrong one: delete it under Downloaded, then download the clip again.",
            CameraFileActions.gpsStartCorrectedNotice(mapOf("PRO_VID_20261222_100100_00_001.mp4" to true))
        )
        assertEquals(
            "Corrected the GPS start time of 2 clips. The camera had saved wrong ones.",
            CameraFileActions.gpsStartCorrectedNotice(mapOf("a.mp4" to false, "b.mp4" to false))
        )
        assertEquals(
            "Corrected the GPS start time of 2 clips. The camera had saved wrong ones. The copy on this phone still has the wrong one: delete it under Downloaded, then download the clip again.",
            CameraFileActions.gpsStartCorrectedNotice(mapOf("a.mp4" to true, "b.mp4" to false))
        )
        assertEquals(
            "Corrected the GPS start time of 2 clips. The camera had saved wrong ones. The copies on this phone still have the wrong ones: delete them under Downloaded, then download the clips again.",
            CameraFileActions.gpsStartCorrectedNotice(mapOf("a.mp4" to true, "b.mp4" to true))
        )
    }

    @Test
    fun aCopyBeingSavedIsNotOneFromBeforeTheCorrection() {
        val checked = clip(1)
        val nowOnPhone = listOf(clip(1, imported = true), clip(3))
        assertTrue(CameraFileActions.hasWrongCopy(checked, nowOnPhone, saving = emptySet()))
        assertTrue(CameraFileActions.hasWrongCopy(checked, nowOnPhone, saving = setOf("VID_3.mp4")))
        // Android 8 and 9 show it as if it were whole
        assertFalse(CameraFileActions.hasWrongCopy(checked, nowOnPhone, saving = setOf("VID_1.mp4")))
        assertFalse(CameraFileActions.hasWrongCopy(checked, listOf(clip(1)), saving = emptySet()))
        assertTrue("as it was when no longer listed", CameraFileActions.hasWrongCopy(clip(1, imported = true), emptyList(), emptySet()))
    }

    @Test
    fun aCorrectedClipNoLongerOnTheCameraIsNotToldOf() {
        // Its copy on the phone may be the only one, and the notice asks for that to be deleted
        val corrected = mapOf("VID_1.mp4" to true, "VID_3.mp4" to true)
        val left = CameraFileActions.correctedAfterReading(corrected, listOf(clip(3, imported = true)))
        assertEquals(mapOf("VID_3.mp4" to true), left)
        assertEquals(emptyMap<String, Boolean>(), CameraFileActions.correctedAfterReading(corrected, emptyList()))
    }

    @Test
    fun aCopyDeletedFromThePhoneIsNoLongerAWrongOne() {
        val corrected = mapOf("VID_1.mp4" to true, "VID_3.mp4" to false)
        val same = CameraFileActions.correctedAfterReading(corrected, listOf(clip(1, imported = true), clip(3, imported = true)))
        assertEquals("one downloaded after the correction is right", corrected, same)

        val deleted = CameraFileActions.correctedAfterReading(same, listOf(clip(1), clip(3, imported = true)))
        assertEquals(mapOf("VID_1.mp4" to false, "VID_3.mp4" to false), deleted)
        // And stays so once the clip has been downloaded again
        assertEquals(deleted, CameraFileActions.correctedAfterReading(deleted, listOf(clip(1, imported = true), clip(3, imported = true))))
    }

    @Test
    fun aCopyDeletedWithTheCameraOutOfReachIsNoLongerAWrongOne() {
        val corrected = mapOf("VID_1.mp4" to true, "VID_2.mp4" to true, "VID_3.mp4" to false)
        val left = CameraFileActions.correctedAfterReadingPhone(corrected, listOf(clip(2), clip(3)))
        assertEquals(mapOf("VID_1.mp4" to false, "VID_2.mp4" to true, "VID_3.mp4" to false), left)
    }

    @Test
    fun shownNoticeShowsDeleteNoticeFirstThenGpsCorrectionInEitherOrder() {
        val deleteNotice = "Deleted VID_1.mp4 from the camera"
        val correction = mapOf("PRO_VID_2.mp4" to false)
        val correctionNotice = CameraFileActions.gpsStartCorrectedNotice(correction)!!

        // Delete notice first, then correction arrives -> delete shown first, then correction after dismiss
        var state = FootageUiState(notice = deleteNotice)
        state = state.copy(gpsStartCorrected = state.gpsStartCorrected + correction)
        assertEquals(deleteNotice, state.shownNotice)
        state = if (state.notice != null) state.copy(notice = null) else state.copy(gpsStartCorrected = emptyMap())
        assertEquals(correctionNotice, state.shownNotice)
        state = if (state.notice != null) state.copy(notice = null) else state.copy(gpsStartCorrected = emptyMap())
        assertNull(state.shownNotice)

        // Correction first, then delete arrives -> delete shown first, then correction returns after dismiss
        var other = FootageUiState(gpsStartCorrected = correction)
        assertEquals(correctionNotice, other.shownNotice)
        other = other.copy(notice = deleteNotice)
        assertEquals(deleteNotice, other.shownNotice)
        other = if (other.notice != null) other.copy(notice = null) else other.copy(gpsStartCorrected = emptyMap())
        assertEquals(correctionNotice, other.shownNotice)
        other = if (other.notice != null) other.copy(notice = null) else other.copy(gpsStartCorrected = emptyMap())
        assertNull(other.shownNotice)
    }
}
