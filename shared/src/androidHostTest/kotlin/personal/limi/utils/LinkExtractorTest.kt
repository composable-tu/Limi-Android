package personal.limi.utils

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LinkExtractorTest {

  @Test
  fun testExtractSimpleUrls() {
    val text = "Visit https://www.google.com for more information"
    val result = extractUrlList(text)
    assertEquals(listOf("https://www.google.com"), result)
  }

  @Test
  fun testExtractMultipleUrls() {
    val text = "Check out https://www.google.com and http://example.com for details"
    val result = extractUrlList(text)
    assertEquals(listOf("https://www.google.com", "http://example.com"), result)
  }

  @Test
  fun testExtractUrlsWithPaths() {
    val text = "Documentation at https://developer.android.com/guide/topics/ui can be helpful"
    val result = extractUrlList(text)
    assertEquals(listOf("https://developer.android.com/guide/topics/ui"), result)
  }

  @Test
  fun testExtractUrlsWithParameters() {
    val text = "Access your account at https://example.com/login?user=test&pass=secret"
    val result = extractUrlList(text)
    assertEquals(listOf("https://example.com/login?user=test&pass=secret"), result)
  }

  @Test
  fun testExtractUrlsWithoutProtocol() {
    val text = "Visit www.example.com for more info"
    val result = extractUrlList(text)
    assertEquals(listOf("www.example.com"), result)
  }

  @Test
  fun testExtractUrlsInBrackets() {
    val text = "Link (https://www.example.com) is here"
    val result = extractUrlList(text)
    assertEquals(listOf("https://www.example.com"), result)
  }

  @Test
  fun testExtractUrlsWithTrailingPunctuation() {
    val text = "Go to https://www.example.com."
    val result = extractUrlList(text)
    assertEquals(listOf("https://www.example.com"), result)
  }

  @Test
  fun testExtractDuplicateUrls() {
    val text = "Visit https://www.example.com and https://www.example.com again"
    val result = extractUrlList(text)
    assertEquals(listOf("https://www.example.com"), result)
  }

  @Test
  fun testExtractNoUrls() {
    val text = "This is just plain text without any URLs"
    val result = extractUrlList(text)
    assertTrue(result.isEmpty())
  }

  @Test
  fun testExtractEmptyText() {
    val text = ""
    val result = extractUrlList(text)
    assertTrue(result.isEmpty())
  }

  @Test
  fun testExtractUrlsWithTruncateNonAsciiDisabled() {
    val text = "Visit https://www.example.com and https://www.例子.com"
    val result = extractUrlList(text, truncateNonAscii = false)
    assertEquals(listOf("https://www.example.com"), result)
  }

  @Test
  fun testExtractUrlsWithNumericTld() {
    val text = "No.2: Visit https://www.example.com for more information"
    val result = extractUrlList(text)
    assertEquals(listOf("https://www.example.com"), result)
  }

  @Test
  fun testExtractUrlsWithNumericTld2() {
    val text = "No.1 No.2 No.3"
    val result = extractUrlList(text)
    assertTrue(result.isEmpty())
  }

  @Test
  fun testExtractUrlWithTrailingDotOnPathAndQuery() {
    val text =
      "See https://example.com/video/BV1xx411c7mD. and https://example.com?utm_source=x&p=1."
    val result = extractUrlList(text)
    assertEquals(
      listOf("https://example.com/video/BV1xx411c7mD", "https://example.com?utm_source=x&p=1"),
      result,
    )
  }

  @Test
  fun testExtractUrlWithEllipsisColonAndEmptyQuestionMark() {
    val text =
      "Check https://example.com/a... or https://example.com/b: or did you see https://example.com/c?"
    val result = extractUrlList(text)
    assertEquals(
      listOf("https://example.com/a", "https://example.com/b", "https://example.com/c"),
      result,
    )
  }

  @Test
  fun testExtractUrlPreservesQuestionMarkInsideQueryValueAndFileExtension() {
    val text = "Open https://example.com/docs/index.html. and https://example.com/ask?q=why?"
    val result = extractUrlList(text)
    assertEquals(
      listOf("https://example.com/docs/index.html", "https://example.com/ask?q=why?"),
      result,
    )
  }

  @Test
  fun testExtractDuplicateUrlWithTrailingDotDeduplicates() {
    val text =
      "查看链接 (https://example.com/video/BV1xx411c7mD) 以及重复链接 https://example.com/video/BV1xx411c7mD."
    val result = extractUrlList(text)
    assertEquals(listOf("https://example.com/video/BV1xx411c7mD"), result)
  }

  @Test
  fun testReplaceExtractedUrlsAvoidsPrefixCollisionAndPreservesPunctuation() {
    val shortUrl = "https://example.com/a?utm_source=1"
    val longUrl = "https://example.com/a?utm_source=1&keep=2"
    val text = "先看 $shortUrl 再看 $longUrl."
    val replaced =
      replaceExtractedUrls(
        text,
        linkedMapOf(
          shortUrl to "https://example.com/a",
          longUrl to "https://example.com/a?keep=2",
        ),
      )
    assertEquals("先看 https://example.com/a 再看 https://example.com/a?keep=2.", replaced)
  }

  @Test
  fun testReplaceExtractedUrlsAvoidsCascadingDoubleReplacement() {
    val first = "https://example.com/a?utm_source=1"
    val second = "https://example.com/a"
    val text = "A: $first B: $second"
    val replaced =
      replaceExtractedUrls(
        text,
        linkedMapOf(
          first to second,
          second to "https://example.com/b",
        ),
      )
    assertEquals("A: https://example.com/a B: https://example.com/b", replaced)
  }
}
