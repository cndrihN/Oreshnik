package com.cndrih.oreshnik.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PreviewByteRangeParserTest {
    @Test
    fun parsesClosedOpenAndSuffixRanges() {
        assertEquals(PreviewByteRange(2, 5), PreviewByteRangeParser.parse("bytes=2-5", 10))
        assertEquals(PreviewByteRange(7, 9), PreviewByteRangeParser.parse("bytes=7-", 10))
        assertEquals(PreviewByteRange(6, 9), PreviewByteRangeParser.parse("bytes=-4", 10))
        assertEquals(PreviewByteRange(0, 9), PreviewByteRangeParser.parse("bytes=-100", 10))
    }

    @Test
    fun rejectsInvalidAndMultipartRanges() {
        assertNull(PreviewByteRangeParser.parse("items=0-1", 10))
        assertNull(PreviewByteRangeParser.parse("bytes=10-20", 10))
        assertNull(PreviewByteRangeParser.parse("bytes=5-2", 10))
        assertNull(PreviewByteRangeParser.parse("bytes=1-2,4-5", 10))
        assertNull(PreviewByteRangeParser.parse("bytes=-0", 10))
        assertNull(PreviewByteRangeParser.parse("bytes=0-1", 0))
    }
}
