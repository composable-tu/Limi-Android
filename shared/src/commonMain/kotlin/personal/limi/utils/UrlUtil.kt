package personal.limi.utils

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.http.Url
import io.ktor.http.authority
import io.ktor.http.isSuccess
import personal.limi.logic.ensureUrlScheme
import personal.limi.logic.hasUrlScheme

private const val MAX_REDIRECTS = 10
private const val REDIRECT_CONNECT_TIMEOUT_MS = 8_000L
private const val REDIRECT_SOCKET_TIMEOUT_MS = 10_000L
private const val REDIRECT_REQUEST_TIMEOUT_MS = 12_000L

/** 获取重定向的 url */
suspend fun getRedirectsUrl(url: Url): Url {
  val client =
    HttpClient(CIO) {
      followRedirects = false
      install(HttpTimeout) {
        requestTimeoutMillis = REDIRECT_REQUEST_TIMEOUT_MS
        connectTimeoutMillis = REDIRECT_CONNECT_TIMEOUT_MS
        socketTimeoutMillis = REDIRECT_SOCKET_TIMEOUT_MS
      }
    }
  try {
    var current = url
    repeat(MAX_REDIRECTS) {
      val response = client.get(current)
      when {
        response.status.value in 300..399 -> {
          val redirectUrl = response.headers["Location"] ?: throw Exception("重定向缺少 Location 头")
          current = resolveRedirect(current, redirectUrl)
        }

        response.status.isSuccess() -> return current
        else -> throw Exception("未知的错误")
      }
    }
    throw Exception("重定向次数过多")
  } finally {
    client.close()
  }
}

internal fun resolveRedirect(current: Url, location: String): Url {
  val trimmed = location.trim()
  return when {
    trimmed.startsWith("//") -> Url("${current.protocol.name}:$trimmed")
    hasUrlScheme(trimmed) -> Url(trimmed)
    trimmed.startsWith("/") -> Url("${current.protocol.name}://${current.authority}$trimmed")
    trimmed.startsWith("?") ->
      Url("${current.protocol.name}://${current.authority}${current.encodedPath}$trimmed")
    trimmed.startsWith("#") -> {
      val query = if (current.encodedQuery.isEmpty()) "" else "?${current.encodedQuery}"
      Url("${current.protocol.name}://${current.authority}${current.encodedPath}$query$trimmed")
    }
    trimmed.substringBefore('?').substringBefore('#').contains('/') ->
      resolveRelativePath(current, trimmed)
    else -> Url(ensureUrlScheme(trimmed))
  }
}

/** 将不带协议、不以 / 开头的相对路径 Location 基于当前 URL 的路径目录解析 */
private fun resolveRelativePath(current: Url, location: String): Url {
  val basePath = current.encodedPath
  val dir =
    if (basePath.endsWith('/')) {
      basePath
    } else {
      basePath.substringBeforeLast('/', "") + "/"
    }
  return Url("${current.protocol.name}://${current.authority}$dir$location")
}
