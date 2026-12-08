package com.open360.core.control

import com.open360.core.protocol.CameraTransportClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** The camera's reply to a command: its status (200 OK, 400 unknown command, 500 failed) and protobuf body. */
class CameraReply(val status: Int, val body: ByteArray) {
    val isOk: Boolean get() = status == 200
}

/** Sends a command to the camera and waits for its reply, over whichever link is up. */
interface CameraCommandChannel {
    /** The most bytes a reply's protobuf body may have on this link, or null where there is no limit. */
    val maxReplyBodyBytes: Int?

    /** Null when the link is down or no reply comes in time. */
    suspend fun request(commandCode: Int, payload: ByteArray = ByteArray(0), timeoutMs: Long = 3_000L): CameraReply?
}

/** A Wi-Fi, USB or Classic Bluetooth link, whose replies can be of any length. */
class TransportCommandChannel(private val client: CameraTransportClient) : CameraCommandChannel {
    override val maxReplyBodyBytes: Int? get() = null

    override suspend fun request(commandCode: Int, payload: ByteArray, timeoutMs: Long): CameraReply? {
        val message = try {
            client.request(commandCode, payload, timeoutMs)
        } catch (e: CancellationException) {
            // The client cancels requests still waiting when its link ends; that is no reply,
            // unless this coroutine itself was cancelled
            currentCoroutineContext().ensureActive()
            null
        } ?: return null
        return CameraReply(message.messageCode, message.body)
    }
}
