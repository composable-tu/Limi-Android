package personal.limi.logic.rules.cloud.brave

import io.ktor.http.Url
import personal.limi.logic.rules.cloud.RuleDecodeCache
import personal.limi.logic.rules.cloud.cloudRulesJson

object QueryFilterRuleKeys {
  const val RULES = "cloud_brave_query_filter_rules"
  const val VERSION_HASH = "cloud_brave_query_filter_version_hash"
}

private val queryFilterCache = RuleDecodeCache(emptyList(), ::parseQueryFilter)

fun parseQueryFilter(body: String): List<BraveQueryRule> = cloudRulesJson.decodeFromString(body)

fun decodeQueryFilterRules(raw: String): List<BraveQueryRule> = queryFilterCache.decode(raw)

fun processQueryFilter(url: Url, rules: List<BraveQueryRule>): Url = processQueryRules(url, rules)
