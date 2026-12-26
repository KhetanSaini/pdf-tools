package com.sammyi57.pdftools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// How Drive's names become names on the phone. A mistake here makes a file look deleted, so sync would delete it.
class SyncNamesTest {
  @Test
  fun slashesNeverMakeFolders() {
    assertEquals("Invoice 12_05_2026.pdf", phoneName("Invoice 12/05/2026.pdf"))
    assertEquals("_", phoneName(".."))
    assertEquals("Report.pdf", phoneName("Report.pdf"))
  }

  @Test
  fun longNamesFitWithoutCutCharacters() {
    val long = fitName("हिन्दी😀".repeat(60), "pdf")
    assertTrue("$long (2).pdf".toByteArray().size <= 255)
    assertFalse(long.last().isHighSurrogate())
    assertTrue(phoneName("é".repeat(300) + ".pdf").let { it.endsWith(".pdf") && it.toByteArray().size <= 255 })
  }

  @Test
  fun sameNamedDriveFilesEachKeepAPlace() {
    val a = DriveName("a", "", "A.pdf")
    val b = DriveName("b", "", "A.pdf") // B.pdf, renamed onto A.pdf in Drive
    val linked = mapOf("A.pdf" to "a", "B.pdf" to "b")
    for (order in listOf(listOf(a, b), listOf(b, a))) {
      val paths = phonePaths(order, linked, setOf("A.pdf", "B.pdf"))
      assertEquals("A.pdf", paths["a"])
      assertEquals("A (2).pdf", paths["b"])
      // Settled: the next sync, with the file moved, asks for no further change.
      assertEquals(paths, phonePaths(order, mapOf("A.pdf" to "a", "A (2).pdf" to "b"), setOf("A.pdf", "A (2).pdf")))
    }
  }

  @Test
  fun plainRenamesAndMovesAreFollowed() {
    val paths = phonePaths(listOf(DriveName("a", "Work", "New.pdf")), mapOf("Old.pdf" to "a"), setOf("Old.pdf"))
    assertEquals(mapOf("a" to "Work/New.pdf"), paths)
  }

  @Test
  fun driveTimes() {
    assertEquals(1769860800000L, driveTime("2026-01-31T12:00:00.000Z"))
    assertEquals(0L, driveTime("nonsense"))
  }
}
