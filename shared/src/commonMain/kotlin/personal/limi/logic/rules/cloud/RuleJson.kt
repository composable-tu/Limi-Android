package personal.limi.logic.rules.cloud

import kotlin.concurrent.Volatile
import kotlinx.serialization.json.Json

val cloudRulesJson = Json {
  ignoreUnknownKeys = true
  coerceInputValues = true
  isLenient = true
}

/**
 * Thread-safe single-entry cache for decoded cloud rules keyed by their persisted JSON payload.
 *
 * Avoids re-parsing JSON and re-compiling regexes/patterns on every `processUrl` call while
 * automatically invalidating whenever the stored rule string changes, and safely falling back to
 * [empty] if persisted data is ever corrupted.
 */
internal class RuleDecodeCache<T>(
  private val empty: T,
  private val parse: (String) -> T,
) {
  @Volatile private var cached: Pair<String, T>? = null

  fun decode(raw: String): T {
    if (raw.isBlank()) return empty
    val snapshot = cached
    if (snapshot != null && snapshot.first == raw) return snapshot.second
    val parsed = runCatching { parse(raw) }.getOrNull() ?: return empty
    cached = raw to parsed
    return parsed
  }
}
