package personal.limi.logic.rule.cloud

import io.ktor.http.Url
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import personal.limi.logic.rules.cloud.firefox.parseQueryStrippingRecords
import personal.limi.logic.rules.cloud.firefox.processQueryStripping

class QueryStrippingTest {
  @Test
  fun parseRecordsMergesStripListAndAllowList() {
    val body =
      """{
            "data": [
              {"schema":1,"allowList":["googleadservices.com"],"stripList":[],"id":"a","last_modified":100},
              {"schema":2,"allowList":[],"stripList":["gclid","dclid"],"id":"b","last_modified":200},
              {"schema":3,"allowList":[],"stripList":["fbclid","mkt_tok"],"id":"c","last_modified":300}
            ]
        }"""
    val data = parseQueryStrippingRecords(body)

    assertEquals(setOf("gclid", "dclid", "fbclid", "mkt_tok"), data.stripList)
    assertEquals(setOf("googleadservices.com"), data.allowList)
    assertEquals(300L, data.lastModified)
  }

  @Test
  fun stripParamsFromStripList() {
    val url = Url("https://example.com/?gclid=123&fbclid=abc&foo=bar")
    val result = processQueryStripping(url, setOf("gclid", "fbclid"), emptySet())

    assertEquals("https://example.com/?foo=bar", result.toString())
  }

  @Test
  fun keepUrlUnchangedWhenHostInAllowList() {
    val url = Url("https://googleadservices.com/?gclid=123")
    val result = processQueryStripping(url, setOf("gclid"), setOf("googleadservices.com"))

    assertEquals("https://googleadservices.com/?gclid=123", result.toString())
    assertTrue(result.parameters.contains("gclid"))
  }

  @Test
  fun keepUrlUnchangedWhenNoMatchingParams() {
    val url = Url("https://example.com/?foo=bar")
    val result = processQueryStripping(url, setOf("gclid"), emptySet())

    assertEquals("https://example.com/?foo=bar", result.toString())
  }

  @Test
  fun allowListMatchesSubdomainsWithoutFalsePositiveSuffix() {
    val subdomainUrl = Url("https://www.googleadservices.com/page?gclid=123")
    val lookalikeUrl = Url("https://notgoogleadservices.com/page?gclid=123")
    val stripList = setOf("GCLID")
    val allowList = setOf("GoogleAdServices.com")

    assertEquals(
      "https://www.googleadservices.com/page?gclid=123",
      processQueryStripping(subdomainUrl, stripList, allowList).toString(),
    )
    assertEquals(
      "https://notgoogleadservices.com/page",
      processQueryStripping(lookalikeUrl, stripList, allowList).toString(),
    )
  }

  @Test
  fun parseRecordsIgnoresDeletedTombstonesAndExplicitNulls() {
    val body =
      """{
            "data": [
              {"allowList": [" GoogleAdServices.com ", ""], "stripList": null, "last_modified": 100},
              {"allowList": ["deleted.example"], "stripList": ["keep"], "deleted": true, "last_modified": 200},
              {"allowList": null, "stripList": ["GCLID", " "], "last_modified": 150}
            ]
        }"""
    val data = parseQueryStrippingRecords(body)

    assertEquals(setOf("gclid"), data.stripList)
    assertEquals(setOf("googleadservices.com"), data.allowList)
    assertEquals(200L, data.lastModified)
  }
}
