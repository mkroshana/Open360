package com.open360.core.repository

import android.app.Application
import android.content.SharedPreferences
import com.open360.core.ble.Go2BleProtocol
import com.open360.core.control.CameraDeleteResult
import com.open360.core.control.CameraFileCodec
import com.open360.core.model.CameraMediaFile
import com.open360.core.protocol.CameraNotification
import com.open360.core.protocol.CameraTransportClient
import com.open360.core.protocol.LiveStreamProtocol
import com.open360.core.protocol.PacketFramer
import com.open360.core.protocol.ProtoReader
import com.open360.core.protocol.ProtoWriter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** Which link the file commands go over. A GO 3S ends the link it has when a second one is opened. */
class FootageRepositoryTest {

    private val host = "192.168.42.1"
    private val onCamera = CopyOnWriteArrayList(
        listOf("/DCIM/Camera01/IMG_20261222_100200_00_002.jpg", "/DCIM/Camera01/IMG_20261222_100100_00_001.jpg")
    )
    private val events = CopyOnWriteArrayList<String>()
    private val extras = ConcurrentHashMap<Pair<String, Int>, ByteArray>()
    private val extraStatus = ConcurrentHashMap<Pair<String, Int>, Int>()
    private var captureState = 0

    // How many more metadata writes are taken by the camera as the link they came over ends
    private var linkEndsAfterWrites = 0
    private val baseMs = 1_765_360_753_000L

    private fun metadata(firstGpsMs: Long, lengthSec: Int = 172): ByteArray = ProtoWriter()
        .string(2, "Insta360 GO 3S")
        .varint(10, lengthSec.toLong())
        .bytes(11, ByteArray(24))
        .message(26) { varint(1, 1); varint(2, 0) }
        .varint(36, firstGpsMs)
        .toByteArray()

    private fun gpsPair(firstMs: Long, lastMs: Long): ByteArray {
        val a = Go2BleProtocol.buildGpsRecord(firstMs, 6.9, 79.9, 10.0, 90.0, 20.0)
        val b = Go2BleProtocol.buildGpsRecord(lastMs, 6.9, 79.9, 10.0, 90.0, 20.0)
        return a + b
    }

    /** A link to a camera that lists and deletes its files, noting what is done with it. */
    private inner class FakeLink(private val name: String) : CameraTransportClient {
        override var onStreamPacket: ((LiveStreamProtocol.StreamPacket) -> Unit)? = null
        override val notifications: SharedFlow<CameraNotification> = MutableSharedFlow()
        override val isConnected: SharedFlow<Boolean> = MutableSharedFlow()

        private var ended = false

        override suspend fun connect(scope: CoroutineScope) {
            events += "$name opened"
        }

        override suspend fun request(messageCode: Int, protobufBytes: ByteArray, timeoutMs: Long): PacketFramer.Message? {
            if (ended) return null
            var status = 200
            val body = when (messageCode) {
                Go2BleProtocol.CMD_GET_FILE_LIST -> {
                    events += "$name lists"
                    ProtoWriter().also { list -> onCamera.forEach { list.string(1, it) } }.toByteArray()
                }
                CameraFileCodec.CMD_DELETE_FILES -> {
                    events += "$name deletes"
                    val paths = ProtoReader.all(ProtoReader.parse(protobufBytes)!!, 1).map { String(it.bytes) }
                    onCamera.removeAll(paths.toSet())
                    ByteArray(0)
                }
                CameraFileCodec.CMD_GET_FILE_EXTRA -> {
                    val fields = ProtoReader.parse(protobufBytes)!!
                    val path = ProtoReader.first(fields, 1)!!.bytes.toString(Charsets.UTF_8)
                    val type = ProtoReader.first(fields, 2)!!.numeric.toInt()
                    events += "$name getExtra($type:${path.substringAfterLast('/')})"
                    val forced = extraStatus[path to type]
                    val data = extras[path to type]
                    when {
                        forced != null -> { status = forced; ByteArray(0) }
                        data != null -> data
                        else -> { status = 500; ByteArray(0) }
                    }
                }
                CameraFileCodec.CMD_SET_FILE_EXTRA -> {
                    val fields = ProtoReader.parse(protobufBytes)!!
                    val path = ProtoReader.first(fields, 1)!!.bytes.toString(Charsets.UTF_8)
                    val type = ProtoReader.first(fields, 2)!!.numeric.toInt()
                    val data = ProtoReader.first(fields, 3)!!.bytes
                    events += "$name setExtra($type:${path.substringAfterLast('/')})"
                    extras[path to type] = data.copyOf()
                    if (linkEndsAfterWrites > 0) {
                        linkEndsAfterWrites--
                        ended = true
                        return null
                    }
                    ByteArray(0)
                }
                Go2BleProtocol.CMD_GET_CURRENT_CAPTURE_STATUS -> {
                    events += "$name captureStatus"
                    ProtoWriter().message(1) { varint(1, captureState.toLong()) }.toByteArray()
                }
                else -> error("command $messageCode is not expected")
            }
            return PacketFramer.Message(status, 1, body)
        }

        override suspend fun sendCommand(messageCode: Int, sequenceNumber: Int, protobufBytes: ByteArray) = Unit

        override fun disconnect() {
            events += "$name closed"
        }
    }

    private fun repository(
        directLink: CameraTransportClient?,
        checked: CheckedGpsClips = CheckedGpsClips(Application())
    ) = FootageRepository(Application(), openLink = { _, _ -> FakeLink("own link") }, checkedGpsClips = checked).also {
        it.awaitFilePort = { events += "Live View closed" }
        it.directLink = { hostIp -> directLink.takeIf { hostIp == host } }
    }

    @Test
    fun directControlsLinkIsUsedAndLeftOpen() = runBlocking {
        val repository = repository(FakeLink("direct link"))
        val listed = repository.fetchCameraFiles(host).getOrThrow()
        assertEquals(listOf("IMG_20261222_100200_00_002.jpg", "IMG_20261222_100100_00_001.jpg"), listed.map { it.name })
        assertEquals(listOf("Live View closed", "direct link lists"), events)

        events.clear()
        val deleted = repository.deleteCameraFiles(listed.take(1), host)
        assertEquals(CameraDeleteResult.Checked(listed.first().cameraPaths, emptyList()), deleted)
        assertEquals(listOf("Live View closed", "direct link deletes", "direct link lists"), events)
    }

    @Test
    fun withoutDirectControlALinkIsOpenedAndClosedAgain() = runBlocking {
        val repository = repository(directLink = null)
        assertEquals(2, repository.fetchCameraFiles(host).getOrThrow().size)
        assertEquals(listOf("Live View closed", "own link opened", "own link lists", "own link closed"), events)
    }

    @Test
    fun gpsStartChecksRunInShortSessionsAndRememberCheckedClips() = runBlocking {
        val checked = CheckedGpsClips(Application())
        val lastMs = baseMs + 172_000L
        val clips = (1..7).map { n ->
            val name = "PRO_VID_20261222_10%02d00_00_%03d.mp4".format(n, n)
            val path = "/DCIM/Camera01/$name"
            extras[path to 1] = metadata(if (n == 2) lastMs + 100L else baseMs + 900L)
            extras[path to 7] = gpsPair(baseMs, lastMs)
            CameraMediaFile(name = name, fileUrl = "http://$host$path", cameraPaths = listOf(path))
        }
        val repo = repository(directLink = null, checked = checked)
        val corrected = ArrayList<String>()
        repo.checkGpsStarts(clips, host) { corrected += it.name }

        assertEquals(listOf(clips[1].name), corrected)
        // 7 clips checked in 3 short sessions (3 + 3 + 1)
        assertEquals(3, events.count { it == "own link opened" })
        assertEquals(3, events.count { it == "own link closed" })
        clips.forEach { assertTrue(checked.contains(it.name)) }

        // Second pass skips all checked clips without opening a link
        events.clear()
        repo.checkGpsStarts(clips, host) { error("already checked") }
        assertTrue(events.isEmpty())

        // Reading a list that no longer has clip 1 forgets clip 1
        onCamera.clear()
        onCamera.addAll(clips.drop(1).map { it.cameraPaths.first() })
        repo.fetchCameraFiles(host).getOrThrow()
        assertFalse(checked.contains(clips.first().name))
        assertTrue(checked.contains(clips[1].name))
    }

    @Test
    fun gpsStartCheckUsesDirectLinkAndLeavesItOpen() = runBlocking {
        val checked = CheckedGpsClips(Application())
        val lastMs = baseMs + 172_000L
        val name = "PRO_VID_20261222_100100_00_001.mp4"
        val path = "/DCIM/Camera01/$name"
        extras[path to 1] = metadata(lastMs + 100L)
        extras[path to 7] = gpsPair(baseMs, lastMs)
        val file = CameraMediaFile(name = name, fileUrl = "http://$host$path", cameraPaths = listOf(path))

        val repo = repository(directLink = FakeLink("direct link"), checked = checked)
        val corrected = ArrayList<String>()
        repo.checkGpsStarts(listOf(file), host) { corrected += it.name }

        assertEquals(listOf(name), corrected)
        assertEquals(baseMs + 900L, ProtoReader.first(ProtoReader.parse(extras[path to 1]!!)!!, 36)!!.numeric)
        assertTrue(events.none { "own link" in it })
        assertTrue(events.none { "closed" in it && "direct link" in it })
    }

    @Test
    fun stillBeingWrittenClipIsRetriedNextTime() = runBlocking {
        val checked = CheckedGpsClips(Application())
        val lastMs = baseMs + 172_000L
        val name = "VID_20261222_100100_00_001.mp4"
        val path = "/DCIM/Camera01/$name"
        extraStatus[path to 1] = 500
        val file = CameraMediaFile(name = name, fileUrl = "http://$host$path", cameraPaths = listOf(path))
        val repo = repository(directLink = null, checked = checked)

        val corrected = ArrayList<String>()
        repo.checkGpsStarts(listOf(file), host) { corrected += it.name }
        assertTrue(corrected.isEmpty())
        assertFalse(checked.contains(name))

        // Now the clip finishes writing
        extraStatus.remove(path to 1)
        extras[path to 1] = metadata(lastMs + 100L)
        extras[path to 7] = gpsPair(baseMs, lastMs)
        repo.checkGpsStarts(listOf(file), host) { corrected += it.name }
        assertEquals(listOf(name), corrected)
        assertTrue(checked.contains(name))
    }

    /** An app whose preferences last, for one started again. */
    private class AppWithPreferences : Application() {
        private val sets = HashMap<String?, Set<String>?>()

        private val editor: SharedPreferences.Editor = standIn { method, args ->
            if (method == "putStringSet") {
                @Suppress("UNCHECKED_CAST")
                sets[args[0] as String?] = args[1] as Set<String>?
            }
            editor
        }
        private val preferences: SharedPreferences = standIn { method, args ->
            when (method) {
                "getStringSet" -> sets[args[0]]
                "edit" -> editor
                else -> error("$method is not expected")
            }
        }

        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = preferences

        private inline fun <reified T> standIn(noinline answer: (String, List<Any?>) -> Any?): T =
            Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
                answer(method.name, args.orEmpty().toList()).takeUnless { method.returnType == Void.TYPE }
            } as T
    }

    @Test
    fun aCorrectionThatCouldNotBeReadBackIsToldOfOnceItIsSeen() = runBlocking {
        val app = AppWithPreferences()
        val lastMs = baseMs + 172_000L
        val clips = (1..4).map { n ->
            val name = "PRO_VID_20261222_10010${n}_00_00$n.mp4"
            val path = "/DCIM/Camera01/$name"
            extras[path to 1] = metadata(lastMs + 100L)
            extras[path to 7] = gpsPair(baseMs, lastMs)
            CameraMediaFile(name = name, fileUrl = "http://$host$path", cameraPaths = listOf(path))
        }
        fun startOf(clip: CameraMediaFile) =
            ProtoReader.first(ProtoReader.parse(extras[clip.cameraPaths[0] to 1]!!)!!, 36)!!.numeric
        val corrected = ArrayList<String>()

        // The link ends once the camera has the first clip's write: the pass goes on over a new one
        var checked = CheckedGpsClips(app)
        linkEndsAfterWrites = 1
        repository(directLink = null, checked = checked).checkGpsStarts(clips.take(2), host) { corrected += it.name }
        assertEquals(baseMs + 900L, startOf(clips[0]))
        assertEquals("not known to have been corrected yet", listOf(clips[1].name), corrected)
        assertFalse(checked.contains(clips[0].name))

        // It is told of once it is found right, also when the app has been started again meanwhile
        checked = CheckedGpsClips(app)
        assertTrue(checked.contains(clips[1].name))
        val repo = repository(directLink = null, checked = checked)
        repo.checkGpsStarts(clips.take(3), host) { corrected += it.name }
        assertEquals(listOf(clips[1].name, clips[0].name, clips[2].name), corrected)
        assertTrue(checked.contains(clips[0].name))

        // The last is downloaded before it is found right, which forgets it: that copy has the right start
        linkEndsAfterWrites = 1
        repo.checkGpsStarts(clips, host) { corrected += it.name }
        assertEquals(baseMs + 900L, startOf(clips[3]))
        assertFalse(checked.contains(clips[3].name))
        assertTrue(checked.forgetUnconfirmed(clips[3].name))
        repo.checkGpsStarts(clips, host) { corrected += it.name }
        assertTrue(checked.contains(clips[3].name))
        assertEquals("the first three, each told of once", 3, corrected.size)
    }

    @Test
    fun aDownloadThatEndsWhileItsClipIsToldOfWaits() {
        val name = "PRO_VID_20261222_100100_00_001.mp4"
        val checked = CheckedGpsClips(Application())
        checked.settleUnconfirmed(name) { error("not one of them") }

        checked.rememberUnconfirmed(name)
        // What a download does just before its copy shows on the phone
        val ending = Thread { checked.forgetUnconfirmed(name) }
        var told = false
        checked.settleUnconfirmed(name) {
            ending.start()
            ending.join(200)
            assertTrue(ending.isAlive)
            told = true
        }
        assertTrue(told)
        ending.join(5_000)
        assertFalse(ending.isAlive)
    }

    @Test
    fun preDownloadCheckFixesClipAndSkipsWhenLiveViewBusy() = runBlocking {
        val checked = CheckedGpsClips(Application())
        val lastMs = baseMs + 172_000L
        val name = "PRO_VID_20261222_100100_00_001.mp4"
        val path = "/DCIM/Camera01/$name"
        extras[path to 1] = metadata(lastMs + 100L)
        extras[path to 7] = gpsPair(baseMs, lastMs)
        val file = CameraMediaFile(name = name, fileUrl = "http://$host$path", cameraPaths = listOf(path))

        val repo = repository(directLink = null, checked = checked)
        // Busy via isFilePortBusy -> skips at once without opening a link
        repo.isFilePortBusy = { true }
        val corrected = ArrayList<String>()
        repo.checkClipGpsStartBeforeDownload(file, host) { corrected += it.name }
        assertTrue(corrected.isEmpty())
        assertTrue(events.isEmpty())

        // Busy via suspending awaitFilePort -> skips without opening a link
        repo.isFilePortBusy = { false }
        repo.awaitFilePort = { CompletableDeferred<Unit>().await() }
        repo.checkClipGpsStartBeforeDownload(file, host) { corrected += it.name }
        assertTrue(corrected.isEmpty())
        assertTrue(events.isEmpty())

        // Free -> corrects before download
        repo.awaitFilePort = {}
        repo.checkClipGpsStartBeforeDownload(file, host) { corrected += it.name }
        assertEquals(listOf(name), corrected)
        assertEquals(baseMs + 900L, ProtoReader.first(ProtoReader.parse(extras[path to 1]!!)!!, 36)!!.numeric)
    }
}
