package personal.limi.logic.rules.cloud.firefox

import io.ktor.http.Parameters
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import kotlinx.serialization.Serializable
import personal.limi.logic.rules.cloud.cloudRulesJson

object FirefoxRuleKeys {
  const val QUERY_STRIPPING_STRIP_LIST = "cloud_query_stripping_strip_list"
  const val QUERY_STRIPPING_ALLOW_LIST = "cloud_query_stripping_allow_list"
  const val QUERY_STRIPPING_LAST_MODIFIED = "cloud_query_stripping_last_modified"
}

@Serializable
data class QueryStrippingRecord(
  val stripList: List<String> = emptyList(),
  val allowList: List<String> = emptyList(),
  val last_modified: Long = 0L,
  val deleted: Boolean = false,
)

@Serializable data class QueryStrippingResponse(val data: List<QueryStrippingRecord> = emptyList())

data class QueryStrippingData(
  val stripList: Set<String>,
  val allowList: Set<String>,
  val lastModified: Long,
)

fun parseQueryStrippingRecords(body: String): QueryStrippingData {
  val response = cloudRulesJson.decodeFromString<QueryStrippingResponse>(body)
  val activeRecords = response.data.filterNot { it.deleted }
  return QueryStrippingData(
    stripList =
      activeRecords
        .flatMap { it.stripList }
        .map { it.trim().lowercase() }
        .filter { it.isNotEmpty() }
        .toSet(),
    allowList =
      activeRecords
        .flatMap { it.allowList }
        .map { it.trim().lowercase() }
        .filter { it.isNotEmpty() }
        .toSet(),
    lastModified = response.data.maxOfOrNull { it.last_modified } ?: 0L,
  )
}

fun processQueryStripping(url: Url, stripList: Set<String>, allowList: Set<String>): Url {
  if (stripList.isEmpty()) return url
  val host = url.host.lowercase()
  val isAllowed = allowList.any { rawAllowed ->
    val allowed = rawAllowed.trim().lowercase()
    allowed.isNotEmpty() && (host == allowed || host.endsWith(".$allowed"))
  }
  if (isAllowed) return url

  val normalizedStripList =
    stripList.mapNotNull { it.trim().lowercase().takeIf { key -> key.isNotEmpty() } }.toSet()
  if (normalizedStripList.isEmpty()) return url

  var changed = false
  val filteredParameters = Parameters.build {
    url.parameters.forEach { key, values ->
      if (key.lowercase() in normalizedStripList) changed = true else appendAll(key, values)
    }
  }
  if (!changed) return url

  return URLBuilder(url)
    .apply {
      parameters.clear()
      parameters.appendAll(filteredParameters)
    }
    .build()
}
