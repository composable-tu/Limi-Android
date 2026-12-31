package personal.limi.tear

import dev.tear.host.Choice
import dev.tear.host.HostCtx
import dev.tear.host.Sent
import dev.tear.host.TearHostApp
import dev.tear.host.TearTest
import dev.tear.host.TestFailure
import dev.tear.host.World
import dev.tear.host.assertCond
import dev.tear.host.expect
import dev.tear.host.g
import dev.tear.host.json.JsonArray
import dev.tear.host.json.JsonValue
import dev.tear.host.json.asBool
import dev.tear.host.json.asInt
import dev.tear.host.json.asObject
import dev.tear.host.json.asString
import dev.tear.host.json.jsonArr
import dev.tear.host.json.jsonBool
import dev.tear.host.json.jsonInt
import dev.tear.host.json.jsonObj
import dev.tear.host.json.jsonStr
import dev.tear.host.wire.TestInfo
import io.ktor.http.Url
import personal.limi.logic.applyOriginalSchemeStyle
import personal.limi.logic.ensureUrlScheme
import personal.limi.logic.hasUrlScheme
import personal.limi.logic.rules.cloud.clearurlsxyz.ClearUrlsCatalog
import personal.limi.logic.rules.cloud.clearurlsxyz.ClearUrlsProvider
import personal.limi.logic.rules.cloud.clearurlsxyz.processClearUrls
import personal.limi.logic.rules.common.processUTMParams
import personal.limi.utils.extractUrlList
import personal.limi.utils.replaceExtractedUrls
import personal.limi.utils.resolveRedirect

const val LIMI_EXTRACT_REDIRECT_TEST_ID: String = "limi-extract-redirect"
const val LIMI_EXTRACT_PLANTED_BUG: String = "naive-sequential-replace"

private val CLEAR_URLS_REDIRECT_CATALOG =
  ClearUrlsCatalog(
    providers =
      mapOf(
        "r" to
          ClearUrlsProvider(
            urlPattern = "^https?://r\\.example",
            redirections = listOf("^https?://r\\.example\\?to=([^&]+)"),
          ),
      ),
  )

data class ExtractRedirectState(
  var totalChecks: Int = 0,
  var redirectSteps: Int = 0,
  var currentUrl: String = "https://b23.tv/video/BV1xx411c7mD?p=1",
)

/**
 * Tear host exercising Limi's link extraction, scheme style preservation, and HTTP redirect
 * resolution (`extractUrlList`, `applyOriginalSchemeStyle`, `resolveRedirect`).
 */
class LimiExtractRedirectHostApp(private val plantedBug: String?) : TearHostApp {
  private var currentUrl = Url("https://b23.tv/video/BV1xx411c7mD?p=1")
  private var operations = 0

  fun operationCount(): Int = operations

  fun currentUrlString(): String = currentUrl.toString()

  override fun act(action: JsonValue): JsonValue {
    val obj = action.asObject ?: throw IllegalArgumentException("action must be an object")
    val kind = obj["kind"]?.asString ?: throw IllegalArgumentException("missing action kind")
    operations += 1

    return when (kind) {
      "extractPunctuated" -> {
        val scheme = obj["scheme"]?.asString ?: "https://"
        val host = obj["host"]?.asString ?: "example.com"
        val path = obj["path"]?.asString ?: "/article"
        val query = obj["query"]?.asString ?: ""
        val wrapper = obj["wrapper"]?.asString ?: "none"
        val suffix = obj["suffix"]?.asString ?: ""
        val truncateNonAscii = obj["truncateNonAscii"]?.asBool ?: false

        val expectedUrl = "$scheme$host$path$query"
        val wrapped =
          when (wrapper) {
            "parens" -> "($expectedUrl)"
            "brackets" -> "[$expectedUrl]"
            "angles" -> "<$expectedUrl>"
            else -> expectedUrl
          }
        val text = "分享链接：$wrapped$suffix 结束"
        val extracted = extractUrlList(text, truncateNonAscii = truncateNonAscii)

        jsonObj(
          "kind" to jsonStr("extractPunctuated"),
          "expectedUrl" to jsonStr(expectedUrl),
          "text" to jsonStr(text),
          "extracted" to jsonArr(extracted.map { jsonStr(it) }),
        )
      }

      "replaceMultiUrl" -> {
        val scenario = obj["scenario"]?.asString ?: "prefixOverlap"
        val suffix = obj["suffix"]?.asString ?: "."
        val (text, expectedText, replacements) =
          when (scenario) {
            "cascading" -> {
              val first = "https://example.com/a?utm_source=1"
              val second = "https://example.com/a"
              val map =
                linkedMapOf(
                  first to second,
                  second to "https://example.com/b",
                )
              Triple(
                "先看 $first 再看 $second$suffix",
                "先看 $second 再看 https://example.com/b$suffix",
                map,
              )
            }
            else -> {
              val shortUrl = "https://example.com/a?utm_source=1"
              val longUrl = "https://example.com/a?utm_source=1&keep=2"
              val map =
                linkedMapOf(
                  shortUrl to "https://example.com/a",
                  longUrl to "https://example.com/a?keep=2",
                )
              Triple(
                "短链 $shortUrl 长链 $longUrl$suffix",
                "短链 https://example.com/a 长链 https://example.com/a?keep=2$suffix",
                map,
              )
            }
          }

        val actualText =
          if (plantedBug == LIMI_EXTRACT_PLANTED_BUG) {
            var broken = text
            replacements.forEach { (orig, proc) -> broken = broken.replace(orig, proc) }
            broken
          } else {
            replaceExtractedUrls(text, replacements)
          }

        jsonObj(
          "kind" to jsonStr("replaceMultiUrl"),
          "scenario" to jsonStr(scenario),
          "expectedText" to jsonStr(expectedText),
          "actualText" to jsonStr(actualText),
        )
      }

      "clearUrlsHostPortRedirect" -> {
        val target = obj["target"]?.asString ?: "localhost:8080/api"
        val wrapped = Url("https://r.example?to=$target")
        val resolved = processClearUrls(wrapped, CLEAR_URLS_REDIRECT_CATALOG)
        jsonObj(
          "kind" to jsonStr("clearUrlsHostPortRedirect"),
          "target" to jsonStr(target),
          "resolved" to jsonStr(resolved.toString()),
          "resolvedScheme" to jsonStr(resolved.protocol.name),
          "resolvedHost" to jsonStr(resolved.host),
          "resolvedPort" to jsonInt(resolved.port),
        )
      }

      "resolveRedirectStep" -> {
        val redirectKind = obj["redirectKind"]?.asString ?: "absolute"
        val location =
          when (redirectKind) {
            "absolute" -> "https://www.bilibili.com/video/BV1xx411c7mD?t=30"
            "schemeRelative" -> "//m.bilibili.com/video/BV1xx411c7mD"
            "rootRelative" -> "/read/cv12345"
            "dirRelative" -> "sub/page?k=1"
            "queryOnly" -> "?p=2&t=45"
            "fragmentOnly" -> "#comments"
            else -> "https://example.com/"
          }
        val before = currentUrl
        val resolved = resolveRedirect(before, location)
        currentUrl = resolved
        jsonObj(
          "kind" to jsonStr("resolveRedirectStep"),
          "redirectKind" to jsonStr(redirectKind),
          "before" to jsonStr(before.toString()),
          "location" to jsonStr(location),
          "resolved" to jsonStr(resolved.toString()),
          "resolvedScheme" to jsonStr(resolved.protocol.name),
          "resolvedHost" to jsonStr(resolved.host),
          "resolvedPath" to jsonStr(resolved.encodedPath),
          "resolvedQuery" to jsonStr(resolved.encodedQuery),
          "resolvedFragment" to jsonStr(resolved.encodedFragment),
        )
      }

      "schemeStyleIdempotence" -> {
        val raw = obj["url"]?.asString ?: "a.com:8080/path?utm_source=1&keep=2"
        val hadScheme = hasUrlScheme(raw)
        val processed = processUTMParams(Url(ensureUrlScheme(raw))).toString()
        val styledOnce = applyOriginalSchemeStyle(processed, hadScheme)
        val styledTwice = applyOriginalSchemeStyle(styledOnce, hadScheme)
        jsonObj(
          "kind" to jsonStr("schemeStyleIdempotence"),
          "raw" to jsonStr(raw),
          "hadScheme" to jsonBool(hadScheme),
          "styledOnce" to jsonStr(styledOnce),
          "styledTwice" to jsonStr(styledTwice),
        )
      }

      else -> throw IllegalArgumentException("unknown action kind: $kind")
    }
  }

  override fun observe(): JsonValue =
    jsonObj(
      "operations" to jsonInt(operations),
      "currentUrl" to jsonStr(currentUrl.toString()),
    )
}

private fun extractPunctuatedGen() =
  g.objectOf(
    "kind" to g.constant("extractPunctuated"),
    "scheme" to g.element(jsonStr("https://"), jsonStr("http://"), jsonStr("")),
    "host" to
      g.element(jsonStr("example.com"), jsonStr("www.bilibili.com"), jsonStr("docs.example.org")),
    "path" to
      g.element(
        jsonStr(""),
        jsonStr("/video/BV1xx411c7mD"),
        jsonStr("/v1.0/index.html"),
        jsonStr("/a/b/"),
      ),
    "query" to g.element(jsonStr(""), jsonStr("?keep=1"), jsonStr("?utm_source=a&p=1")),
    "wrapper" to
      g.element(jsonStr("none"), jsonStr("parens"), jsonStr("brackets"), jsonStr("angles")),
    "suffix" to g.element(jsonStr(""), jsonStr("。"), jsonStr("."), jsonStr("..."), jsonStr(":")),
    "truncateNonAscii" to g.bool(),
  )

private fun resolveRedirectGen() =
  g.objectOf(
    "kind" to g.constant("resolveRedirectStep"),
    "redirectKind" to
      g.element(
        jsonStr("absolute"),
        jsonStr("schemeRelative"),
        jsonStr("rootRelative"),
        jsonStr("dirRelative"),
        jsonStr("queryOnly"),
        jsonStr("fragmentOnly"),
      ),
  )

private fun schemeStyleGen() =
  g.objectOf(
    "kind" to g.constant("schemeStyleIdempotence"),
    "url" to
      g.element(
        jsonStr("a.com:8080/path?utm_source=1&keep=2"),
        jsonStr("intranet:8080/status?utm_source=1"),
        jsonStr("localhost:3000/api?utm_source=1"),
        jsonStr("https://example.com:8443/path?utm_source=1&keep=2"),
        jsonStr("example.com/path?utm_source=1"),
      ),
  )

private fun replaceMultiUrlGen() =
  g.objectOf(
    "kind" to g.constant("replaceMultiUrl"),
    "scenario" to g.element(jsonStr("prefixOverlap"), jsonStr("cascading")),
    "suffix" to g.element(jsonStr(""), jsonStr("."), jsonStr("。")),
  )

private fun clearUrlsHostPortGen() =
  g.objectOf(
    "kind" to g.constant("clearUrlsHostPortRedirect"),
    "target" to
      g.element(
        jsonStr("localhost:8080/api"),
        jsonStr("intranet:8080/status"),
        jsonStr("example.com:8443/page"),
      ),
  )

/**
 * Anomaly Tear model test for Limi's link extraction punctuation handling, multi-URL single-pass
 * replacement, scheme style idempotence, and redirect resolution.
 */
class LimiExtractRedirectTearTest : TearTest<ExtractRedirectState> {
  override fun info(): TestInfo =
    TestInfo(
      id = LIMI_EXTRACT_REDIRECT_TEST_ID,
      description =
        "Limi URL extraction punctuation, safe multi-URL replacement, scheme-style idempotence, and redirect chains",
      maxSteps = 12,
      bug = LIMI_EXTRACT_PLANTED_BUG,
      hosts = listOf("extractor"),
    )

  override fun hosts(): Map<String, (HostCtx) -> TearHostApp> =
    mapOf("extractor" to { ctx -> LimiExtractRedirectHostApp(ctx.bug) })

  override fun state(): ExtractRedirectState = ExtractRedirectState()

  override fun encodeState(state: ExtractRedirectState): JsonValue =
    jsonObj(
      "totalChecks" to jsonInt(state.totalChecks),
      "redirectSteps" to jsonInt(state.redirectSteps),
      "currentUrl" to jsonStr(state.currentUrl),
    )

  override fun choices(w: World<ExtractRedirectState>): List<Choice> =
    listOf(
      Choice.generated("extractPunctuated", extractPunctuatedGen(), weight = 3),
      Choice.generated("replaceMultiUrl", replaceMultiUrlGen(), weight = 2),
      Choice.generated("resolveRedirectStep", resolveRedirectGen(), weight = 2),
      Choice.generated("schemeStyleIdempotence", schemeStyleGen(), weight = 2),
      Choice.generated("clearUrlsHostPortRedirect", clearUrlsHostPortGen(), weight = 1),
    )

  override fun act(w: World<ExtractRedirectState>, action: JsonValue) {
    w.send("extractor", action)
  }

  override fun reply(w: World<ExtractRedirectState>, sent: Sent, reply: JsonValue) {
    val obj = reply.asObject ?: throw TestFailure.assertion("reply-object", "reply not object")
    w.state.totalChecks += 1

    when (obj["kind"]?.asString) {
      "extractPunctuated" -> {
        val expectedUrl = obj["expectedUrl"]?.asString ?: ""
        val extracted =
          (obj["extracted"] as? JsonArray)?.items?.mapNotNull { it.asString } ?: emptyList()
        assertCond(
          extracted == listOf(expectedUrl),
          "exact-url-extracted",
          "expected [$expectedUrl], got $extracted from text=${obj["text"]?.asString}",
        )
      }

      "replaceMultiUrl" -> {
        val expectedText = obj["expectedText"]?.asString ?: ""
        val actualText = obj["actualText"]?.asString ?: ""
        expect(actualText, "multi-url-replace-exact").toEqual(jsonStr(expectedText))
      }

      "clearUrlsHostPortRedirect" -> {
        val target = obj["target"]?.asString ?: ""
        val authority = target.substringBefore('/')
        val expectedHost = authority.substringBefore(':')
        val expectedPort = authority.substringAfter(':').toInt()
        val expectedUrl = "http://$target"
        val resolved = obj["resolved"]?.asString ?: ""
        val resolvedScheme = obj["resolvedScheme"]?.asString ?: ""
        val resolvedHost = obj["resolvedHost"]?.asString ?: ""
        val resolvedPort = obj["resolvedPort"]?.asInt ?: -1
        expect(resolvedScheme, "clearurls-hostport-http-scheme").toEqual(jsonStr("http"))
        expect(resolvedHost, "clearurls-hostport-host").toEqual(jsonStr(expectedHost))
        expect(resolvedPort, "clearurls-hostport-port").toEqual(jsonInt(expectedPort))
        expect(resolved, "clearurls-hostport-full-url").toEqual(jsonStr(expectedUrl))
      }

      "resolveRedirectStep" -> {
        w.state.redirectSteps += 1
        val before = Url(obj["before"]?.asString ?: w.state.currentUrl)
        val redirectKind = obj["redirectKind"]?.asString ?: ""
        val resolvedScheme = obj["resolvedScheme"]?.asString ?: ""
        val resolvedHost = obj["resolvedHost"]?.asString ?: ""
        val resolvedPath = obj["resolvedPath"]?.asString ?: ""
        val resolvedQuery = obj["resolvedQuery"]?.asString ?: ""
        val resolvedFragment = obj["resolvedFragment"]?.asString ?: ""
        val resolved = obj["resolved"]?.asString ?: ""

        assertCond(
          resolvedHost.isNotBlank() && resolvedHost != "localhost",
          "redirect-valid-host",
          "redirect ($redirectKind) produced invalid host '$resolvedHost' in '$resolved' from '$before'",
        )

        when (redirectKind) {
          "schemeRelative" -> {
            expect(resolvedScheme, "scheme-relative-keeps-scheme")
              .toEqual(jsonStr(before.protocol.name))
            expect(resolvedHost, "scheme-relative-host").toEqual(jsonStr("m.bilibili.com"))
          }
          "rootRelative" -> {
            expect(resolvedHost, "root-relative-keeps-host").toEqual(jsonStr(before.host))
            expect(resolvedPath, "root-relative-path").toEqual(jsonStr("/read/cv12345"))
          }
          "queryOnly" -> {
            expect(resolvedHost, "query-only-keeps-host").toEqual(jsonStr(before.host))
            expect(resolvedPath, "query-only-keeps-path").toEqual(jsonStr(before.encodedPath))
            expect(resolvedQuery, "query-only-updates-query").toEqual(jsonStr("p=2&t=45"))
          }
          "fragmentOnly" -> {
            expect(resolvedHost, "fragment-only-keeps-host").toEqual(jsonStr(before.host))
            expect(resolvedPath, "fragment-only-keeps-path").toEqual(jsonStr(before.encodedPath))
            expect(resolvedQuery, "fragment-only-keeps-query").toEqual(jsonStr(before.encodedQuery))
            expect(resolvedFragment, "fragment-only-updates-fragment").toEqual(jsonStr("comments"))
          }
        }
        w.state.currentUrl = resolved
      }

      "schemeStyleIdempotence" -> {
        val raw = obj["raw"]?.asString ?: ""
        val styledOnce = obj["styledOnce"]?.asString ?: ""
        val styledTwice = obj["styledTwice"]?.asString ?: ""
        expect(styledTwice, "scheme-style-idempotent").toEqual(jsonStr(styledOnce))
        assertCond(
          !styledOnce.startsWith("8080") && !styledOnce.startsWith("3000"),
          "host-port-not-corrupted",
          "host:port corrupted from '$raw' to '$styledOnce'",
        )
      }
    }
  }

  override fun check(w: World<ExtractRedirectState>) {
    val app = w.app<LimiExtractRedirectHostApp>("extractor")
    expect(app.operationCount(), "ops-count-agrees").toEqual(jsonInt(w.state.totalChecks))
    expect(app.currentUrlString(), "redirect-url-agrees").toEqual(jsonStr(w.state.currentUrl))
    if (w.state.redirectSteps > 0) w.collect("redirect-chain-exercised")
    if (w.state.totalChecks >= 5) w.collect("deep-sequence")
  }
}
