package personal.limi.logic.rules.cloud.brave

import io.ktor.http.Url
import kotlin.io.encoding.Base64
import kotlinx.serialization.Serializable
import personal.limi.logic.hasUrlScheme
import personal.limi.logic.rules.cloud.RuleDecodeCache
import personal.limi.logic.rules.cloud.UrlPattern
import personal.limi.logic.rules.cloud.cloudRulesJson

object DebounceRuleKeys {
  const val RULES = "cloud_brave_debounce_rules"
  const val VERSION_HASH = "cloud_brave_debounce_version_hash"
}

private const val MAX_DEBOUNCE_HOPS = 5
private val ALLOWED_DEBOUNCE_SCHEMES = setOf("http", "https")
private val TEMPLATE_PLACEHOLDER_REGEX = Regex("\\$(\\d+)")
private val debounceCache = RuleDecodeCache(emptyList(), ::parseDebounce)

@Serializable
data class DebounceRule(
  val include: List<String> = emptyList(),
  val exclude: List<String> = emptyList(),
  val action: String? = null,
  val param: String? = null,
  val prepend_scheme: String? = null,
  val redirect_url_template: String? = null,
) {
  val compiledInclude: List<UrlPattern> by lazy { include.map { UrlPattern.compile(it) } }
  val compiledExclude: List<UrlPattern> by lazy { exclude.map { UrlPattern.compile(it) } }
  val compiledParamRegex: Regex? by lazy {
    param?.takeIf { it.isNotBlank() }?.let { runCatching { Regex(it) }.getOrNull() }
  }
}

fun parseDebounce(body: String): List<DebounceRule> = cloudRulesJson.decodeFromString(body)

fun decodeDebounceRules(raw: String): List<DebounceRule> = debounceCache.decode(raw)

fun processDebounce(url: Url, rules: List<DebounceRule>): Url? {
  if (rules.isEmpty()) return null

  var current = url
  var debounced = false
  val visited = hashSetOf(current.toString())

  repeat(MAX_DEBOUNCE_HOPS) {
    val next = applyDebounceOnce(current, rules) ?: return if (debounced) current else null
    val nextStr = next.toString()
    if (!visited.add(nextStr)) return if (debounced) current else null
    current = next
    debounced = true
  }
  return if (debounced) current else null
}

private fun applyDebounceOnce(url: Url, rules: List<DebounceRule>): Url? {
  for (rule in rules) {
    if (!ruleMatches(url, rule.compiledInclude, rule.compiledExclude)) continue
    val target = resolveDebounceTarget(url, rule) ?: continue
    return target
  }
  return null
}

private fun resolveDebounceTarget(url: Url, rule: DebounceRule): Url? {
  val action = rule.action?.trim() ?: return null
  if (action.isEmpty()) return null
  val actionTokens = action.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }

  return try {
    when {
      "redirect" in actionTokens -> {
        val paramName = rule.param?.takeIf { it.isNotBlank() } ?: return null
        val raw = findParameterIgnoreCase(url, paramName) ?: return null
        if (raw.isBlank()) return null
        val decoded = if ("base64" in actionTokens) decodeBase64Url(raw) else raw
        val target = decoded ?: return null
        buildTargetUrl(target)
      }
      actionTokens == listOf("regex-path") || actionTokens == listOf("regex-path-template") -> {
        val regex = rule.compiledParamRegex ?: return null
        val match = regex.find(url.encodedPath) ?: return null
        val captures = match.groupValues.drop(1)
        if (captures.isEmpty()) return null
        val raw =
          if (actionTokens.first() == "regex-path") {
            val scheme = rule.prepend_scheme?.trim()?.ifEmpty { null } ?: "https"
            "$scheme://${captures.joinToString("/")}"
          } else {
            val template = rule.redirect_url_template ?: return null
            TEMPLATE_PLACEHOLDER_REGEX.replace(template) { placeholder ->
              val index = placeholder.groupValues[1].toIntOrNull()?.minus(1)
              if (index != null && index in captures.indices) captures[index] else placeholder.value
            }
          }
        val withQuery =
          if (url.encodedQuery.isNotEmpty() && "?" !in raw) {
            "$raw?${url.encodedQuery}"
          } else raw
        buildTargetUrl(withQuery)
      }
      else -> null
    }
  } catch (_: Exception) {
    null
  }
}

private fun findParameterIgnoreCase(url: Url, paramName: String): String? {
  url.parameters[paramName]?.let {
    return it
  }
  val matchKey = url.parameters.names().firstOrNull { it.equals(paramName, ignoreCase = true) }
  return matchKey?.let { url.parameters[it] }
}

private fun buildTargetUrl(raw: String): Url? {
  val trimmed = raw.trim()
  if (trimmed.isEmpty() || trimmed.any { it.code < 0x20 || it.code == 0x7F }) return null
  val withScheme =
    when {
      trimmed.startsWith("//") -> "https:$trimmed"
      hasUrlScheme(trimmed) -> trimmed
      else -> "https://$trimmed"
    }
  val parsed = runCatching { Url(withScheme) }.getOrNull() ?: return null
  if (parsed.protocol.name.lowercase() !in ALLOWED_DEBOUNCE_SCHEMES) return null
  val host = parsed.host.lowercase()
  if (host.isEmpty()) return null
  if (host == "localhost" && !trimmed.lowercase().contains("localhost")) return null
  return parsed
}

private fun decodeBase64Url(raw: String): String? {
  val trimmed = raw.trim()
  if (trimmed.isEmpty()) return null
  return try {
    val normalized = trimmed.replace('-', '+').replace('_', '/')
    val paddingNeeded = (4 - normalized.length % 4) % 4
    val padded = if (paddingNeeded > 0) normalized + "=".repeat(paddingNeeded) else normalized
    Base64.decode(padded).decodeToString()
  } catch (_: Exception) {
    null
  }
}
