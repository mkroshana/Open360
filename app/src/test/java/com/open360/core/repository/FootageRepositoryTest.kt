package com.open360.core.repository

import android.app.Application
import com.open360.core.ble.Go2BleProtocol
import com.open360.core.control.CameraDeleteResult
import com.open360.core.control.CameraFileCodec
import com.open360.core.protocol.CameraNotification
import com.open360.core.protocol.CameraTransportClient
import com.open360.core.protocol.LiveStreamProtocol
import com.open360.core.protocol.PacketFramer
import com.open360.core.protocol.ProtoReader
import com.open360.core.protocol.ProtoWriter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** Which link the file commands go over. A GO 3S ends the link it has when a second one is opened. */
class FootageRepositoryTest {

    private val host = "192.168.42.1"
    private val onCamera = CopyOnWriteArrayList(
        listOf("/DCIM/Camera01/IMG_20261222_100200_00_002.jpg", "/DCIM/Camera01/IMG_20261222_100100_00_001.jpg")
    )
    private val events = CopyOnWriteArrayList<String>()

    /** A link to a camera that lists and deletes its files, noting what is done with it. */
    private inner class FakeLink(private val name: String) : CameraTransportClient {
        override var onStreamPacket: ((LiveStreamProtocol.StreamPacket) -> Unit)? = null
        override val notifications: SharedFlow<CameraNotification> = MutableSharedFlow()
        override val isConnected: SharedFlow<Boolean> = MutableSharedFlow()

        override suspend fun connect(scope: CoroutineScope) {
            events += "$name opened"
        }

        override suspend fun request(messageCode: Int, protobufBytes: ByteArray, timeoutMs: Long): PacketFramer.Message {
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
                else -> error("command $messageCode is not expected")
            }
            return PacketFramer.Message(200, 1, body)
        }

        override suspend fun sendCommand(messageCode: Int, sequenceNumber: Int, protobufBytes: ByteArray) = Unit

        override fun disconnect() {
            events += "$name closed"
        }
    }

    private fun repository(directLink: CameraTransportClient?) =
        FootageRepository(Application(), openLink = { _, _ -> FakeLink("own link") }).also {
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
}
