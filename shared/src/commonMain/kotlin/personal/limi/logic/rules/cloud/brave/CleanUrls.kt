package personal.limi.logic.rules.cloud.brave

import io.ktor.http.Url
import personal.limi.logic.rules.cloud.RuleDecodeCache
import personal.limi.logic.rules.cloud.cloudRulesJson

object CleanUrlsRuleKeys {
  const val RULES = "cloud_brave_clean_urls_rules"
  const val VERSION_HASH = "cloud_brave_clean_urls_version_hash"
}

private val cleanUrlsCache = RuleDecodeCache(emptyList(), ::parseCleanUrls)

fun parseCleanUrls(body: String): List<BraveQueryRule> = cloudRulesJson.decodeFromString(body)

fun decodeCleanUrlsRules(raw: String): List<BraveQueryRule> = cleanUrlsCache.decode(raw)

fun processCleanUrls(url: Url, rules: List<BraveQueryRule>): Url = processQueryRules(url, rules)
