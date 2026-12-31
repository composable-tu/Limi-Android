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
import dev.tear.host.json.JsonValue
import dev.tear.host.json.asBool
import dev.tear.host.json.asObject
import dev.tear.host.json.asString
import dev.tear.host.json.jsonBool
import dev.tear.host.json.jsonInt
import dev.tear.host.json.jsonObj
import dev.tear.host.json.jsonStr
import dev.tear.host.wire.TestInfo
import io.ktor.http.Url
import io.ktor.http.encodeURLParameter
import kotlin.io.encoding.Base64
import personal.limi.logic.rules.cloud.brave.DebounceRule
import personal.limi.logic.rules.cloud.brave.decodeCleanUrlsRules
import personal.limi.logic.rules.cloud.brave.decodeDebounceRules
import personal.limi.logic.rules.cloud.brave.decodeQueryFilterRules
import personal.limi.logic.rules.cloud.brave.processCleanUrls
import personal.limi.logic.rules.cloud.brave.processDebounce
import personal.limi.logic.rules.cloud.brave.processQueryFilter
import personal.limi.logic.rules.cloud.clearurlsxyz.ClearUrlsCatalog
import personal.limi.logic.rules.cloud.clearurlsxyz.ClearUrlsProvider
import personal.limi.logic.rules.cloud.clearurlsxyz.decodeClearUrlsRules
import personal.limi.logic.rules.cloud.clearurlsxyz.processClearUrls
import personal.limi.logic.rules.cloud.firefox.parseQueryStrippingRecords
import personal.limi.logic.rules.cloud.firefox.processQueryStripping

const val LIMI_CLOUD_ADAPTERS_TEST_ID: String = "limi-cloud-adapters"
const val LIMI_CLOUD_ADAPTERS_PLANTED_BUG: String = "allow-unsafe-redirect-scheme"

data class CloudAdaptersState(
  var checks: Int = 0,
  var firefoxChecked: Boolean = false,
  var braveChecked: Boolean = false,
  var debounceChecked: Boolean = false,
  var clearUrlsChecked: Boolean = false,
)

/**
 * Tear host fuzzing all four cloud rule-source adapters (Firefox Query Stripping, Brave Clean URLs
 * / Query Filter, Brave Debounce, and ClearURLs) against malformed payloads, cycles, subdomain
 * allow-lists, multi-TLD wildcards, and unsafe redirect schemes.
 */
class LimiCloudAdaptersHostApp(private val plantedBug: String?) : TearHostApp {
  private var checks = 0

  fun checkCount(): Int = checks

  override fun act(action: JsonValue): JsonValue {
    val obj = action.asObject ?: throw IllegalArgumentException("action must be an object")
    val kind = obj["kind"]?.asString ?: throw IllegalArgumentException("missing action kind")
    checks += 1

    return when (kind) {
      "firefoxAdapter" -> {
        val host = obj["host"]?.asString ?: "www.googleadservices.com"
        val uppercase = obj["uppercase"]?.asBool ?: false
        val body =
          """
          {
            "data": [
              {"allowList": ["GoogleAdServices.com", " "], "stripList": null, "last_modified": 100},
              {"allowList": null, "stripList": ["GCLID", "fbclid", ""], "last_modified": 200},
              {"allowList": ["example.com"], "stripList": ["keep"], "deleted": true, "last_modified": 300}
            ]
          }
          """
            .trimIndent()
        val parsed = parseQueryStrippingRecords(body)
        val paramKey = if (uppercase) "GCLID" else "gclid"
        val input = Url("https://$host/ad?$paramKey=123&keep=1")
        val output = processQueryStripping(input, parsed.stripList, parsed.allowList)
        jsonObj(
          "kind" to jsonStr("firefoxAdapter"),
          "host" to jsonStr(host),
          "result" to jsonStr(output.toString()),
          "hasGclid" to jsonBool(output.parameters.names().any { it.equals("gclid", true) }),
          "hasKeep" to jsonBool(output.parameters["keep"] == "1"),
          "deletedIgnored" to
            jsonBool("example.com" !in parsed.allowList && "keep" !in parsed.stripList),
        )
      }

      "braveWildcardAndCache" -> {
        val tld = obj["tld"]?.asString ?: "co.jp"
        val includePath = obj["includePath"]?.asBool ?: false
        val rawValid =
          """
          [
            {"include": ["*://*.amazon.*/*"], "exclude": null, "params": ["ref", "tag", " "]},
            {"include": ["*://*/*"], "exclude": ["*://safe.example/*"], "params": ["fbclid"]}
          ]
          """
            .trimIndent()
        val corruptedClean = decodeCleanUrlsRules("{not-valid-json")
        val corruptedFilter = decodeQueryFilterRules("[broken")
        val rules = decodeCleanUrlsRules(rawValid)
        val filterRules = decodeQueryFilterRules(rawValid)
        val path = if (includePath) "/dp/B001" else ""
        val input = Url("https://www.amazon.$tld$path?REF=home&FBCLID=1&keep=1")
        val cleaned = processQueryFilter(processCleanUrls(input, rules), filterRules)
        jsonObj(
          "kind" to jsonStr("braveWildcardAndCache"),
          "corruptedEmpty" to jsonBool(corruptedClean.isEmpty() && corruptedFilter.isEmpty()),
          "result" to jsonStr(cleaned.toString()),
          "hasRef" to jsonBool(cleaned.parameters.names().any { it.equals("ref", true) }),
          "hasFbclid" to jsonBool(cleaned.parameters.names().any { it.equals("fbclid", true) }),
          "hasKeep" to jsonBool(cleaned.parameters["keep"] == "1"),
        )
      }

      "debounceHardening" -> {
        val mode = obj["mode"]?.asString ?: "twoHop"
        val corrupted = decodeDebounceRules("{corrupt")
        val rules =
          listOf(
            DebounceRule(
              include = listOf("*://l.facebook.com/*"),
              action = "redirect",
              param = "u",
            ),
            DebounceRule(
              include = listOf("*://go.skimresources.com/*"),
              action = "redirect, base64",
              param = "url",
            ),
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
        val (input, result) =
          when (mode) {
            "twoHop" -> {
              val b64 = Base64.encode("https://example.com/article?keep=1".encodeToByteArray())
              val hop2 = "https://go.skimresources.com?url=${b64.encodeURLParameter()}"
              val url = Url("https://l.facebook.com/l.php?u=${hop2.encodeURLParameter()}")
              url to processDebounce(url, rules)
            }
            "cycle" -> {
              val url =
                Url(
                  "https://entry.example/?to=${"https://loop-a.example/item".encodeURLParameter()}",
                )
              url to processDebounce(url, rules)
            }
            "unsafeScheme" -> {
              val url =
                Url("https://l.facebook.com/l.php?u=${"javascript:alert(1)".encodeURLParameter()}")
              val debounced =
                if (plantedBug == LIMI_CLOUD_ADAPTERS_PLANTED_BUG) {
                  Url("javascript:alert(1)")
                } else {
                  processDebounce(url, rules)
                }
              url to debounced
            }
            else -> {
              val url = Url("https://go.skimresources.com/?url=!!!not-base64!!!")
              url to processDebounce(url, rules)
            }
          }
        jsonObj(
          "kind" to jsonStr("debounceHardening"),
          "mode" to jsonStr(mode),
          "corruptedEmpty" to jsonBool(corrupted.isEmpty()),
          "input" to jsonStr(input.toString()),
          "result" to jsonStr(result?.toString() ?: ""),
          "resultScheme" to jsonStr(result?.protocol?.name ?: ""),
          "resultHost" to jsonStr(result?.host ?: ""),
        )
      }

      "clearUrlsHardening" -> {
        val mode = obj["mode"]?.asString ?: "blankPatterns"
        val corrupted = decodeClearUrlsRules("{bad-json")
        val catalog =
          ClearUrlsCatalog(
            providers =
              mapOf(
                "blankPattern" to
                  ClearUrlsProvider(
                    urlPattern = "",
                    rules = listOf("keep"),
                  ),
                "blankException" to
                  ClearUrlsProvider(
                    urlPattern = "^https?://example\\.com",
                    rules = listOf("yclid"),
                    exceptions = listOf("", "   "),
                  ),
                "unsafeRedirect" to
                  ClearUrlsProvider(
                    urlPattern = "^https?://redir\\.example",
                    redirections = listOf("^https?://redir\\.example\\?to=([^&]+)"),
                  ),
                "entryCycle" to
                  ClearUrlsProvider(
                    urlPattern = "^https?://entry\\.cycle/",
                    redirections = listOf("^https?://entry\\.cycle/\\?to=([^&]+)"),
                  ),
                "cycleHttpsToHttp" to
                  ClearUrlsProvider(
                    urlPattern = "^https://a\\.cycle/",
                    redirections = listOf("^https://(a\\.cycle/loop)$"),
                  ),
                "cycleHttpToHttps" to
                  ClearUrlsProvider(
                    urlPattern = "^http://a\\.cycle/",
                    redirections = listOf("^http:(//a\\.cycle/loop)$"),
                  ),
              ),
          )
        val input =
          when (mode) {
            "unsafeScheme" ->
              Url("https://redir.example?to=${"javascript:alert(1)".encodeURLParameter()}")
            "nonWebScheme" ->
              Url(
                "https://redir.example?to=${"intent://scan/#Intent;scheme=zxing;end".encodeURLParameter()}",
              )
            "cycle" -> Url("https://entry.cycle/?to=${"https://a.cycle/loop".encodeURLParameter()}")
            else -> Url("https://example.com/page?yclid=1&keep=1")
          }
        val result =
          if (mode == "unsafeScheme" && plantedBug == LIMI_CLOUD_ADAPTERS_PLANTED_BUG) {
            Url("javascript:alert(1)")
          } else {
            processClearUrls(input, catalog)
          }
        jsonObj(
          "kind" to jsonStr("clearUrlsHardening"),
          "mode" to jsonStr(mode),
          "corruptedEmpty" to jsonBool(corrupted.providers.isEmpty()),
          "input" to jsonStr(input.toString()),
          "result" to jsonStr(result.toString()),
          "resultScheme" to jsonStr(result.protocol.name),
          "hasKeep" to jsonBool(result.parameters["keep"] == "1"),
          "hasYclid" to jsonBool(result.parameters.names().any { it.equals("yclid", true) }),
        )
      }

      else -> throw IllegalArgumentException("unknown action kind: $kind")
    }
  }

  override fun observe(): JsonValue = jsonObj("checks" to jsonInt(checks))
}

private fun firefoxAdapterGen() =
  g.objectOf(
    "kind" to g.constant("firefoxAdapter"),
    "host" to
      g.element(
        jsonStr("googleadservices.com"),
        jsonStr("www.googleadservices.com"),
        jsonStr("notgoogleadservices.com"),
        jsonStr("example.com"),
      ),
    "uppercase" to g.bool(),
  )

private fun braveWildcardGen() =
  g.objectOf(
    "kind" to g.constant("braveWildcardAndCache"),
    "tld" to g.element(jsonStr("com"), jsonStr("co.jp"), jsonStr("co.uk"), jsonStr("de")),
    "includePath" to g.bool(),
  )

private fun debounceHardeningGen() =
  g.objectOf(
    "kind" to g.constant("debounceHardening"),
    "mode" to
      g.element(
        jsonStr("twoHop"),
        jsonStr("cycle"),
        jsonStr("unsafeScheme"),
        jsonStr("garbageBase64"),
      ),
  )

private fun clearUrlsHardeningGen() =
  g.objectOf(
    "kind" to g.constant("clearUrlsHardening"),
    "mode" to
      g.element(
        jsonStr("blankPatterns"),
        jsonStr("unsafeScheme"),
        jsonStr("nonWebScheme"),
        jsonStr("cycle"),
      ),
  )

/** Anomaly Tear model test verifying robustness of all four cloud rule-source adapters. */
class LimiCloudAdaptersTearTest : TearTest<CloudAdaptersState> {
  override fun info(): TestInfo =
    TestInfo(
      id = LIMI_CLOUD_ADAPTERS_TEST_ID,
      description =
        "Stability and security invariants across Firefox, Brave CleanUrls/QueryFilter, Brave Debounce, and ClearURLs adapters",
      maxSteps = 12,
      bug = LIMI_CLOUD_ADAPTERS_PLANTED_BUG,
      hosts = listOf("adapters"),
    )

  override fun hosts(): Map<String, (HostCtx) -> TearHostApp> =
    mapOf("adapters" to { ctx -> LimiCloudAdaptersHostApp(ctx.bug) })

  override fun state(): CloudAdaptersState = CloudAdaptersState()

  override fun encodeState(state: CloudAdaptersState): JsonValue =
    jsonObj(
      "checks" to jsonInt(state.checks),
      "firefoxChecked" to jsonBool(state.firefoxChecked),
      "braveChecked" to jsonBool(state.braveChecked),
      "debounceChecked" to jsonBool(state.debounceChecked),
      "clearUrlsChecked" to jsonBool(state.clearUrlsChecked),
    )

  override fun choices(w: World<CloudAdaptersState>): List<Choice> =
    listOf(
      Choice.generated("firefoxAdapter", firefoxAdapterGen(), weight = 2),
      Choice.generated("braveWildcardAndCache", braveWildcardGen(), weight = 2),
      Choice.generated("debounceHardening", debounceHardeningGen(), weight = 3),
      Choice.generated("clearUrlsHardening", clearUrlsHardeningGen(), weight = 3),
    )

  override fun act(w: World<CloudAdaptersState>, action: JsonValue) {
    w.send("adapters", action)
  }

  override fun reply(w: World<CloudAdaptersState>, sent: Sent, reply: JsonValue) {
    val obj = reply.asObject ?: throw TestFailure.assertion("reply-object", "reply not object")
    w.state.checks += 1

    when (obj["kind"]?.asString) {
      "firefoxAdapter" -> {
        w.state.firefoxChecked = true
        val host = obj["host"]?.asString ?: ""
        val expectedAllowed =
          host == "googleadservices.com" || host.endsWith(".googleadservices.com")
        expect(obj["deletedIgnored"]?.asBool == true, "firefox-deleted-tombstone-ignored")
          .toEqual(jsonBool(true))
        expect(obj["hasKeep"]?.asBool == true, "firefox-safe-param-kept").toEqual(jsonBool(true))
        expect(obj["hasGclid"]?.asBool == true, "firefox-allowlist-subdomain-semantics")
          .toEqual(jsonBool(expectedAllowed))
      }

      "braveWildcardAndCache" -> {
        w.state.braveChecked = true
        expect(obj["corruptedEmpty"]?.asBool == true, "brave-corrupted-cache-safe")
          .toEqual(jsonBool(true))
        expect(obj["hasRef"]?.asBool == false, "brave-multi-tld-ref-stripped")
          .toEqual(jsonBool(true))
        expect(obj["hasFbclid"]?.asBool == false, "brave-global-fbclid-stripped")
          .toEqual(jsonBool(true))
        expect(obj["hasKeep"]?.asBool == true, "brave-safe-param-kept").toEqual(jsonBool(true))
      }

      "debounceHardening" -> {
        w.state.debounceChecked = true
        val mode = obj["mode"]?.asString ?: ""
        val result = obj["result"]?.asString ?: ""
        val resultScheme = obj["resultScheme"]?.asString ?: ""
        val resultHost = obj["resultHost"]?.asString ?: ""
        expect(obj["corruptedEmpty"]?.asBool == true, "debounce-corrupted-cache-safe")
          .toEqual(jsonBool(true))
        when (mode) {
          "twoHop" -> {
            expect(resultHost, "debounce-two-hop-target-host").toEqual(jsonStr("example.com"))
            expect(result, "debounce-two-hop-exact")
              .toEqual(jsonStr("https://example.com/article?keep=1"))
          }
          "unsafeScheme" -> {
            assertCond(
              result.isEmpty() && resultScheme != "javascript",
              "debounce-rejects-unsafe-scheme",
              "debounce must reject javascript: target, got '$result'",
            )
          }
          "garbageBase64" -> {
            expect(result, "debounce-rejects-garbage-base64").toEqual(jsonStr(""))
          }
          "cycle" -> {
            assertCond(
              result.isEmpty() && resultHost != "loop-a.example" && resultHost != "loop-b.example",
              "debounce-cycle-falls-back-safely",
              "cycle must fall back to null rather than returning loop target '$result'",
            )
          }
        }
      }

      "clearUrlsHardening" -> {
        w.state.clearUrlsChecked = true
        val mode = obj["mode"]?.asString ?: ""
        val input = obj["input"]?.asString ?: ""
        val result = obj["result"]?.asString ?: ""
        val resultScheme = obj["resultScheme"]?.asString ?: ""
        expect(obj["corruptedEmpty"]?.asBool == true, "clearurls-corrupted-cache-safe")
          .toEqual(jsonBool(true))
        when (mode) {
          "blankPatterns" -> {
            expect(obj["hasKeep"]?.asBool == true, "clearurls-blank-urlpattern-ignored")
              .toEqual(jsonBool(true))
            expect(obj["hasYclid"]?.asBool == false, "clearurls-blank-exception-ignored")
              .toEqual(jsonBool(true))
          }
          "unsafeScheme" -> {
            assertCond(
              result == input && resultScheme != "javascript",
              "clearurls-rejects-unsafe-scheme",
              "ClearURLs must reject javascript: redirect, got '$result'",
            )
          }
          "nonWebScheme" -> {
            assertCond(
              result == input && resultScheme in setOf("http", "https"),
              "clearurls-rejects-non-web-scheme",
              "ClearURLs must reject non-web intent: redirect, got '$result'",
            )
          }
          "cycle" -> {
            assertCond(
              result == input &&
                result != "https://a.cycle/loop" &&
                result != "http://a.cycle/loop",
              "clearurls-cycle-falls-back-to-input",
              "ClearURLs cycle must fall back to original input '$input', got '$result'",
            )
          }
        }
      }
    }
  }

  override fun check(w: World<CloudAdaptersState>) {
    val app = w.app<LimiCloudAdaptersHostApp>("adapters")
    expect(app.checkCount(), "adapter-checks-agree").toEqual(jsonInt(w.state.checks))
    if (w.state.firefoxChecked) w.collect("firefox-checked")
    if (w.state.braveChecked) w.collect("brave-checked")
    if (w.state.debounceChecked) w.collect("debounce-checked")
    if (w.state.clearUrlsChecked) w.collect("clearurls-checked")
  }
}
