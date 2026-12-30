package personal.limi.utils

import io.ktor.http.Url

private const val URL_PATTERN =
  """(https?://)?(www\.)?[-a-zA-Z0-9@:%._+~#=]{1,256}\.[a-zA-Z][a-zA-Z0-9()]{0,5}\b([-a-zA-Z0-9()@:%_+.~#?&/=]*)"""

private val regex = Regex(URL_PATTERN)

private val TRAILING_PUNCTUATION = charArrayOf('.', ':')

/**
 * 提取文本中的链接
 *
 * @param text 待处理的文本
 * @param validateUrls 是否验证链接
 * @param truncateNonAscii 是否截断非 ASCII 字符
 */
fun extractUrlList(
  text: String,
  validateUrls: Boolean = true,
  truncateNonAscii: Boolean = false,
): List<String> {
  return findUrlMatches(text, validateUrls, truncateNonAscii)
    .map { it.url }
    .distinct() // 确保截断后相同的链接只出现一次
}

/**
 * 在单次扫描中按提取出的原始位置将文本中的链接替换为目标链接，避免短链接作为长链接前缀时发生误替换或链式二次替换。
 *
 * @param text 待处理的原始文本
 * @param replacements 规范化链接到清洗后链接的映射
 * @param validateUrls 是否验证链接
 * @param truncateNonAscii 是否截断非 ASCII 字符
 */
fun replaceExtractedUrls(
  text: String,
  replacements: Map<String, String>,
  validateUrls: Boolean = true,
  truncateNonAscii: Boolean = false,
): String {
  if (text.isEmpty() || replacements.isEmpty()) return text
  val matches = findUrlMatches(text, validateUrls, truncateNonAscii)
  if (matches.isEmpty()) return text

  val result = StringBuilder(text.length)
  var cursor = 0
  for (match in matches) {
    if (match.start < cursor) continue
    val replacement = replacements[match.url] ?: continue
    result.append(text, cursor, match.start)
    result.append(replacement)
    cursor = match.endExclusive
  }
  if (cursor == 0) return text
  result.append(text, cursor, text.length)
  return result.toString()
}

private data class ExtractedUrlMatch(
  val url: String,
  val start: Int,
  val endExclusive: Int,
)

private fun findUrlMatches(
  text: String,
  validateUrls: Boolean,
  truncateNonAscii: Boolean,
): List<ExtractedUrlMatch> {
  // 预先将非 ASCII 字符与常见非 URL 包裹字符 1:1 替换为空格，保持与原文字符索引完全一致
  val preProcessedText =
    buildString(text.length) {
      for (char in text) {
        val masked =
          when {
            truncateNonAscii && !char.isAscii() -> ' '
            char in NON_URL_DELIMITER_CHARS -> ' '
            else -> char
          }
        append(masked)
      }
    }

  val results = mutableListOf<ExtractedUrlMatch>()
  for (match in regex.findAll(preProcessedText)) {
    var start = match.range.first
    var endExclusive = match.range.last + 1

    while (start < endExclusive && text[start].isWhitespace()) start++
    while (endExclusive > start && text[endExclusive - 1].isWhitespace()) endExclusive--

    // 剥离句末英文标点（.、...、:）以及无查询内容的末尾孤立 ?
    while (endExclusive > start) {
      val last = text[endExclusive - 1]
      if (last in TRAILING_PUNCTUATION) {
        endExclusive--
      } else if (last == '?' && text.indexOf('?', start) == endExclusive - 1) {
        endExclusive--
      } else {
        break
      }
    }

    if (start >= endExclusive) continue
    val normalized = removeTrailingDotFromHost(text.substring(start, endExclusive))
    if (normalized.isEmpty()) continue
    if (validateUrls && !isValidUrl(normalized)) continue
    results += ExtractedUrlMatch(url = normalized, start = start, endExclusive = endExclusive)
  }
  return results
}

private val NON_URL_DELIMITER_CHARS = setOf('<', '>', '(', ')', '[', ']', '{', '}')

/** 验证URL是否能被正确解析 */
private fun isValidUrl(url: String): Boolean {
  return try {
    val formattedUrl =
      if (!url.startsWith("http://") && !url.startsWith("https://")) {
        "http://$url"
      } else url
    val parsedUrl = Url(formattedUrl)

    // 主机名必须包含点（用于无协议 URL，如 www.example.com）
    if (!url.startsWith("http://") && !url.startsWith("https://") && !parsedUrl.host.contains('.'))
      return false

    // 过滤纯数字 TLD（如 .123）
    val tld = parsedUrl.host.substringAfterLast('.', "")
    if (tld.isNotEmpty() && tld.all { it.isDigit() }) return false
    true
  } catch (_: Exception) {
    false
  }
}

/** 移除链接主机名末尾的点 */
private fun removeTrailingDotFromHost(url: String): String {
  return try {
    // 如果URL没有协议，临时添加一个以便正确解析
    val formattedUrl =
      if (!url.startsWith("http://") && !url.startsWith("https://")) {
        "http://$url"
      } else url

    val parsedUrl = Url(formattedUrl)
    val host = parsedUrl.host

    // 如果主机名以点结尾，则移除所有尾部点
    if (host.endsWith(".")) {
      val cleanedHost = host.trimEnd('.')
      // 重新构建URL，替换清理后的主机名
      url.replaceFirst(host, cleanedHost)
    } else url
  } catch (_: Exception) {
    // 如果解析失败，返回原始URL
    url
  }
}
