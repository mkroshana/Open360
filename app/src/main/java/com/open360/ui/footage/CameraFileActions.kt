package com.open360.ui.footage

import com.open360.core.control.CameraDeleteResult
import com.open360.core.model.CameraMediaFile

/** Which of the camera's files the Camera tab lists. */
enum class CameraFileFilter(val label: String) {
    ALL("All"),
    VIDEOS("Videos"),
    PHOTOS("Photos")
}

/** What the camera's list begins with: the filter it shows and the URL of the first file under it. */
data class ListTop(val filter: CameraFileFilter, val firstFile: String?)

/** What to tell the owner after a delete: a plain notice, an error, or neither. */
data class DeleteOutcome(val notice: String?, val error: String?)

/** The decisions behind the Camera tab's file tools, kept apart from the screen so they can be tested. */
object CameraFileActions {

    private const val MAX_NAMES = 3

    /** The files the [filter] shows, in list order. */
    fun shown(files: List<CameraMediaFile>, filter: CameraFileFilter): List<CameraMediaFile> = when (filter) {
        CameraFileFilter.ALL -> files
        CameraFileFilter.VIDEOS -> files.filter { it.isVideo }
        CameraFileFilter.PHOTOS -> files.filter { !it.isVideo }
    }

    /**
     * Whether the list goes to its first file. By itself it keeps its place by file, which leaves the
     * newer files another filter shows, or a clip just recorded, out of sight above it. A list that has
     * been scrolled ([isAtTop] is false) stays where it is when a new file arrives.
     */
    fun goesToTop(before: ListTop, now: ListTop, isAtTop: Boolean): Boolean =
        before.filter != now.filter || (isAtTop && before.firstFile != now.firstFile)

    /**
     * The message to show once the camera's list has been read, or could not be. [problem] is what went
     * wrong, null when nothing did, and [earlier] what the reading before said. Any other message in
     * [shown], as of a failed download or delete, is left for the owner to read while files are listed.
     */
    fun messageAfterReading(shown: String?, earlier: String?, problem: String?, hasFiles: Boolean): String? =
        shown?.takeIf { hasFiles && it != earlier } ?: problem

    /** The selected files not yet on the phone, in list order. [selectedKeys] are file URLs. */
    fun toDownload(files: List<CameraMediaFile>, selectedKeys: Set<String>): List<CameraMediaFile> =
        files.filter { it.fileUrl in selectedKeys && !it.isImported }

    /** The [files] with those just downloaded marked so. [saved] is where each is on the phone, by file URL. */
    fun withDownloaded(files: List<CameraMediaFile>, saved: Map<String, String>): List<CameraMediaFile> =
        files.map { file -> saved[file.fileUrl]?.let { file.copy(isImported = true, contentUri = it) } ?: file }

    /** The [picked] files as the camera's list has them now: they may have been downloaded since. */
    fun asListed(picked: List<CameraMediaFile>, listed: List<CameraMediaFile>): List<CameraMediaFile> {
        val byUrl = listed.associateBy { it.fileUrl }
        return picked.map { byUrl[it.fileUrl] ?: it }
    }

    /** The confirmation shown before files are removed from the camera's card. */
    fun deleteQuestion(files: List<CameraMediaFile>): String {
        val what = if (files.size == 1) files.first().name else "${files.size} files"
        val question = "Remove $what from the camera's card? This cannot be undone."
        val notOnPhone = files.count { !it.isImported }
        val warning = when {
            notOnPhone == 0 -> null
            files.size == 1 -> "It is not downloaded to this phone."
            notOnPhone == files.size -> "None of them are downloaded to this phone."
            notOnPhone == 1 -> "1 of them is not downloaded to this phone."
            else -> "$notOnPhone of them are not downloaded to this phone."
        }
        return if (warning == null) question else "$question $warning"
    }

    /**
     * The words for what the camera did with a delete. An entry counts as deleted only when every
     * path that makes it up is among the paths the camera no longer lists.
     */
    fun deleteOutcome(files: List<CameraMediaFile>, result: CameraDeleteResult): DeleteOutcome = when (result) {
        CameraDeleteResult.NoAnswer ->
            DeleteOutcome(null, "The camera did not answer. Check the list to see what was deleted.")
        is CameraDeleteResult.Refused ->
            DeleteOutcome(null, "The camera refused to delete (status ${result.status})")
        CameraDeleteResult.Unconfirmed ->
            DeleteOutcome("The camera took the delete, but its file list could not be read to confirm it.", null)
        is CameraDeleteResult.Checked -> {
            val removed = result.removed.toHashSet()
            val kept = files.filterNot { file -> file.cameraPaths.isNotEmpty() && file.cameraPaths.all { it in removed } }
            if (kept.isEmpty()) {
                val what = if (files.size == 1) files.first().name else "${files.size} files"
                DeleteOutcome("Deleted $what from the camera", null)
            } else {
                val names = kept.take(MAX_NAMES).joinToString(", ") { it.name }
                val more = kept.size - MAX_NAMES
                val tail = if (more > 0) " and $more more" else ""
                val message = if (files.size == 1) "The camera kept $names" else "The camera kept ${kept.size} of ${files.size} files: $names$tail"
                DeleteOutcome(null, message)
            }
        }
    }

    /**
     * Whether a copy of [file] from before its correction is on the phone, going by the camera's list as
     * [listed] now. One [being saved][saving] is not: Android 8 and 9 show it from its first byte on, and
     * it has the right start.
     */
    fun hasWrongCopy(file: CameraMediaFile, listed: List<CameraMediaFile>, saving: Set<String>): Boolean =
        file.name !in saving && asListed(listOf(file), listed).first().isImported

    /**
     * The [corrected] clips, as [gpsStartCorrectedNotice] takes them, once the camera's list has been
     * read as [listed]. One the camera no longer has is left out: the notice asks for the copy on the
     * phone to be deleted and downloaded again, and it may be the only one now. A copy deleted since is
     * no longer a wrong one, and what is downloaded after that is right.
     */
    fun correctedAfterReading(corrected: Map<String, Boolean>, listed: List<CameraMediaFile>): Map<String, Boolean> {
        val onPhone = listed.associate { it.name to it.isImported }
        return corrected.filterKeys { it in onPhone }.mapValues { (name, wrongCopy) -> wrongCopy && onPhone.getValue(name) }
    }

    /** The [corrected] clips once the files [onPhone] have been read, which the camera need not be in reach for. */
    fun correctedAfterReadingPhone(corrected: Map<String, Boolean>, onPhone: List<CameraMediaFile>): Map<String, Boolean> {
        val copies = onPhone.mapTo(HashSet()) { it.baseNameWithoutExtension }
        return corrected.mapValues { (name, wrongCopy) -> wrongCopy && name.substringBeforeLast(".") in copies }
    }

    /**
     * The neutral notice shown after one or more clips had a wrong GPS start time corrected on the
     * camera. [corrected] maps each corrected clip's file name to whether a copy from before is on the phone.
     */
    fun gpsStartCorrectedNotice(corrected: Map<String, Boolean>): String? {
        if (corrected.isEmpty()) return null
        val base = if (corrected.size == 1) {
            "Corrected the GPS start time of ${corrected.keys.first()}. The camera had saved a wrong one."
        } else {
            "Corrected the GPS start time of ${corrected.size} clips. The camera had saved wrong ones."
        }
        val onPhone = corrected.values.count { it }
        val tail = when {
            onPhone == 0 -> null
            onPhone == 1 ->
                "The copy on this phone still has the wrong one: delete it under Downloaded, then download the clip again."
            else ->
                "The copies on this phone still have the wrong ones: delete them under Downloaded, then download the clips again."
        }
        return if (tail == null) base else "$base $tail"
    }
}
