package com.sammyi57.pdftools

import org.junit.Assert.assertEquals
import org.junit.Test
import org.opencv.core.Point

// What people type, and the corners of a photographed page.
class InputTest {
  @Test
  fun numbersAndRangesInAnyScript() {
    assertEquals("1.5", asNumber("1,5"))
    assertEquals("1.5", asNumber("١٫٥"))
    assertEquals("1-3, 5", asRanges("١-٣، ٥"))
    assertEquals("1-3,5", asRanges("1–3，5"))
  }

  @Test
  fun searchIgnoresTurkishDots() {
    assertEquals(searchKey("imzala"), searchKey("İmzala"))
    assertEquals("invoice.pdf", searchKey("INVOICE.pdf"))
  }

  @Test
  fun cornersOfAPageLyingDiagonally() {
    val page = listOf(0.0 to 0.0, 70.7 to 56.6, -20.0 to 136.6, -100.0 to 80.0).map { Point(it.first, it.second) }
    val sorted = PageDetector.order(page.toTypedArray())
    assertEquals(page.toSet(), sorted.toSet())
    assertEquals(Point(-100.0, 80.0), sorted[0])
    val straight = arrayOf(Point(0.0, 0.0), Point(10.0, 0.0), Point(10.0, 20.0), Point(0.0, 20.0))
    assertEquals(straight.toList(), PageDetector.order(straight.reversedArray()).toList())
  }
}
