package personal.limi.logic.rule.cloud

import org.junit.Assert.assertEquals
import org.junit.Test
import personal.limi.logic.rules.cloud.RuleDecodeCache

class RuleDecodeCacheTest {

  @Test
  fun cachesEmptyFallbackForRepeatedMalformedPayloadAndInvalidatesOnChange() {
    var parseCalls = 0
    val cache =
      RuleDecodeCache(empty = emptyList<String>()) { raw ->
        parseCalls++
        if (raw.startsWith("bad")) throw IllegalArgumentException("corrupt")
        raw.split(",")
      }

    assertEquals(emptyList<String>(), cache.decode("bad-json"))
    assertEquals(emptyList<String>(), cache.decode("bad-json"))
    assertEquals(emptyList<String>(), cache.decode("bad-json"))
    assertEquals(1, parseCalls)

    assertEquals(listOf("a", "b"), cache.decode("a,b"))
    assertEquals(listOf("a", "b"), cache.decode("a,b"))
    assertEquals(2, parseCalls)
  }
}
