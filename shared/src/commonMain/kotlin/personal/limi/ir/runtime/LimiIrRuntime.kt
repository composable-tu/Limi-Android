package personal.limi.ir.runtime

import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.encodedPath
import kotlin.io.encoding.Base64
import personal.limi.ir.model.IrAction
import personal.limi.ir.model.IrAppliedRuleTrace
import personal.limi.ir.model.IrBundle
import personal.limi.ir.model.IrCleanResult
import personal.limi.ir.model.IrConflictPolicy
import personal.limi.ir.model.IrHostMatcher
import personal.limi.ir.model.IrParamMatcher
import personal.limi.ir.model.IrParamTarget
import personal.limi.ir.model.IrRedirectExtractor
import personal.limi.ir.model.IrRule
import personal.limi.ir.model.IrSource
import personal.limi.ir.model.IrSourceExemption
import personal.limi.ir.model.IrUrlMatcher
import personal.limi.ir.model.RuleOverrides
import personal.limi.logic.applyOriginalSchemeStyle
import personal.limi.logic.ensureUrlScheme
import personal.limi.logic.hasUrlScheme
import personal.limi.utils.resolveRedirect

/** Optional platform I/O hook for network-backed redirect expansion (`b23.tv`, `tb.cn`, etc.). */
interface IrNetworkResolver {
  /** Performs a single non-redirecting HTTP request and returns the `Location` header if 3xx. */
  suspend fun fetchRedirectLocation(url: Url): String?

  /** Fetches the HTTP response body text (used by `NetworkBodyRegex`, e.g. `tb.cn`). */
  suspend fun fetchBodyText(url: Url): String?
}

/**
 * Pure Back-End Runtime that materializes a declarative [IrBundle] into in-memory Host inverted
 * indexes, O(1) global exact-parameter maps, and lazily compiled regexes, then executes the
 * deterministic 3-stage cleaning pipeline.
 */
class LimiIrRuntime(val bundle: IrBundle) {

  private val globalExactQuery = HashMap<String, MutableList<CompiledRule>>()
  private val globalExactFragment = HashMap<String, MutableList<CompiledRule>>()
  private val globalPrefixRules = ArrayList<CompiledRule>()

  private val hostExactBuckets = HashMap<String, MutableRuntimeBucket>()
  private val hostSuffixBuckets = HashMap<String, MutableRuntimeBucket>()
  private val hostStemBuckets = HashMap<String, MutableRuntimeBucket>()
  private val globalBucket = MutableRuntimeBucket()
  private val fallbackBucket = MutableRuntimeBucket()

  private val exemptionExactBuckets = HashMap<String, MutableList<CompiledExemption>>()
  private val exemptionSuffixBuckets = HashMap<String, MutableList<CompiledExemption>>()
  private val exemptionFallback = ArrayList<CompiledExemption>()

  init {
    for (exemption in bundle.sourceExemptions) {
      val compiled = CompiledExemption(exemption)
      when (val scope = exemption.scope) {
        is IrUrlMatcher.Structured ->
          when (val host = scope.host) {
            is IrHostMatcher.Exact ->
              exemptionExactBuckets.getOrPut(host.host) { ArrayList() } += compiled
            is IrHostMatcher.Suffix ->
              exemptionSuffixBuckets.getOrPut(host.suffix) { ArrayList() } += compiled
            else -> exemptionFallback += compiled
          }
        else -> exemptionFallback += compiled
      }
    }

    for (rule in bundle.rules) {
      val compiled = CompiledRule(rule)
      val action = rule.action

      // Fast path: global exact/prefix StripParam with no excludes
      if (
        rule.scope == IrUrlMatcher.AnyUrl &&
          rule.excludes.isEmpty() &&
          action is IrAction.StripParam &&
          action.valuePattern == null
      ) {
        when (val matcher = action.matcher) {
          is IrParamMatcher.Exact -> {
            if (action.target == IrParamTarget.QUERY || action.target == IrParamTarget.BOTH) {
              globalExactQuery.getOrPut(matcher.name) { ArrayList() } += compiled
            }
            if (action.target == IrParamTarget.FRAGMENT || action.target == IrParamTarget.BOTH) {
              globalExactFragment.getOrPut(matcher.name) { ArrayList() } += compiled
            }
            continue
          }
          is IrParamMatcher.Prefix -> {
            globalPrefixRules += compiled
            continue
          }
          is IrParamMatcher.RegexParam -> Unit
        }
      }

      val indexTargets = extractIndexKeys(rule.scope)
      if (indexTargets.isEmpty()) {
        fallbackBucket.add(compiled)
      } else {
        for (target in indexTargets) {
          when (target) {
            IndexKey.Global -> globalBucket.add(compiled)
            is IndexKey.Exact ->
              hostExactBuckets.getOrPut(target.host) { MutableRuntimeBucket() }.add(compiled)
            is IndexKey.Suffix ->
              hostSuffixBuckets.getOrPut(target.suffix) { MutableRuntimeBucket() }.add(compiled)
            is IndexKey.Stem ->
              hostStemBuckets.getOrPut(target.stem) { MutableRuntimeBucket() }.add(compiled)
          }
        }
      }
    }

    // Ensure deterministic redirect ordering inside every bucket
    globalBucket.sortRedirects()
    fallbackBucket.sortRedirects()
    hostExactBuckets.values.forEach { it.sortRedirects() }
    hostSuffixBuckets.values.forEach { it.sortRedirects() }
    hostStemBuckets.values.forEach { it.sortRedirects() }
  }

  /** Synchronous pure URL cleaning (runs all local rules; skips network-backed short links). */
  fun cleanUrlSync(
    urlString: String,
    activeMask: Int,
    overrides: RuleOverrides = RuleOverrides(),
    conflictPolicy: IrConflictPolicy = IrConflictPolicy.PER_SOURCE_EXACT,
    collectTrace: Boolean = false,
  ): IrCleanResult {
    if (urlString.isBlank() || activeMask == 0) {
      return IrCleanResult(cleanedUrl = urlString, changed = false)
    }

    val hadScheme = hasUrlScheme(urlString)
    val initialUrl =
      runCatching { Url(ensureUrlScheme(urlString)) }.getOrNull()
        ?: return IrCleanResult(cleanedUrl = urlString, changed = false)

    val traces = if (collectTrace) ArrayList<IrAppliedRuleTrace>() else null
    var current = initialUrl

    // Stage 1: local redirect fixpoint loop
    current = runLocalRedirects(current, activeMask, overrides, conflictPolicy, traces)

    // Stage 2: host / path / raw rewrites
    current = runRewrites(current, activeMask, overrides, conflictPolicy, traces)

    // Stage 3: single-pass query & fragment filtering
    current = runParamAndFragmentRules(current, activeMask, overrides, conflictPolicy, traces)

    val styled = applyOriginalSchemeStyle(current.toString(), hadScheme).ifEmpty { urlString }
    return IrCleanResult(
      cleanedUrl = styled,
      changed = styled != urlString,
      traces = traces ?: emptyList(),
    )
  }

  /**
   * Full suspend URL cleaning supporting both local rules and network-backed short-link expansion.
   */
  suspend fun cleanUrl(
    urlString: String,
    activeMask: Int,
    overrides: RuleOverrides = RuleOverrides(),
    conflictPolicy: IrConflictPolicy = IrConflictPolicy.PER_SOURCE_EXACT,
    networkResolver: IrNetworkResolver? = null,
    collectTrace: Boolean = false,
  ): IrCleanResult {
    if (networkResolver == null) {
      return cleanUrlSync(urlString, activeMask, overrides, conflictPolicy, collectTrace)
    }
    if (urlString.isBlank() || activeMask == 0) {
      return IrCleanResult(cleanedUrl = urlString, changed = false)
    }

    val hadScheme = hasUrlScheme(urlString)
    val initialUrl =
      runCatching { Url(ensureUrlScheme(urlString)) }.getOrNull()
        ?: return IrCleanResult(cleanedUrl = urlString, changed = false)

    val traces = if (collectTrace) ArrayList<IrAppliedRuleTrace>() else null
    var current = initialUrl

    // Stage 1: combined local + network redirect fixpoint loop
    current =
      runRedirectsWithNetwork(
        initial = current,
        activeMask = activeMask,
        overrides = overrides,
        conflictPolicy = conflictPolicy,
        networkResolver = networkResolver,
        traces = traces,
      )

    // Stage 2: host / path / raw rewrites
    current = runRewrites(current, activeMask, overrides, conflictPolicy, traces)

    // Stage 3: single-pass query & fragment filtering
    current = runParamAndFragmentRules(current, activeMask, overrides, conflictPolicy, traces)

    val styled = applyOriginalSchemeStyle(current.toString(), hadScheme).ifEmpty { urlString }
    return IrCleanResult(
      cleanedUrl = styled,
      changed = styled != urlString,
      traces = traces ?: emptyList(),
    )
  }

  private fun runLocalRedirects(
    initial: Url,
    activeMask: Int,
    overrides: RuleOverrides,
    conflictPolicy: IrConflictPolicy,
    traces: MutableList<IrAppliedRuleTrace>?,
  ): Url {
    var current = initial
    val visited = hashSetOf(current.toString())
    repeat(MAX_REDIRECT_HOPS) {
      val currentString = current.toString()
      val exemptMask = computeSourceExemptMask(current, currentString, activeMask)
      val next =
        findNextLocalRedirect(
          current,
          currentString,
          activeMask,
          exemptMask,
          overrides,
          conflictPolicy,
          traces,
        ) ?: return current
      val nextString = next.toString()
      if (!visited.add(nextString)) return current
      current = next
    }
    return current
  }

  private suspend fun runRedirectsWithNetwork(
    initial: Url,
    activeMask: Int,
    overrides: RuleOverrides,
    conflictPolicy: IrConflictPolicy,
    networkResolver: IrNetworkResolver,
    traces: MutableList<IrAppliedRuleTrace>?,
  ): Url {
    var current = initial
    val visited = hashSetOf(current.toString())
    repeat(MAX_REDIRECT_HOPS) {
      val currentString = current.toString()
      val exemptMask = computeSourceExemptMask(current, currentString, activeMask)
      val localNext =
        findNextLocalRedirect(
          current,
          currentString,
          activeMask,
          exemptMask,
          overrides,
          conflictPolicy,
          traces,
        )
      val next =
        localNext
          ?: findNextNetworkRedirect(
            url = current,
            urlString = currentString,
            activeMask = activeMask,
            exemptMask = exemptMask,
            overrides = overrides,
            conflictPolicy = conflictPolicy,
            networkResolver = networkResolver,
            traces = traces,
          )
          ?: return current
      val nextString = next.toString()
      if (!visited.add(nextString)) return current
      current = next
    }
    return current
  }

  private fun findNextLocalRedirect(
    url: Url,
    urlString: String,
    activeMask: Int,
    exemptMask: Int,
    overrides: RuleOverrides,
    conflictPolicy: IrConflictPolicy,
    traces: MutableList<IrAppliedRuleTrace>?,
  ): Url? {
    val buckets = collectCandidateBuckets(url.host.lowercase())
    var bestRule: CompiledRule? = null
    var bestTarget: Url? = null

    for (bucket in buckets) {
      for (rule in bucket.localRedirects) {
        val effMask = rule.effectiveActiveMask(activeMask, overrides)
        if (!isEffective(effMask, activeMask, exemptMask, conflictPolicy)) continue
        if (bestRule != null && rule.rule.priority < bestRule.rule.priority) continue
        if (!rule.matches(url, urlString)) continue
        val target = resolveLocalRedirect(url, urlString, rule) ?: continue
        if (bestRule == null || rule.rule.priority > bestRule.rule.priority) {
          bestRule = rule
          bestTarget = target
        }
      }
    }

    if (bestRule != null && bestTarget != null) {
      traces?.add(
        IrAppliedRuleTrace(
          stage = "redirect",
          ruleId = bestRule.rule.id,
          sourceMask = bestRule.rule.sourceMask,
          detail = bestTarget.toString(),
        ),
      )
    }
    return bestTarget
  }

  private suspend fun findNextNetworkRedirect(
    url: Url,
    urlString: String,
    activeMask: Int,
    exemptMask: Int,
    overrides: RuleOverrides,
    conflictPolicy: IrConflictPolicy,
    networkResolver: IrNetworkResolver,
    traces: MutableList<IrAppliedRuleTrace>?,
  ): Url? {
    val buckets = collectCandidateBuckets(url.host.lowercase())
    for (bucket in buckets) {
      for (rule in bucket.networkRedirects) {
        val effMask = rule.effectiveActiveMask(activeMask, overrides)
        if (!isEffective(effMask, activeMask, exemptMask, conflictPolicy)) continue
        if (!rule.matches(url, urlString)) continue
        val action = rule.rule.action as IrAction.UnwrapRedirect
        val rawTarget =
          when (val extractor = action.extractor) {
            IrRedirectExtractor.NetworkLocation -> networkResolver.fetchRedirectLocation(url)
            is IrRedirectExtractor.NetworkBodyRegex -> {
              val body = networkResolver.fetchBodyText(url) ?: continue
              rule.extractorRegex?.find(body)?.groupValues?.getOrNull(1)
            }
            else -> null
          } ?: continue
        val resolved =
          resolveRelativeOrAbsoluteTarget(url, rawTarget, action.allowedSchemes) ?: continue
        traces?.add(
          IrAppliedRuleTrace(
            stage = "network_redirect",
            ruleId = rule.rule.id,
            sourceMask = rule.rule.sourceMask,
            detail = resolved.toString(),
          ),
        )
        return resolved
      }
    }
    return null
  }

  private fun runRewrites(
    initial: Url,
    activeMask: Int,
    overrides: RuleOverrides,
    conflictPolicy: IrConflictPolicy,
    traces: MutableList<IrAppliedRuleTrace>?,
  ): Url {
    var current = initial
    var currentString = current.toString()
    val buckets = collectCandidateBuckets(current.host.lowercase())
    val exemptMask = computeSourceExemptMask(current, currentString, activeMask)
    val seenRuleIds = HashSet<String>()

    for (bucket in buckets) {
      for (rule in bucket.rewrites) {
        if (!seenRuleIds.add(rule.rule.id)) continue
        val effMask = rule.effectiveActiveMask(activeMask, overrides)
        if (!isEffective(effMask, activeMask, exemptMask, conflictPolicy)) continue
        if (!rule.matches(current, currentString)) continue

        val updated =
          when (val action = rule.rule.action) {
            is IrAction.HostRewrite -> {
              runCatching {
                URLBuilder(current)
                  .apply {
                    host = action.newHost
                    if (!action.pathPrefix.isNullOrEmpty()) {
                      val curPath = current.encodedPath.ifEmpty { "/" }
                      encodedPath =
                        if (curPath.startsWith(action.pathPrefix)) curPath
                        else action.pathPrefix + curPath
                    }
                  }
                  .build()
              }
                .getOrNull()
            }
            is IrAction.PathRewrite -> {
              val regex = rule.actionRegex ?: continue
              val curPath = current.encodedPath
              val newPath =
                runCatching { regex.replace(curPath, action.replacement) }.getOrNull() ?: continue
              if (newPath == curPath) null
              else
                runCatching { URLBuilder(current).apply { encodedPath = newPath }.build() }
                  .getOrNull()
            }
            is IrAction.RawRewrite -> {
              val regex = rule.actionRegex ?: continue
              val candidate =
                runCatching { regex.replace(currentString, action.replacement) }.getOrNull()
                  ?: continue
              if (candidate == currentString) null else runCatching { Url(candidate) }.getOrNull()
            }
            else -> null
          }

        if (updated != null && updated.toString() != currentString) {
          current = updated
          currentString = updated.toString()
          traces?.add(
            IrAppliedRuleTrace(
              stage = "rewrite",
              ruleId = rule.rule.id,
              sourceMask = rule.rule.sourceMask,
              detail = currentString,
            ),
          )
        }
      }
    }
    return current
  }

  private fun runParamAndFragmentRules(
    url: Url,
    activeMask: Int,
    overrides: RuleOverrides,
    conflictPolicy: IrConflictPolicy,
    traces: MutableList<IrAppliedRuleTrace>?,
  ): Url {
    val hasQuery = !url.parameters.isEmpty()
    val hasFragment = url.encodedFragment.isNotEmpty()
    if (!hasQuery && !hasFragment) return url

    val urlString = url.toString()
    val host = url.host.lowercase()
    val exemptMask = computeSourceExemptMask(url, urlString, activeMask)
    val buckets = collectCandidateBuckets(host)

    // Collect matched whitelist rules and scoped/dynamic strip rules once per URL
    val activeQueryWhitelists = ArrayList<CompiledRule>()
    val activeFragmentWhitelists = ArrayList<CompiledRule>()
    val matchedQueryStrips = ArrayList<CompiledRule>()
    val matchedFragmentStrips = ArrayList<CompiledRule>()
    val seenIds = HashSet<String>()

    for (bucket in buckets) {
      for (rule in bucket.whitelists) {
        if (!seenIds.add(rule.rule.id)) continue
        val effMask = rule.effectiveActiveMask(activeMask, overrides)
        if (!isEffective(effMask, activeMask, exemptMask, conflictPolicy)) continue
        if (!rule.matches(url, urlString)) continue
        val action = rule.rule.action as IrAction.RetainParams
        if (action.target == IrParamTarget.QUERY || action.target == IrParamTarget.BOTH) {
          activeQueryWhitelists += rule
        }
        if (action.target == IrParamTarget.FRAGMENT || action.target == IrParamTarget.BOTH) {
          activeFragmentWhitelists += rule
        }
      }
      for (rule in bucket.paramStrips) {
        if (!seenIds.add(rule.rule.id)) continue
        val effMask = rule.effectiveActiveMask(activeMask, overrides)
        if (!isEffective(effMask, activeMask, exemptMask, conflictPolicy)) continue
        if (!rule.matches(url, urlString)) continue
        val action = rule.rule.action as IrAction.StripParam
        if (action.target == IrParamTarget.QUERY || action.target == IrParamTarget.BOTH) {
          matchedQueryStrips += rule
        }
        if (action.target == IrParamTarget.FRAGMENT || action.target == IrParamTarget.BOTH) {
          matchedFragmentStrips += rule
        }
      }
    }

    var queryChanged = false
    val keptQuery = ArrayList<Pair<String, List<String>>>()
    if (hasQuery) {
      for (entry in url.parameters.entries()) {
        val key = entry.key
        val keyLower = key.lowercase()

        // 1. Check whitelist retention rules first
        var rejectedByWhitelist = false
        for (wl in activeQueryWhitelists) {
          if (!wl.retainsKey(key, keyLower)) {
            rejectedByWhitelist = true
            traces?.add(
              IrAppliedRuleTrace(
                stage = "whitelist",
                ruleId = wl.rule.id,
                sourceMask = wl.rule.sourceMask,
                detail = "dropped:$key",
              ),
            )
            break
          }
        }
        if (rejectedByWhitelist) {
          queryChanged = true
          continue
        }

        // 2. Check global exact & prefix rules (O(1) key lookup)
        val globalDeleteMask =
          computeGlobalParamDeleteMask(keyLower, isFragment = false, activeMask, overrides)
        if (isEffective(globalDeleteMask, activeMask, exemptMask, conflictPolicy)) {
          queryChanged = true
          traces?.add(
            IrAppliedRuleTrace(
              stage = "strip_global",
              ruleId = "global:$keyLower",
              sourceMask = globalDeleteMask,
              detail = key,
            ),
          )
          continue
        }

        // 3. Check matched scoped / regex / value-conditional strip rules per value
        if (entry.value.isEmpty()) {
          val stripRule = matchedQueryStrips.firstOrNull {
            it.matchesParamKeyAndValue(key, keyLower, "")
          }
          if (stripRule != null) {
            queryChanged = true
            traces?.add(
              IrAppliedRuleTrace(
                stage = "strip_scoped",
                ruleId = stripRule.rule.id,
                sourceMask = stripRule.rule.sourceMask,
                detail = key,
              ),
            )
          } else {
            keptQuery += key to entry.value
          }
        } else {
          val keptValues = ArrayList<String>(entry.value.size)
          for (value in entry.value) {
            val stripRule = matchedQueryStrips.firstOrNull {
              it.matchesParamKeyAndValue(key, keyLower, value)
            }
            if (stripRule != null) {
              queryChanged = true
              traces?.add(
                IrAppliedRuleTrace(
                  stage = "strip_scoped",
                  ruleId = stripRule.rule.id,
                  sourceMask = stripRule.rule.sourceMask,
                  detail = "$key=$value",
                ),
              )
            } else {
              keptValues += value
            }
          }
          if (keptValues.isNotEmpty()) {
            keptQuery += key to keptValues
          }
        }
      }
    }

    var fragmentChanged = false
    var newFragment = url.encodedFragment
    if (hasFragment) {
      val parts = url.encodedFragment.split('&')
      val keptParts = ArrayList<String>(parts.size)
      for (part in parts) {
        val key = part.substringBefore('=')
        val keyLower = key.lowercase()
        val value = if ('=' in part) part.substringAfter('=') else ""

        if (activeFragmentWhitelists.any { !it.retainsKey(key, keyLower) }) {
          fragmentChanged = true
          continue
        }

        val globalDeleteMask =
          computeGlobalParamDeleteMask(keyLower, isFragment = true, activeMask, overrides)
        if (isEffective(globalDeleteMask, activeMask, exemptMask, conflictPolicy)) {
          fragmentChanged = true
          continue
        }

        if (matchedFragmentStrips.any { it.matchesParamKeyAndValue(key, keyLower, value) }) {
          fragmentChanged = true
          continue
        }
        keptParts += part
      }
      if (fragmentChanged) {
        newFragment = keptParts.joinToString("&")
      }
    }

    if (!queryChanged && !fragmentChanged) return url

    return URLBuilder(url)
      .apply {
        if (queryChanged) {
          parameters.clear()
          for ((k, values) in keptQuery) {
            parameters.appendAll(k, values)
          }
        }
        if (fragmentChanged) {
          encodedFragment = newFragment
        }
      }
      .build()
  }

  private fun computeGlobalParamDeleteMask(
    keyLower: String,
    isFragment: Boolean,
    activeMask: Int,
    overrides: RuleOverrides,
  ): Int {
    var deleteMask = 0
    val exactList = if (isFragment) globalExactFragment[keyLower] else globalExactQuery[keyLower]
    if (exactList != null) {
      for (rule in exactList) {
        deleteMask = deleteMask or rule.effectiveActiveMask(activeMask, overrides)
      }
    }
    for (prefixRule in globalPrefixRules) {
      val action = prefixRule.rule.action as IrAction.StripParam
      val matchesTarget =
        if (isFragment)
          action.target == IrParamTarget.FRAGMENT || action.target == IrParamTarget.BOTH
        else action.target == IrParamTarget.QUERY || action.target == IrParamTarget.BOTH
      if (!matchesTarget) continue
      val prefix = (action.matcher as IrParamMatcher.Prefix).value
      if (keyLower.startsWith(prefix)) {
        deleteMask = deleteMask or prefixRule.effectiveActiveMask(activeMask, overrides)
      }
    }
    return deleteMask
  }

  private fun computeSourceExemptMask(url: Url, urlString: String, activeMask: Int): Int {
    var exemptMask = 0
    val host = url.host.lowercase()

    exemptionExactBuckets[host]?.forEach { ex ->
      if ((ex.exemption.sourceMask and activeMask) != 0 && ex.matches(url, urlString)) {
        exemptMask = exemptMask or ex.exemption.sourceMask
      }
    }
    forEachHostSuffix(host) { suffix ->
      exemptionSuffixBuckets[suffix]?.forEach { ex ->
        if ((ex.exemption.sourceMask and activeMask) != 0 && ex.matches(url, urlString)) {
          exemptMask = exemptMask or ex.exemption.sourceMask
        }
      }
    }
    for (ex in exemptionFallback) {
      if ((ex.exemption.sourceMask and activeMask) != 0 && ex.matches(url, urlString)) {
        exemptMask = exemptMask or ex.exemption.sourceMask
      }
    }
    return exemptMask
  }

  private fun collectCandidateBuckets(hostLower: String): List<MutableRuntimeBucket> {
    val result = ArrayList<MutableRuntimeBucket>(6)
    hostExactBuckets[hostLower]?.let { result += it }
    forEachHostSuffix(hostLower) { suffix ->
      hostSuffixBuckets[suffix]?.let { result += it }
    }
    if (hostStemBuckets.isNotEmpty()) {
      forEachHostLabel(hostLower) { label ->
        hostStemBuckets[label]?.let { if (it !in result) result += it }
      }
    }
    if (!globalBucket.isEmpty) result += globalBucket
    if (!fallbackBucket.isEmpty) result += fallbackBucket
    return result
  }

  private fun isEffective(
    deleteMask: Int,
    activeMask: Int,
    exemptMask: Int,
    policy: IrConflictPolicy,
  ): Boolean {
    val activeDelete = deleteMask and activeMask
    if (activeDelete == 0) return false
    return when (policy) {
      IrConflictPolicy.PER_SOURCE_EXACT -> (activeDelete and exemptMask.inv()) != 0
      IrConflictPolicy.EXEMPTION_WINS -> (exemptMask and activeMask) == 0
    }
  }

  private fun resolveLocalRedirect(url: Url, urlString: String, rule: CompiledRule): Url? {
    val action = rule.rule.action as IrAction.UnwrapRedirect
    return when (val extractor = action.extractor) {
      is IrRedirectExtractor.QueryParam -> {
        val raw = findParameterIgnoreCase(url, extractor.param) ?: return null
        if (raw.isBlank()) return null
        val decoded = if (extractor.base64Url) decodeBase64Url(raw) else raw
        val target = decoded ?: return null
        buildValidatedTargetUrl(target, action.allowedSchemes, defaultScheme = "https")
      }
      is IrRedirectExtractor.PathRegex -> {
        val regex = rule.extractorRegex ?: return null
        val match = regex.find(url.encodedPath) ?: return null
        val captures = match.groupValues.drop(1)
        if (captures.isEmpty()) return null
        val raw =
          if (extractor.template == null) {
            val scheme = extractor.prependScheme.trim().ifEmpty { "https" }
            "$scheme://${captures.joinToString("/")}"
          } else {
            TEMPLATE_PLACEHOLDER_REGEX.replace(extractor.template) { placeholder ->
              val index = placeholder.groupValues[1].toIntOrNull()?.minus(1)
              if (index != null && index in captures.indices) captures[index] else placeholder.value
            }
          }
        val withQuery =
          if (action.preserveOuterQuery && url.encodedQuery.isNotEmpty() && "?" !in raw) {
            "$raw?${url.encodedQuery}"
          } else {
            raw
          }
        buildValidatedTargetUrl(withQuery, action.allowedSchemes, defaultScheme = "https")
      }
      is IrRedirectExtractor.UrlRegexCapture -> {
        val regex = rule.extractorRegex ?: return null
        val captured = regex.find(urlString)?.groupValues?.getOrNull(1)
        if (captured.isNullOrBlank()) return null
        val decoded =
          if (extractor.recursivePercentDecode) recursivePercentDecode(captured) else captured
        buildValidatedTargetUrl(decoded, action.allowedSchemes, defaultScheme = "http")
      }
      IrRedirectExtractor.NetworkLocation,
      is IrRedirectExtractor.NetworkBodyRegex -> null
    }
  }

  private fun resolveRelativeOrAbsoluteTarget(
    current: Url,
    rawLocation: String,
    allowedSchemes: Set<String>,
  ): Url? {
    val trimmed = rawLocation.trim()
    if (trimmed.isEmpty() || trimmed.any { it.code < 0x20 || it.code == 0x7F }) return null
    val resolved = runCatching { resolveRedirect(current, trimmed) }.getOrNull() ?: return null
    val scheme = resolved.protocol.name.lowercase()
    if (scheme in BLOCKED_SCHEMES || (allowedSchemes.isNotEmpty() && scheme !in allowedSchemes)) {
      return null
    }
    if (scheme == "http" || scheme == "https") {
      val host = resolved.host.lowercase()
      if (host.isEmpty()) return null
      if (host == "localhost" && !trimmed.lowercase().contains("localhost")) return null
    }
    return resolved
  }

  private fun buildValidatedTargetUrl(
    raw: String,
    allowedSchemes: Set<String>,
    defaultScheme: String,
  ): Url? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || trimmed.any { it.code < 0x20 || it.code == 0x7F }) return null
    val withScheme =
      when {
        trimmed.startsWith("//") -> "https:$trimmed"
        hasUrlScheme(trimmed) -> trimmed
        else -> "$defaultScheme://$trimmed"
      }
    val parsed = runCatching { Url(withScheme) }.getOrNull() ?: return null
    val scheme = parsed.protocol.name.lowercase()
    if (scheme in BLOCKED_SCHEMES) return null
    if (allowedSchemes.isNotEmpty() && scheme !in allowedSchemes) return null
    if (scheme == "http" || scheme == "https") {
      val host = parsed.host.lowercase()
      if (host.isEmpty()) return null
      if (host == "localhost" && !trimmed.lowercase().contains("localhost")) return null
    }
    return parsed
  }

  private class MutableRuntimeBucket {
    val localRedirects = ArrayList<CompiledRule>()
    val networkRedirects = ArrayList<CompiledRule>()
    val rewrites = ArrayList<CompiledRule>()
    val whitelists = ArrayList<CompiledRule>()
    val paramStrips = ArrayList<CompiledRule>()

    val isEmpty: Boolean
      get() =
        localRedirects.isEmpty() &&
          networkRedirects.isEmpty() &&
          rewrites.isEmpty() &&
          whitelists.isEmpty() &&
          paramStrips.isEmpty()

    fun add(rule: CompiledRule) {
      when (val action = rule.rule.action) {
        is IrAction.UnwrapRedirect ->
          when (action.extractor) {
            IrRedirectExtractor.NetworkLocation,
            is IrRedirectExtractor.NetworkBodyRegex -> networkRedirects += rule
            else -> localRedirects += rule
          }
        is IrAction.HostRewrite,
        is IrAction.PathRewrite,
        is IrAction.RawRewrite -> rewrites += rule
        is IrAction.RetainParams -> whitelists += rule
        is IrAction.StripParam -> paramStrips += rule
      }
    }

    fun sortRedirects() {
      localRedirects.sortWith(
        compareByDescending<CompiledRule> { it.rule.priority }.thenBy { it.rule.id },
      )
      networkRedirects.sortWith(
        compareByDescending<CompiledRule> { it.rule.priority }.thenBy { it.rule.id },
      )
    }
  }

  private class CompiledExemption(val exemption: IrSourceExemption) {
    private val compiledScope = CompiledUrlMatcher(exemption.scope)

    fun matches(url: Url, urlString: String): Boolean = compiledScope.matches(url, urlString)
  }

  private class CompiledRule(val rule: IrRule) {
    private val compiledScope = CompiledUrlMatcher(rule.scope)
    private val compiledExcludes: List<CompiledUrlMatcher> by lazy {
      rule.excludes.map(::CompiledUrlMatcher)
    }

    val extractorRegex: Regex? by lazy {
      val action = rule.action as? IrAction.UnwrapRedirect ?: return@lazy null
      when (val ex = action.extractor) {
        is IrRedirectExtractor.PathRegex -> compileSafeRegex(ex.pattern, ignoreCase = false)
        is IrRedirectExtractor.UrlRegexCapture -> compileSafeRegex(ex.pattern, ignoreCase = true)
        is IrRedirectExtractor.NetworkBodyRegex -> compileSafeRegex(ex.pattern, ignoreCase = false)
        else -> null
      }
    }

    val actionRegex: Regex? by lazy {
      when (val action = rule.action) {
        is IrAction.RawRewrite -> compileSafeRegex(action.pattern, action.caseInsensitive)
        is IrAction.PathRewrite -> compileSafeRegex(action.pattern, action.caseInsensitive)
        is IrAction.RetainParams ->
          action.retainKeyRegex?.let { compileSafeRegex(it, ignoreCase = true) }
        is IrAction.StripParam ->
          (action.matcher as? IrParamMatcher.RegexParam)?.let {
            compileSafeRegex(it.pattern, it.caseInsensitive)
          }
        else -> null
      }
    }

    private val valueRegex: Regex? by lazy {
      val action = rule.action as? IrAction.StripParam ?: return@lazy null
      action.valuePattern?.let { compileSafeRegex(it, ignoreCase = true) }
    }

    private val provenanceSourceIds: List<Pair<Int, String?>> =
      rule.provenances.map { prov ->
        val srcId = IrSource.entries.firstOrNull { it.bit == prov.sourceBit }?.id ?: ""
        prov.sourceMask to prov.groupKey?.let { "$srcId:$it" }
      }

    private val defaultEnabledFlags: BooleanArray =
      BooleanArray(rule.provenances.size) { rule.provenances[it].defaultEnabled }

    fun effectiveActiveMask(activeMask: Int, overrides: RuleOverrides): Int {
      if ((rule.sourceMask and activeMask) == 0) return 0
      var mask = 0
      for (i in provenanceSourceIds.indices) {
        val (srcMask, fullGroupKey) = provenanceSourceIds[i]
        if ((srcMask and activeMask) == 0) continue
        if (fullGroupKey != null) {
          val enabled =
            if (defaultEnabledFlags[i]) fullGroupKey !in overrides.disabledGroups
            else fullGroupKey in overrides.enabledDefaultOffGroups
          if (!enabled) continue
        }
        mask = mask or srcMask
      }
      return mask
    }

    fun matches(url: Url, urlString: String): Boolean {
      if (!compiledScope.matches(url, urlString)) return false
      if (rule.excludes.isEmpty()) return true
      return compiledExcludes.none { it.matches(url, urlString) }
    }

    fun retainsKey(key: String, keyLower: String): Boolean {
      val action = rule.action as IrAction.RetainParams
      if (action.retainExactKeys.isEmpty() && action.retainKeyRegex == null) return false
      if (keyLower in action.retainExactKeys) return true
      val regex = actionRegex ?: return false
      return regex.matches(key)
    }

    fun matchesParamKeyAndValue(key: String, keyLower: String, value: String): Boolean {
      val action = rule.action as IrAction.StripParam
      val keyMatched =
        when (val m = action.matcher) {
          is IrParamMatcher.Exact -> keyLower == m.name
          is IrParamMatcher.Prefix -> keyLower.startsWith(m.value)
          is IrParamMatcher.RegexParam -> actionRegex?.matches(key) == true
        }
      if (!keyMatched) return false
      val valRegex = valueRegex ?: return true
      return valRegex.matches(value)
    }
  }

  private class CompiledUrlMatcher(private val matcher: IrUrlMatcher) {
    private val hostRegex: Regex? by lazy {
      val s = matcher as? IrUrlMatcher.Structured ?: return@lazy null
      when (val h = s.host) {
        is IrHostMatcher.Glob -> compileHostGlob(h.pattern)
        is IrHostMatcher.RegexHost -> compileSafeRegex(h.pattern, ignoreCase = true)
        else -> null
      }
    }

    private val pathQueryGlobRegex: Regex? by lazy {
      val s = matcher as? IrUrlMatcher.Structured ?: return@lazy null
      s.pathQueryGlob?.let(::compileGlobRegex)
    }

    private val pathRegex: Regex? by lazy {
      val s = matcher as? IrUrlMatcher.Structured ?: return@lazy null
      s.pathRegex?.let { compileSafeRegex(it, ignoreCase = true) }
    }

    private val queryRegex: Regex? by lazy {
      val s = matcher as? IrUrlMatcher.Structured ?: return@lazy null
      s.queryRegex?.let { compileSafeRegex(it, ignoreCase = true) }
    }

    private val fragmentRegex: Regex? by lazy {
      val s = matcher as? IrUrlMatcher.Structured ?: return@lazy null
      s.fragmentRegex?.let { compileSafeRegex(it, ignoreCase = true) }
    }

    private val fullRegex: Regex? by lazy {
      val f = matcher as? IrUrlMatcher.FullRegex ?: return@lazy null
      compileSafeRegex(f.pattern, f.caseInsensitive)
    }

    fun matches(url: Url, urlString: String): Boolean =
      when (matcher) {
        IrUrlMatcher.AnyUrl -> true
        is IrUrlMatcher.FullRegex -> fullRegex?.containsMatchIn(urlString) == true
        is IrUrlMatcher.Structured -> {
          if (matcher.schemes.isNotEmpty()) {
            val proto = url.protocol.name.lowercase()
            if (proto !in matcher.schemes) return false
          }
          val host = url.host.lowercase()
          val hostOk =
            when (val h = matcher.host) {
              IrHostMatcher.AnyHost -> host.isNotEmpty()
              is IrHostMatcher.Exact -> host == h.host
              is IrHostMatcher.Suffix -> host == h.suffix || host.endsWith(".${h.suffix}")
              is IrHostMatcher.Glob,
              is IrHostMatcher.RegexHost -> host.isNotEmpty() && hostRegex?.matches(host) == true
            }
          if (!hostOk) return false

          if (matcher.pathQueryGlob != null) {
            val normalizedPath = url.encodedPath.ifEmpty { "/" }
            val pathWithQuery =
              if (url.encodedQuery.isEmpty()) normalizedPath
              else "$normalizedPath?${url.encodedQuery}"
            if (pathQueryGlobRegex?.matches(pathWithQuery) != true) return false
          }
          if (matcher.pathRegex != null) {
            val normalizedPath = url.encodedPath.ifEmpty { "/" }
            if (
              pathRegex?.matches(normalizedPath) != true &&
                pathRegex?.matches(url.encodedPath) != true
            ) {
              return false
            }
          }
          if (matcher.queryRegex != null) {
            if (url.encodedQuery.isEmpty() || queryRegex?.matches(url.encodedQuery) != true) {
              return false
            }
          }
          if (matcher.fragmentRegex != null) {
            if (
              url.encodedFragment.isEmpty() || fragmentRegex?.matches(url.encodedFragment) != true
            ) {
              return false
            }
          }
          true
        }
      }
  }

  private sealed interface IndexKey {
    data object Global : IndexKey

    data class Exact(val host: String) : IndexKey

    data class Suffix(val suffix: String) : IndexKey

    data class Stem(val stem: String) : IndexKey
  }

  companion object {
    private const val MAX_REDIRECT_HOPS = 8
    private const val MAX_DECODE_PASSES = 10
    private val BLOCKED_SCHEMES = setOf("javascript", "data", "vbscript", "file")
    internal const val TEMPLATE_PLACEHOLDER_PATTERN = "\\$(\\d+)"
    internal const val CLEARURLS_HOST_STEM_PATTERN =
      """^\^https?\??:(?:\\/|/){2}(?:\(\?:[^)|]*\\\.(?:\|[^)|]*\\\.)*\)[*+?]*)*(?:www\\\.)?([a-z0-9-]{2,})(?:\\\.|\(\?:\\\.)"""
    internal const val SAFE_LABEL_PATTERN = "^[a-z0-9-]{2,}$"
    internal const val EXACT_HOST_REGEX_PATTERN = """^[a-z0-9-]+(?:\\\.[a-z0-9-]+)+$"""
    internal const val SUFFIX_HOST_REGEX_PATTERN =
      """^(?:\.\+\\\.|\(\?:\.\+\\\.\)\?|\(\.\+\\\.\)\?|\([a-z0-9|]+\\\.\)\?|\([a-z0-9|]+\)\\\.|\(\([a-z0-9|]+\)\\\.\)\?)([a-z0-9-]+(?:\\\.[a-z0-9-]+)+)$"""
    internal const val STEM_HOST_REGEX_PATTERN =
      """^(?:\.\+\\\.|\(\.\+\\\.\)\?|\([a-z0-9|]+\\\.\)\?|\([a-z0-9|]+\)\\\.)?([a-z0-9-]{2,})\\\.(.+)$"""

    private val TEMPLATE_PLACEHOLDER_REGEX = Regex(TEMPLATE_PLACEHOLDER_PATTERN)
    private val CLEARURLS_HOST_STEM_REGEX =
      Regex(CLEARURLS_HOST_STEM_PATTERN, RegexOption.IGNORE_CASE)
    private val SAFE_LABEL_REGEX = Regex(SAFE_LABEL_PATTERN)
    private val EXACT_HOST_REGEX = Regex(EXACT_HOST_REGEX_PATTERN, RegexOption.IGNORE_CASE)
    private val SUFFIX_HOST_REGEX = Regex(SUFFIX_HOST_REGEX_PATTERN, RegexOption.IGNORE_CASE)
    private val STEM_HOST_REGEX = Regex(STEM_HOST_REGEX_PATTERN, RegexOption.IGNORE_CASE)

    internal val STATIC_REGEX_PATTERNS: List<Pair<String, String>> =
      listOf(
        "LimiIrRuntime.TEMPLATE_PLACEHOLDER_PATTERN" to TEMPLATE_PLACEHOLDER_PATTERN,
        "LimiIrRuntime.CLEARURLS_HOST_STEM_PATTERN" to CLEARURLS_HOST_STEM_PATTERN,
        "LimiIrRuntime.SAFE_LABEL_PATTERN" to SAFE_LABEL_PATTERN,
        "LimiIrRuntime.EXACT_HOST_REGEX_PATTERN" to EXACT_HOST_REGEX_PATTERN,
        "LimiIrRuntime.SUFFIX_HOST_REGEX_PATTERN" to SUFFIX_HOST_REGEX_PATTERN,
        "LimiIrRuntime.STEM_HOST_REGEX_PATTERN" to STEM_HOST_REGEX_PATTERN,
      )

    /**
     * Conservative static host index extractor. Never returns a narrower key than the matcher
     * actually accepts; when uncertain, returns empty list so the rule safely lands in the fallback
     * bucket.
     */
    private fun extractIndexKeys(scope: IrUrlMatcher): List<IndexKey> =
      when (scope) {
        IrUrlMatcher.AnyUrl -> listOf(IndexKey.Global)
        is IrUrlMatcher.Structured ->
          when (val h = scope.host) {
            IrHostMatcher.AnyHost -> listOf(IndexKey.Global)
            is IrHostMatcher.Exact -> listOf(IndexKey.Exact(h.host))
            is IrHostMatcher.Suffix -> listOf(IndexKey.Suffix(h.suffix))
            is IrHostMatcher.Glob -> {
              val stem =
                h.pattern
                  .split('.')
                  .map { it.lowercase() }
                  .firstOrNull {
                    it.isNotEmpty() &&
                      '*' !in it &&
                      it != "www" &&
                      it != "m" &&
                      SAFE_LABEL_REGEX.matches(it)
                  }
              if (stem != null) listOf(IndexKey.Stem(stem)) else emptyList()
            }
            is IrHostMatcher.RegexHost -> extractRegexHostIndexKeys(h.pattern)
          }
        is IrUrlMatcher.FullRegex -> {
          if (!scope.pattern.startsWith("^") || hasTopLevelAlternation(scope.pattern)) {
            emptyList()
          } else {
            val stem =
              CLEARURLS_HOST_STEM_REGEX.find(scope.pattern)?.groupValues?.getOrNull(1)?.lowercase()
            if (stem != null && stem != "www" && stem != "com") {
              listOf(IndexKey.Stem(stem))
            } else {
              emptyList()
            }
          }
        }
      }

    private fun extractRegexHostIndexKeys(pattern: String): List<IndexKey> {
      val branches = splitTopLevelAlternation(pattern)
      if (branches.isEmpty()) return emptyList()
      val keys = ArrayList<IndexKey>(branches.size)
      for (branch in branches) {
        val cleaned = branch.removePrefix("^").removeSuffix("$")
        // Exact escaped hostname (e.g. www\.douban\.com)
        if (EXACT_HOST_REGEX.matches(cleaned)) {
          keys += IndexKey.Exact(cleaned.replace("\\.", ".").lowercase())
          continue
        }
        // Leading wildcard / subdomain alternation + literal domain
        // e.g. .+\.bilibili\.com, (.+\.)?reddit\.com, (m|www)\.facebook\.com,
        // ((music|www)\.)?youtube\.com
        val suffixMatch = SUFFIX_HOST_REGEX.matchEntire(cleaned)
        if (suffixMatch != null) {
          keys += IndexKey.Suffix(suffixMatch.groupValues[1].replace("\\.", ".").lowercase())
          continue
        }
        // Multi-TLD / single stem (e.g. .+\.amazon\.(com|co\.jp|...), amzn\.(asia|eu|to))
        val stemMatch = STEM_HOST_REGEX.matchEntire(cleaned)
        val stem = stemMatch?.groupValues?.getOrNull(1)?.lowercase()
        if (stem != null && stem != "www" && stem != "m" && SAFE_LABEL_REGEX.matches(stem)) {
          keys += IndexKey.Stem(stem)
          continue
        }
        // If any branch cannot be indexed safely, abort indexing for the whole matcher
        return emptyList()
      }
      return keys.distinct()
    }

    private fun hasTopLevelAlternation(pattern: String): Boolean {
      var depth = 0
      var inClass = false
      var escaped = false
      for (c in pattern) {
        if (escaped) {
          escaped = false
          continue
        }
        when (c) {
          '\\' -> escaped = true
          '[' -> inClass = true
          ']' -> inClass = false
          '(' -> if (!inClass) depth++
          ')' -> if (!inClass && depth > 0) depth--
          '|' -> if (!inClass && depth == 0) return true
        }
      }
      return false
    }

    private fun splitTopLevelAlternation(pattern: String): List<String> {
      val parts = ArrayList<String>()
      val current = StringBuilder()
      var depth = 0
      var inClass = false
      var escaped = false
      for (c in pattern) {
        if (escaped) {
          current.append(c)
          escaped = false
          continue
        }
        when (c) {
          '\\' -> {
            current.append(c)
            escaped = true
          }
          '[' -> {
            inClass = true
            current.append(c)
          }
          ']' -> {
            inClass = false
            current.append(c)
          }
          '(' -> {
            if (!inClass) depth++
            current.append(c)
          }
          ')' -> {
            if (!inClass && depth > 0) depth--
            current.append(c)
          }
          '|' -> {
            if (!inClass && depth == 0) {
              parts += current.toString()
              current.setLength(0)
            } else {
              current.append(c)
            }
          }
          else -> current.append(c)
        }
      }
      parts += current.toString()
      return parts
    }

    private inline fun forEachHostSuffix(host: String, action: (String) -> Unit) {
      action(host)
      var idx = host.indexOf('.')
      while (idx >= 0 && idx + 1 < host.length) {
        action(host.substring(idx + 1))
        idx = host.indexOf('.', idx + 1)
      }
    }

    private inline fun forEachHostLabel(host: String, action: (String) -> Unit) {
      var start = 0
      while (start < host.length) {
        val dot = host.indexOf('.', start)
        if (dot < 0) {
          action(host.substring(start))
          break
        }
        action(host.substring(start, dot))
        start = dot + 1
      }
    }

    private fun compileSafeRegex(pattern: String, ignoreCase: Boolean): Regex? {
      if (pattern.isBlank()) return null
      return runCatching {
        if (ignoreCase) Regex(pattern, RegexOption.IGNORE_CASE) else Regex(pattern)
      }
        .getOrNull()
    }

    private fun compileHostGlob(hostPattern: String): Regex {
      val hasLeadingSubdomain = hostPattern.startsWith("*.")
      val body = if (hasLeadingSubdomain) hostPattern.substring(2) else hostPattern
      val regex = buildString {
        append('^')
        if (hasLeadingSubdomain) append("(?:.+\\.)?")
        for (c in body) {
          if (c == '*') append(".*") else append(Regex.escape(c.toString()))
        }
        append('$')
      }
      return Regex(regex, RegexOption.IGNORE_CASE)
    }

    private fun compileGlobRegex(pattern: String): Regex {
      val regex = buildString {
        append('^')
        for (c in pattern) {
          if (c == '*') append(".*") else append(Regex.escape(c.toString()))
        }
        append('$')
      }
      return Regex(regex)
    }

    private fun findParameterIgnoreCase(url: Url, paramName: String): String? {
      url.parameters[paramName]?.let {
        return it
      }
      val matchKey = url.parameters.names().firstOrNull { it.equals(paramName, ignoreCase = true) }
      return matchKey?.let { url.parameters[it] }
    }

    private fun decodeBase64Url(raw: String): String? {
      val trimmed = raw.trim()
      if (trimmed.isEmpty()) return null
      return runCatching {
        val normalized = trimmed.replace('-', '+').replace('_', '/')
        val paddingNeeded = (4 - normalized.length % 4) % 4
        val padded = if (paddingNeeded > 0) normalized + "=".repeat(paddingNeeded) else normalized
        Base64.decode(padded).decodeToString()
      }
        .getOrNull()
    }

    private fun recursivePercentDecode(raw: String): String {
      var result = percentDecode(raw)
      for (pass in 1 until MAX_DECODE_PASSES) {
        val decoded = percentDecode(result)
        if (decoded == result) break
        result = decoded
      }
      return result
    }

    private fun percentDecode(input: String): String {
      val bytes = ArrayList<Byte>(input.length)
      var i = 0
      while (i < input.length) {
        val c = input[i]
        if (c == '%' && i + 2 < input.length) {
          val value = input.substring(i + 1, i + 3).toIntOrNull(16)
          if (value != null) {
            bytes.add(value.toByte())
            i += 3
            continue
          }
        }
        c.toString().encodeToByteArray().forEach { bytes.add(it) }
        i++
      }
      return bytes.toByteArray().decodeToString(throwOnInvalidSequence = false)
    }
  }
}
