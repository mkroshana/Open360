package com.open360.core.gps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GpsSendQueueTest {

    private fun queueOf(numbers: IntRange, maxWaiting: Int = 100) =
        GpsSendQueue(maxWaiting).apply { numbers.forEach { add(byteArrayOf(it.toByte())) } }

    private fun GpsSendQueue.takeNumbers(max: Int): List<Int> = take(max).map { it.single().toInt() }

    @Test
    fun testRecordsAreTakenInTheOrderTheyWereAdded() {
        val queue = queueOf(1..6)
        assertEquals(listOf(1, 2, 3, 4), queue.takeNumbers(4))
        queue.onConfirmed()
        assertEquals(2, queue.size)
        assertEquals(listOf(5, 6), queue.takeNumbers(4))
        queue.onConfirmed()
        assertEquals(emptyList<Int>(), queue.takeNumbers(4))
    }

    @Test
    fun testAConfirmedRecordIsNotSentAgainOnTheNextLink() {
        val queue = queueOf(1..3)
        queue.take(2)
        queue.onConfirmed()
        queue.onLinkEnded()
        assertEquals(listOf(3), queue.takeNumbers(100))
    }

    @Test
    fun testAWriteThatDidNotGoOutIsTriedAgainInItsPlace() {
        val queue = queueOf(1..6)
        queue.take(4)
        queue.onNotSent()
        assertEquals(6, queue.size)
        assertEquals(listOf(1, 2, 3, 4, 5, 6), queue.takeNumbers(100))
    }

    @Test
    fun testAWriteHeldUpOnALinkThatHoldsIsNotSentTwice() {
        val queue = queueOf(1..6)
        queue.take(2)
        queue.onUnconfirmed()
        // Refused for as long as the first is held up, then taken, which shows the first got there
        queue.take(2)
        queue.onNotSent()
        assertEquals(listOf(3, 4), queue.takeNumbers(2))
        queue.onConfirmed()
        queue.onLinkEnded()
        assertEquals(listOf(5, 6), queue.takeNumbers(100))
    }

    @Test
    fun testWhatTheLinkHadNotConfirmedGoesFirstOnTheNextOne() {
        val queue = queueOf(1..8)
        queue.take(2)
        queue.onConfirmed()
        queue.take(2)
        queue.onUnconfirmed()
        // The link ends in the middle of another write
        queue.take(2)
        queue.onLinkEnded()
        assertEquals(6, queue.size)
        // The end of that write, heard only after the link's, changes nothing
        queue.onUnconfirmed()
        queue.onNotSent()
        assertEquals(listOf(3, 4, 5, 6, 7, 8), queue.takeNumbers(100))
    }

    @Test
    fun testTheOldestIsDroppedWhenTooManyWait() {
        val queue = queueOf(1..3, maxWaiting = 3)
        assertFalse(queue.add(byteArrayOf(4)))
        assertEquals(listOf(2, 3, 4), queue.takeNumbers(100))
        assertTrue(queue.add(byteArrayOf(5)))
    }

    @Test
    fun testClearDropsEverythingAlsoWhatIsBeingWritten() {
        val queue = queueOf(1..6)
        queue.take(2)
        queue.onUnconfirmed()
        queue.take(2)
        queue.clear()
        queue.onNotSent()
        queue.onLinkEnded()
        assertEquals(0, queue.size)
    }
}
