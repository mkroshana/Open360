package com.open360.ui.footage

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RepeatedReadTest {

    private var downloaded = 0
    private var shown = -1
    private var begun = 0
    private var ended = 0

    // Counts the downloads as it begins and shows them 100 ms later, as the camera's list does
    private fun TestScope.reading() = RepeatedRead(this) {
        begun++
        val counted = downloaded
        delay(100)
        shown = counted
        ended++
    }

    @Test
    fun aDownloadEndingDuringAReadingIsShownByTheNext() = runTest {
        val list = reading()
        downloaded = 1
        list.request()
        advanceTimeBy(50)
        downloaded = 2
        list.request()
        runCurrent()
        assertEquals("one at a time", 1, begun)
        advanceUntilIdle()
        assertEquals(2, shown)
        assertEquals(2, begun)
    }

    @Test
    fun aReadingKnowsThatAnotherFollowsIt() = runTest {
        val last = mutableListOf<Boolean>()
        lateinit var list: RepeatedRead
        list = RepeatedRead(this) {
            delay(100)
            last += !list.isAskedAgain
        }
        list.request()
        advanceTimeBy(50)
        list.request()
        advanceUntilIdle()
        assertEquals("only the second has missed nothing", listOf(false, true), last)
    }

    @Test
    fun severalRequestsDuringAReadingTakeOneMore() = runTest {
        val list = reading()
        list.request()
        advanceTimeBy(20)
        repeat(4) {
            downloaded++
            list.request()
        }
        advanceUntilIdle()
        assertEquals(4, shown)
        assertEquals(2, begun)
    }

    @Test
    fun aRequestDuringTheSecondReadingTakesAThird() = runTest {
        val list = reading()
        list.request()
        advanceTimeBy(50)
        list.request()
        advanceTimeBy(100)
        assertEquals(2, begun)
        downloaded = 3
        list.request()
        advanceUntilIdle()
        assertEquals(3, shown)
        assertEquals(3, begun)
    }

    @Test
    fun aRequestAfterAReadingStartsAnother() = runTest {
        val list = reading()
        list.request()
        advanceUntilIdle()
        assertEquals(1, begun)
        downloaded = 5
        list.request()
        advanceUntilIdle()
        assertEquals(5, shown)
        assertEquals(2, begun)
    }

    @Test
    fun restartDropsTheReadingUnderWay() = runTest {
        val list = reading()
        list.request()
        advanceTimeBy(50)
        list.request()
        downloaded = 7
        list.restart()
        advanceUntilIdle()
        assertEquals(7, shown)
        assertEquals("the first never got to the end, and nothing followed the second", 1, ended)
        assertEquals(2, begun)
    }
}
