package personal.limi.tear

import dev.tear.host.json.JsonArray
import dev.tear.host.json.JsonBool
import dev.tear.host.json.JsonNull
import dev.tear.host.json.JsonObject
import dev.tear.host.json.JsonParser
import dev.tear.host.json.JsonString
import dev.tear.host.json.JsonValue
import dev.tear.host.json.JsonWriter
import dev.tear.host.json.asLong
import dev.tear.host.json.jsonArr
import dev.tear.host.json.jsonBool
import dev.tear.host.json.jsonInt
import dev.tear.host.json.jsonLong
import dev.tear.host.json.jsonObj
import dev.tear.host.json.jsonStr
import dev.tear.host.serveTestsOn
import java.util.ArrayDeque
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JUnit 4 protocol harness verifying [LimiRulePipelineTearTest] over Tear host protocol v4 so
 * `./gradlew :shared:testAndroidHostTest` continuously guards both clean invariants and planted-bug
 * detection even without the external `tear` CLI binary.
 */
class LimiTearHostTest {

  @Test
  fun describeReportsPipelineTest() {
    val frames = Frames()
    val describeId = frames.describe()

    val replies = serve(frames)
    val reply = replies.getValue(describeId)
    assertTrue("describe ok: $reply", reply.isOk())
    val result = reply["result"] as JsonObject
    val tests = (result["tests"] as JsonArray).items
    assertEquals(1, tests.size)
    val info = tests.first() as JsonObject
    assertEquals(LIMI_TEAR_TEST_ID, info.text("id"))
    assertEquals(LIMI_PLANTED_BUG, info.text("bug"))
  }

  @Test
  fun cleanSequencePassesAllInvariants() {
    val frames = Frames()
    val openId = frames.open(bug = null)
    val toggleIncognito = frames.act(toggleAction("incognito", true))
    val replyToggle = frames.reply()
    val check1 = frames.check()
    val toggleClearUrls = frames.act(toggleAction("clearUrls", true))
    val replyClearUrls = frames.reply()
    val toggleDebounce = frames.act(toggleAction("braveDebounce", true))
    val replyDebounce = frames.reply()
    val cleanId =
      frames.act(cleanAction(scheme = "", host = "www.bilibili.com", wrapDebounce = true))
    val replyClean = frames.reply()
    val check2 = frames.check()
    val closeId = frames.close()

    val replies = serve(frames)
    for (id in
      listOf(
        openId,
        toggleIncognito,
        replyToggle,
        check1,
        toggleClearUrls,
        replyClearUrls,
        toggleDebounce,
        replyDebounce,
        cleanId,
        replyClean,
        check2,
        closeId,
      )) {
      assertTrue("frame $id should succeed: ${replies[id]}", replies.getValue(id).isOk())
    }
  }

  @Test
  fun plantedBugTriggersIncognitoHistoryFailure() {
    val frames = Frames()
    frames.open(bug = LIMI_PLANTED_BUG)
    frames.act(toggleAction("incognito", true))
    frames.reply()
    frames.act(cleanAction(scheme = "https://", host = "example.com", wrapDebounce = false))
    val replyClean = frames.reply()
    frames.close()

    val replies = serve(frames)
    val failedReply = replies.getValue(replyClean)
    assertFalse("planted bug must fail: $failedReply", failedReply.isOk())
    val error = failedReply["error"] as JsonObject
    assertEquals("assert", error.text("kind"))
    val failure = error["failure"] as JsonObject
    assertEquals("incognito-no-history", failure.text("name"))
  }

  @Test
  fun trailingDotOnPathReportsKnownBug() {
    val frames = Frames()
    frames.open(bug = null)
    frames.act(
      jsonObj(
        "kind" to jsonStr("extractAndCleanText"),
        "scheme" to jsonStr("https://"),
        "host" to jsonStr("example.com"),
        "path" to jsonStr("/video/BV1xx411c7mD"),
        "wrapDebounce" to jsonBool(false),
        "includeSafe" to jsonBool(false),
        "includeTracking" to jsonBool(false),
        "duplicate" to jsonBool(true),
        "trailingPunctuation" to jsonStr("."),
      ),
    )
    val replyExtract = frames.reply()
    frames.close()

    val replies = serve(frames)
    val failedReply = replies.getValue(replyExtract)
    assertFalse("known bug should report failure wire: $failedReply", failedReply.isOk())
    val error = failedReply["error"] as JsonObject
    assertEquals("assert", error.text("kind"))
    val failure = error["failure"] as JsonObject
    assertEquals("link-extractor-trailing-dot-on-path", failure.text("name"))
    assertEquals(true, (failure["knownBug"] as? JsonBool)?.value)
  }

  private fun toggleAction(rule: String, enabled: Boolean): JsonObject =
    jsonObj(
      "kind" to jsonStr("toggle"),
      "rule" to jsonStr(rule),
      "enabled" to jsonBool(enabled),
    )

  private fun cleanAction(scheme: String, host: String, wrapDebounce: Boolean): JsonObject =
    jsonObj(
      "kind" to jsonStr("cleanUrl"),
      "scheme" to jsonStr(scheme),
      "host" to jsonStr(host),
      "path" to jsonStr("/video/BV1xx411c7mD"),
      "wrapDebounce" to jsonBool(wrapDebounce),
      "includeSafe" to jsonBool(true),
      "includeTracking" to jsonBool(true),
    )

  private fun serve(frames: Frames): Map<Long, JsonObject> {
    val queue = ArrayDeque(frames.lines)
    val written = ArrayList<String>()
    serveTestsOn(LimiRulePipelineTearTest(), { queue.pollFirst() }, { line -> written.add(line) })
    return written.associate { line ->
      val reply = JsonParser.parse(line) as JsonObject
      reply["id"]!!.asLong!! to reply
    }
  }

  private class Frames {
    private var nextId = 1L
    val lines = ArrayList<String>()

    fun describe(): Long = add("describe")

    fun open(bug: String?): Long =
      add(
        "open",
        mapOf(
          "test" to jsonStr(LIMI_TEAR_TEST_ID),
          "seed" to jsonStr("42"),
          "nowNs" to jsonStr("1"),
          "nodes" to jsonArr(jsonStr("pipeline")),
          "urls" to JsonObject.EMPTY,
          "dataDir" to jsonStr(""),
          "bug" to (bug?.let { jsonStr(it) } ?: JsonNull),
          "restart" to JsonBool(false),
        ),
      )

    fun act(action: JsonValue): Long =
      add(
        "act",
        mapOf(
          "node" to jsonStr("pipeline"),
          "nowNs" to jsonStr("1"),
          "action" to action,
          "schedules" to JsonObject.EMPTY,
        ),
      )

    fun reply(): Long =
      add(
        "reply",
        mapOf("node" to jsonStr("pipeline"), "nowNs" to jsonStr("1"), "calls" to JsonArray.EMPTY),
      )

    fun check(): Long = add("check", mapOf("nowNs" to jsonStr("1"), "calls" to JsonArray.EMPTY))

    fun close(): Long = add("close")

    private fun add(op: String, fields: Map<String, JsonValue> = emptyMap()): Long {
      val id = nextId++
      val entries = LinkedHashMap<String, JsonValue>()
      entries["v"] = jsonInt(4)
      entries["id"] = jsonLong(id)
      entries["op"] = jsonStr(op)
      entries.putAll(fields)
      lines.add(JsonWriter.write(JsonObject(entries)))
      return id
    }
  }

  private fun JsonObject.isOk(): Boolean = (this["ok"] as? JsonBool)?.value == true

  private fun JsonObject.text(key: String): String? = (this[key] as? JsonString)?.value
}
