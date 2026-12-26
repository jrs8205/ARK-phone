package org.jarsi.arkphone.ui.dialpad

import org.junit.Assert.*
import org.junit.Test

class ClipboardNumberTest {
    private class FakeClip(override val needsClassification: Boolean = true) : NumberClipboard {
        var info: NumberClipInfo? = NumberClipInfo(41, plain = true, sensitive = false, phone = true)
        var body = NumberClipText("+358 (40) 123-4567")
        var reads = 0
        override fun describe() = info
        override fun read(timestamp: Long): NumberClipText? {
            reads++
            return body.takeIf { info?.timestamp == timestamp }
        }
    }

    private val source = FakeClip()
    private val offers = ClipboardOffers()

    @Test fun android12AndLaterOnlyReadOnTapAndIgnoreConsumedOrDismissedClips() {
        assertNull(offers.offer(source, empty = false))
        assertEquals(41L, offers.offer(source, true))
        assertEquals(0, source.reads)
        assertEquals("+358401234567", offers.use(source, 41))
        assertEquals(1, source.reads)
        assertNull(offers.offer(source, true))
        source.info = source.info!!.copy(timestamp = 42)
        assertEquals(42L, offers.offer(source, true))
        offers.dismiss(42)
        assertNull(offers.offer(source, true))
        assertEquals(1, source.reads)
    }

    @Test fun emptyPlainTextUnfinishedImageAndSensitiveClipsNeverRead() {
        val good = source.info!!
        for (bad in listOf(null, good.copy(phone = false), good.copy(phone = null),
            good.copy(plain = false), good.copy(sensitive = true))) {
            source.info = bad
            assertNull(offers.offer(source, true))
            assertNull(ClipboardOffers().use(source, 41))
        }
        assertEquals(0, source.reads)
    }

    @Test fun replacedClipDoesNotFillAnOlderOffer() {
        val offered = offers.offer(source, true)!!
        source.info = source.info!!.copy(timestamp = 42)
        assertNull(offers.use(source, offered))
        assertEquals(0, source.reads)
        assertEquals(42L, offers.offer(source, true))
    }

    @Test fun olderAndroidMayInspectOnlyPlainNonSensitiveNumbers() {
        val old = FakeClip(false)
        old.info = old.info!!.copy(phone = null)
        assertEquals(41L, offers.offer(old, true))
        old.body = NumberClipText("Reference 234 and order 56")
        assertNull(offers.offer(old, true))
        old.info = old.info!!.copy(sensitive = true)
        assertNull(offers.offer(old, true))
        assertEquals(2, old.reads)
    }

    @Test fun longerTextRequiresExactlyOneValidPhoneLink() {
        val text = "Order 86, call 040-123 4567 at 12"
        val phone = 15 until 27
        assertEquals("0401234567", NumberClipText(text, listOf(phone)).number())
        assertNull(NumberClipText(text).number())
        assertNull(NumberClipText(text, listOf(phone, 6..7)).number())
        assertNull(NumberClipText(text, listOf(4..200)).number())
        assertNull(NumberClipText("0401234567 0507654321", listOf(0..9, 11..20)).number())
        assertNull(NumberClipText("0401234567\n0507654321").number())
        assertNull(NumberClipText("123+456").number())
        assertNull(NumberClipText("123 / 456").number())
        assertEquals("0401234567", NumberClipText("17 0401234567", listOf(3..12)).number())
        assertNull(NumberClipText("*#06#").number())
        assertNull(NumberClipText("").number())
        assertEquals("+35840123", filterPhoneInput("+358 abc 40-123"))
    }
}
