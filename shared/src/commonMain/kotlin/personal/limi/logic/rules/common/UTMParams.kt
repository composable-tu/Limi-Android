package personal.limi.logic.rules.common

import io.ktor.http.Parameters
import io.ktor.http.URLBuilder
import io.ktor.http.Url

private val UTM_PARAMS =
  setOf("utm_source", "utm_medium", "utm_campaign", "utm_term", "utm_content")

fun processUTMParams(url: Url): Url {
  val filteredParameters = Parameters.build {
    url.parameters.forEach { key, values ->
      if (key.lowercase() !in UTM_PARAMS) appendAll(key, values)
    }
  }

  return URLBuilder(url)
    .apply {
      parameters.clear()
      parameters.appendAll(filteredParameters)
    }
    .build()
}
