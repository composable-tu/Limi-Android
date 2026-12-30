package personal.limi.logic.rules.cloud

import io.ktor.http.Url

class UrlPattern
private constructor(
  private val schemePattern: String,
  private val hostMatcher: HostMatcher,
  private val pathRegex: Regex?,
  private val neverMatches: Boolean,
) {
  fun matches(url: Url): Boolean {
    if (neverMatches) return false

    if (schemePattern != "*" && !url.protocol.name.equals(schemePattern, ignoreCase = true)) {
      return false
    }

    val host = url.host.lowercase()
    if (!hostMatcher.matches(host)) return false

    if (pathRegex != null && !pathRegex.matches(url.pathWithQuery())) return false
    return true
  }

  private sealed interface HostMatcher {
    fun matches(host: String): Boolean

    data object AnyHost : HostMatcher {
      override fun matches(host: String): Boolean = host.isNotEmpty()
    }

    data class Exact(val expected: String) : HostMatcher {
      override fun matches(host: String): Boolean = host == expected
    }

    data class SubdomainOrExact(val suffix: String) : HostMatcher {
      override fun matches(host: String): Boolean = host == suffix || host.endsWith(".$suffix")
    }

    data class Wildcard(val regex: Regex) : HostMatcher {
      override fun matches(host: String): Boolean = host.isNotEmpty() && regex.matches(host)
    }
  }

  companion object {
    fun compile(pattern: String): UrlPattern {
      val trimmed = pattern.trim()
      val schemeSeparator = trimmed.indexOf("://")
      if (schemeSeparator <= 0) {
        return UrlPattern("", HostMatcher.Exact(""), null, neverMatches = true)
      }
      val schemePattern = trimmed.substring(0, schemeSeparator)
      val rest = trimmed.substring(schemeSeparator + 3)
      val slashIndex = rest.indexOf('/')
      val hostPattern = (if (slashIndex < 0) rest else rest.substring(0, slashIndex)).lowercase()
      if (hostPattern.isEmpty()) {
        return UrlPattern("", HostMatcher.Exact(""), null, neverMatches = true)
      }
      val pathPattern = if (slashIndex < 0) "" else rest.substring(slashIndex)
      return UrlPattern(
        schemePattern = schemePattern,
        hostMatcher = compileHostMatcher(hostPattern),
        pathRegex = if (pathPattern.isEmpty()) null else globToRegex(pathPattern),
        neverMatches = false,
      )
    }

    private fun compileHostMatcher(hostPattern: String): HostMatcher =
      when {
        hostPattern == "*" -> HostMatcher.AnyHost
        '*' !in hostPattern -> HostMatcher.Exact(hostPattern)
        hostPattern.startsWith("*.") && '*' !in hostPattern.substring(2) ->
          HostMatcher.SubdomainOrExact(hostPattern.substring(2))
        else -> HostMatcher.Wildcard(hostGlobToRegex(hostPattern))
      }

    private fun hostGlobToRegex(hostPattern: String): Regex {
      val hasLeadingSubdomainWildcard = hostPattern.startsWith("*.")
      val body = if (hasLeadingSubdomainWildcard) hostPattern.substring(2) else hostPattern
      val regex = buildString {
        append('^')
        if (hasLeadingSubdomainWildcard) append("(?:.+\\.)?")
        for (c in body) {
          if (c == '*') append(".*") else append(Regex.escape(c.toString()))
        }
        append('$')
      }
      return Regex(regex)
    }

    private fun globToRegex(pattern: String): Regex {
      val regex = buildString {
        append('^')
        for (c in pattern) {
          if (c == '*') append(".*") else append(Regex.escape(c.toString()))
        }
        append('$')
      }
      return Regex(regex)
    }
  }
}

fun matchesPattern(url: Url, pattern: String): Boolean = UrlPattern.compile(pattern).matches(url)

private fun Url.pathWithQuery(): String {
  val normalizedPath = encodedPath.ifEmpty { "/" }
  return if (encodedQuery.isEmpty()) normalizedPath else "$normalizedPath?$encodedQuery"
}
