package com.sammyi57.pdftools

import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.common.PDStream
import com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionGoTo
import com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionURI
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotation
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationWidget
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAppearanceDictionary
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAppearanceStream
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageFitDestination
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

// What moves with a page when it's taken out of its file, and what must stay behind.
class PdfPagesTest {
  private fun PDDocument.stream(text: String) = PDStream(this).also { s -> s.createOutputStream().use { it.write(text.toByteArray()) } }

  /**
   * Four pages, each with its own marked content and every way out of it: a link to the next page (as a target and as
   * an action), a web link, and a form field whose tree leads to the fields of all the others.
   */
  private fun sample(): ByteArray = PDDocument().use { d ->
    val pages = List(4) { i -> PDPage(PDRectangle.A4).also { d.addPage(it); it.setContents(d.stream("% SECRET$i\n")) } }
    val form = COSDictionary()
    val kids = COSArray()
    form.setItem(COSName.KIDS, kids)
    pages.forEachIndexed { i, p ->
      val next = PDPageFitDestination().apply { page = pages[(i + 1) % 4] }
      val box = PDRectangle(10f, 10f, 50f, 50f)
      val link = PDAnnotationLink().apply { rectangle = box; destination = next; page = p }
      val jump = PDAnnotationLink().apply { rectangle = box; action = PDActionGoTo().apply { destination = next }; page = p }
      val web = PDAnnotationLink().apply { rectangle = box; action = PDActionURI().apply { uri = "https://example.com" } }
      val field = PDAnnotationWidget().apply {
        rectangle = box
        page = p
        appearance = PDAppearanceDictionary().apply {
          setNormalAppearance(PDAppearanceStream(d.stream("% LOOK$i\n").cosObject).apply { bBox = PDRectangle(5f, 5f) })
        }
        cosObject.setItem(COSName.PARENT, form)
      }
      kids.add(field.cosObject)
      p.annotations = listOf<PDAnnotation>(link, jump, web, field)
    }
    d.bytes()
  }

  /** The marks found in any stream of the file, whether a page shows it or not. */
  private fun marks(pdf: ByteArray): Set<String> = PDDocument.load(pdf).use { d ->
    d.document.objects.mapNotNull { it.getObject() as? COSStream }.flatMap { s ->
      Regex("(SECRET|LOOK)\\d").findAll(s.createInputStream().use { it.readBytes() }.decodeToString()).map { it.value }.toList()
    }.toSet()
  }

  private fun links(d: PDDocument, page: Int) = d.getPage(page).annotations.filterIsInstance<PDAnnotationLink>()

  @Test
  fun pagesTakenOutBringNothingElse() {
    val parts = split(sample(), "every", "")
    assertEquals(4, parts.size)
    parts.forEachIndexed { i, p -> assertEquals(setOf("SECRET$i", "LOOK$i"), marks(p.bytes)) }
    PDDocument.load(parts[0].bytes).use { d ->
      val (link, jump, web) = links(d, 0)
      assertNull(link.destination)
      assertNull(jump.action)
      assertEquals("https://example.com", (web.action as PDActionURI).uri)
    }
    val kept = organize(sample(), listOf(PageOrder(2), PageOrder(0, del = true), PageOrder(1, rot = 90)))
    assertEquals(setOf("SECRET1", "SECRET2", "LOOK1", "LOOK2"), marks(kept))
    PDDocument.load(kept).use { d ->
      assertEquals(listOf(0, 90), d.pages.map { it.rotation })
      // Page 2 of the old file is now second, and still links to page 3, now first.
      val target = (links(d, 1)[0].destination as PDPageFitDestination).page
      assertEquals(0, d.pages.indexOf(target))
      val byAction = ((links(d, 1)[1].action as PDActionGoTo).destination as PDPageFitDestination).page
      assertEquals(0, d.pages.indexOf(byAction))
    }
  }

  @Test
  fun wholeFilesKeepTheirLinks() {
    PDDocument.load(merge(listOf(Named("a", sample()), Named("b", sample())))).use { d ->
      for (i in 0 until 8) {
        val target = (links(d, i)[0].destination as PDPageFitDestination).page
        assertEquals(i / 4 * 4 + (i + 1) % 4, d.pages.indexOf(target))
      }
    }
    PDDocument.load(splitHalf(sample(), "vertical")[0].bytes).use { d ->
      assertEquals(8, d.numberOfPages)
      assertEquals(List(8) { 4 }, d.pages.map { it.annotations.size })
    }
  }

  @Test
  fun annotationsAreDrawnIntoFlippedAndSmallerPages() {
    for (out in listOf(flip(sample(), "h"), nUp(sample(), "4", true), cropResize(sample(), "resize", "A5", emptyMap()))) {
      assertTrue(marks(out).containsAll(List(4) { "LOOK$it" }))
    }
  }

  @Test
  fun pageRangesAreNeverGuessed() {
    for (bad in listOf("5 8", "5-8 10-12", "1-2-3", "-", "0", "99999999999")) assertThrows(bad, UserError::class.java) { parseRanges(bad, 20) }
    assertEquals(listOf(listOf(0, 1, 2), listOf(4), listOf(18, 19), listOf(0, 1)), parseRanges("1 - 3, 5, 19-, -2", 20))
  }
}
