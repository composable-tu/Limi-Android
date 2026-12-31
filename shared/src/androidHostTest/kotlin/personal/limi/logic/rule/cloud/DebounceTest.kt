package personal.limi.logic.rule.cloud

import io.ktor.http.Url
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import personal.limi.logic.rules.cloud.brave.DebounceRule
import personal.limi.logic.rules.cloud.brave.decodeDebounceRules
import personal.limi.logic.rules.cloud.brave.processDebounce

class DebounceTest {
  @Test
  fun redirectParam() {
    val rules =
      listOf(
        DebounceRule(
          include = listOf("*://go.skimresources.com/*"),
          action = "redirect",
          param = "url",
        ),
      )
    val url =
      Url("https://go.skimresources.com/?url=https%3A%2F%2Fexample.com%2Fpage%3Futm_source%3Dx")
    assertEquals(
      "https://example.com/page?utm_source=x",
      processDebounce(url, rules)?.toString(),
    )
  }

  @Test
  fun noRedirectWhenParamMissing() {
    val rules =
      listOf(
        DebounceRule(
          include = listOf("*://go.skimresources.com/*"),
          action = "redirect",
          param = "url",
        ),
      )
    val url = Url("https://go.skimresources.com/?id=1")
    assertNull(processDebounce(url, rules))
  }

  @Test
  fun skipNonMatchingHost() {
    val rules =
      listOf(
        DebounceRule(
          include = listOf("*://go.skimresources.com/*"),
          action = "redirect",
          param = "url",
        ),
      )
    val url = Url("https://example.com/?url=https%3A%2F%2Ftarget.com")
    assertNull(processDebounce(url, rules))
  }

  @Test
  fun regexPathAmp() {
    val rules =
      listOf(
        DebounceRule(
          include = listOf("*://*.cdn.ampproject.org/c/s/*"),
          prepend_scheme = "https",
          action = "regex-path",
          param = "^/c/s/(.*)$",
        ),
      )
    val url = Url("https://example-com.cdn.ampproject.org/c/s/example.com/article?id=1")
    assertEquals("https://example.com/article?id=1", processDebounce(url, rules)?.toString())
  }

  @Test
  fun regexPathTemplate() {
    val rules =
      listOf(
        DebounceRule(
          include = listOf("*://y2u.be/*"),
          action = "regex-path-template",
          param = "^/([^/]+)$",
          redirect_url_template = "https://www.youtube.com/watch?v=$1",
        ),
      )
    val url = Url("https://y2u.be/abc123")
    assertEquals("https://www.youtube.com/watch?v=abc123", processDebounce(url, rules)?.toString())
  }

  @Test
  fun base64Redirect() {
    val rules =
      listOf(
        DebounceRule(
          include = listOf("*://*.ouo.today/*"),
          action = "base64,redirect",
          param = "cr",
        ),
      )
    val url = Url("https://ouo.today/x?cr=aHR0cHM6Ly9leGFtcGxlLmNvbS9wYWdl")
    assertEquals("https://example.com/page", processDebounce(url, rules)?.toString())
  }

  @Test
  fun base64RedirectUrlSafeUnpadded() {
    val rules =
      listOf(
        DebounceRule(
          include = listOf("*://*.ouo.today/*"),
          action = "base64,redirect",
          param = "cr",
        ),
      )
    val url = Url("https://ouo.today/x?cr=aHR0cHM6Ly9leGFtcGxlLmNvbS8_a2V5PXZhbHVlJmZvbz1iYXI")
    assertEquals("https://example.com/?key=value&foo=bar", processDebounce(url, rules)?.toString())
  }

  @Test
  fun redirectRootUrlWithoutSlashAndSchemeRelativeTarget() {
    val rules =
      listOf(
        DebounceRule(
          include = listOf("*://go.skimresources.com/*"),
          action = "redirect",
          param = "url",
        ),
      )
    val url = Url("https://go.skimresources.com?url=%2F%2Fexample.com%2Farticle%3Fkeep%3D1")
    assertEquals("https://example.com/article?keep=1", processDebounce(url, rules)?.toString())
  }

  @Test
  fun redirectSchemeLessTargetWithNestedSchemeInQuery() {
    val rules =
      listOf(
        DebounceRule(
          include = listOf("*://go.skimresources.com/*"),
          action = "redirect",
          param = "url",
        ),
      )
    val url =
      Url(
        "https://go.skimresources.com/?url=example.com%2Fvideo%2FBV1%3Fnext%3Dhttps%3A%2F%2Fother.example",
      )
    assertEquals(
      "https://example.com/video/BV1?next=https://other.example",
      processDebounce(url, rules)?.toString(),
    )
  }

  @Test
  fun regexPathTemplateDoesNotDoubleExpandCapturedPlaceholders() {
    val rules =
      listOf(
        DebounceRule(
          include = listOf("*://redir.example/*"),
          action = "regex-path-template",
          param = "^/([^/]+)/([^/]+)$",
          redirect_url_template = "https://target.example/$1/$2",
        ),
      )
    val url = Url("https://redir.example/a$2b/real")
    assertEquals("https://target.example/a$2b/real", processDebounce(url, rules)?.toString())
  }

  @Test
  fun unwrapsMultiHopAndStopsOnCycle() {
    val rules =
      listOf(
        DebounceRule(
          include = listOf("*://hop1.example/*"),
          action = "redirect",
          param = "u",
        ),
        DebounceRule(
          include = listOf("*://hop2.example/*"),
          action = "redirect, base64",
          param = "cr",
        ),
        DebounceRule(
          include = listOf("*://loop.example/*"),
          action = "redirect",
          param = "to",
        ),
      )
    val multiHop =
      Url(
        "https://hop1.example/?U=https%3A%2F%2Fhop2.example%2F%3Fcr%3DaHR0cHM6Ly9leGFtcGxlLmNvbS9wYWdl",
      )
    assertEquals("https://example.com/page", processDebounce(multiHop, rules)?.toString())

    val selfLoop =
      Url(
        "https://loop.example/?to=https%3A%2F%2Floop.example%2F%3Fto%3Dhttps%253A%252F%252Floop.example%252F",
      )
    assertTrue(processDebounce(selfLoop, rules)?.host == "loop.example")

    val cycleRules =
      listOf(
        DebounceRule(
          include = listOf("*://entry.example/*"),
          action = "redirect",
          param = "to",
        ),
        DebounceRule(
          include = listOf("*://loop-a.example/*"),
          action = "regex-path-template",
          param = "/(.*)",
          redirect_url_template = "https://loop-b.example/$1",
        ),
        DebounceRule(
          include = listOf("*://loop-b.example/*"),
          action = "regex-path-template",
          param = "/(.*)",
          redirect_url_template = "https://loop-a.example/$1",
        ),
      )
    assertNull(
      processDebounce(
        Url("https://entry.example/?to=https%3A%2F%2Floop-a.example%2Fitem"),
        cycleRules,
      ),
    )
  }

  @Test
  fun rejectsUnsafeSchemesGarbageAndCorruptedCache() {
    val rules =
      listOf(
        DebounceRule(
          include = listOf("*://go.example/*"),
          action = "redirect",
          param = "url",
        ),
        DebounceRule(
          include = listOf("*://b64.example/*"),
          action = "base64,redirect",
          param = "cr",
        ),
      )
    assertNull(processDebounce(Url("https://go.example/?url=javascript%3Aalert(1)"), rules))
    assertNull(processDebounce(Url("https://go.example/?url=data%3Atext%2Fhtml%2Chi"), rules))
    assertNull(processDebounce(Url("https://b64.example/?cr=!!!not-base64!!!"), rules))
    assertNull(processDebounce(Url("https://b64.example/?cr=YmFkAHRhcmdldA"), rules))
    assertTrue(decodeDebounceRules("{corrupted").isEmpty())
  }
}
