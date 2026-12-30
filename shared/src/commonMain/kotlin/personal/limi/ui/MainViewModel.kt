package personal.limi.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.io.IOException
import personal.limi.data.model.LimiHistoryEntity
import personal.limi.ir.LimiIrEngine
import personal.limi.ir.adapters.UntrackerRuleKeys
import personal.limi.ir.model.IrRuleGroupInfo
import personal.limi.ir.model.IrSource
import personal.limi.ir.model.RuleOverrides
import personal.limi.logic.RuleIds
import personal.limi.logic.rules.cloud.CloudRuleRepository
import personal.limi.logic.rules.cloud.brave.CleanUrlsRuleKeys
import personal.limi.logic.rules.cloud.brave.DebounceRuleKeys
import personal.limi.logic.rules.cloud.brave.QueryFilterRuleKeys
import personal.limi.logic.rules.cloud.clearurlsxyz.ClearUrlsRuleKeys
import personal.limi.logic.rules.cloud.firefox.FirefoxRuleKeys
import personal.limi.platform.LimiPlatformActions
import personal.limi.platform.PlatformImageRef
import personal.limi.platform.ioDispatcher
import personal.limi.ui.screen.SettingIds
import personal.limi.utils.DatabaseHolder
import personal.limi.utils.asState
import personal.limi.utils.datastore.DataStorePreferences
import personal.limi.utils.room.LimiHistoryDao

class MainViewModel : ViewModel() {
  val dao: LimiHistoryDao = DatabaseHolder.database.getLimiHistoryDao()

  val historyListStateFlow: StateFlow<List<LimiHistoryEntity>> =
    dao.getAllAsFlowSortedByDatetimeDesc().asState(viewModelScope, emptyList())

  val isUTMParamsRuleEnabled =
    DataStorePreferences.getBooleanFlow(RuleIds.UTM_PARAMS, true).asState(viewModelScope, true)
  val isUTMParamsEnhancedRuleEnabled =
    DataStorePreferences.getBooleanFlow(RuleIds.UTM_PARAMS_ENHANCED, false)
      .asState(viewModelScope, false)
  val isFirefoxQueryStrippingRuleEnabled =
    DataStorePreferences.getBooleanFlow(RuleIds.FIREFOX_QUERY_STRIPPING, false)
      .asState(viewModelScope, false)
  val isBraveCleanUrlsRuleEnabled =
    DataStorePreferences.getBooleanFlow(RuleIds.BRAVE_CLEAN_URLS, false)
      .asState(viewModelScope, false)
  val isBraveDebounceRuleEnabled =
    DataStorePreferences.getBooleanFlow(RuleIds.BRAVE_DEBOUNCE, false)
      .asState(viewModelScope, false)
  val isBraveQueryFilterRuleEnabled =
    DataStorePreferences.getBooleanFlow(RuleIds.BRAVE_QUERY_FILTER, false)
      .asState(viewModelScope, false)
  val isClearUrlsRuleEnabled =
    DataStorePreferences.getBooleanFlow(RuleIds.CLEAR_URLS, false).asState(viewModelScope, false)
  val isUntrackerRuleEnabled =
    DataStorePreferences.getBooleanFlow(RuleIds.UNTRACKER, false).asState(viewModelScope, false)

  val cloudRulesVersionTime =
    DataStorePreferences.getLongFlow(
        FirefoxRuleKeys.QUERY_STRIPPING_LAST_MODIFIED,
        0L,
      )
      .asState(viewModelScope, 0L)
  val braveCleanUrlsVersionHash =
    DataStorePreferences.getStringFlow(
        CleanUrlsRuleKeys.VERSION_HASH,
        "",
      )
      .asState(viewModelScope, "")
  val braveDebounceVersionHash =
    DataStorePreferences.getStringFlow(
        DebounceRuleKeys.VERSION_HASH,
        "",
      )
      .asState(viewModelScope, "")
  val braveQueryFilterVersionHash =
    DataStorePreferences.getStringFlow(
        QueryFilterRuleKeys.VERSION_HASH,
        "",
      )
      .asState(viewModelScope, "")
  val clearUrlsVersionHash =
    DataStorePreferences.getStringFlow(
        ClearUrlsRuleKeys.VERSION_HASH,
        "",
      )
      .asState(viewModelScope, "")
  val untrackerVersionHash =
    DataStorePreferences.getStringFlow(
        UntrackerRuleKeys.VERSION_HASH,
        "",
      )
      .asState(viewModelScope, "")

  val clearUrlsGroups: StateFlow<List<IrRuleGroupInfo>> =
    DataStorePreferences.getStringFlow(ClearUrlsRuleKeys.RULES, "")
      .map { raw -> LimiIrEngine.clearUrlsGroups(raw) }
      .flowOn(Dispatchers.Default)
      .asState(viewModelScope, emptyList())

  val untrackerGroups: StateFlow<List<IrRuleGroupInfo>> =
    DataStorePreferences.getStringFlow(UntrackerRuleKeys.RULES, "")
      .map { raw -> LimiIrEngine.untrackerGroups(raw) }
      .flowOn(Dispatchers.Default)
      .asState(viewModelScope, emptyList())

  val ruleOverrides: StateFlow<RuleOverrides> =
    DataStorePreferences.getStringFlow(RuleIds.RULE_OVERRIDES, "")
      .map { raw -> LimiIrEngine.decodeRuleOverrides(raw) }
      .asState(viewModelScope, RuleOverrides())

  private val _isSyncingCloudRules = MutableStateFlow(false)
  val isSyncingCloudRules: StateFlow<Boolean> = _isSyncingCloudRules.asStateFlow()

  private val _cloudRulesSyncFailed = MutableStateFlow(false)
  val cloudRulesSyncFailed: StateFlow<Boolean> = _cloudRulesSyncFailed.asStateFlow()

  private val _cloudRulesSyncErrorMessage = MutableStateFlow<String?>(null)
  val cloudRulesSyncErrorMessage: StateFlow<String?> = _cloudRulesSyncErrorMessage.asStateFlow()

  fun setUTMParamsRuleEnabled(bool: Boolean) =
    DataStorePreferences.putBooleanSync(RuleIds.UTM_PARAMS, bool)

  fun setUTMParamsEnhancedRuleEnabled(bool: Boolean) =
    DataStorePreferences.putBooleanSync(RuleIds.UTM_PARAMS_ENHANCED, bool)

  fun setFirefoxQueryStrippingRuleEnabled(bool: Boolean) =
    DataStorePreferences.putBooleanSync(RuleIds.FIREFOX_QUERY_STRIPPING, bool)

  fun setBraveCleanUrlsRuleEnabled(bool: Boolean) =
    DataStorePreferences.putBooleanSync(RuleIds.BRAVE_CLEAN_URLS, bool)

  fun setBraveDebounceRuleEnabled(bool: Boolean) =
    DataStorePreferences.putBooleanSync(RuleIds.BRAVE_DEBOUNCE, bool)

  fun setBraveQueryFilterRuleEnabled(bool: Boolean) =
    DataStorePreferences.putBooleanSync(RuleIds.BRAVE_QUERY_FILTER, bool)

  fun setClearUrlsRuleEnabled(bool: Boolean) =
    DataStorePreferences.putBooleanSync(RuleIds.CLEAR_URLS, bool)

  fun setUntrackerRuleEnabled(bool: Boolean) =
    DataStorePreferences.putBooleanSync(RuleIds.UNTRACKER, bool)

  fun setRuleGroupEnabled(group: IrRuleGroupInfo, enabled: Boolean) {
    if (!group.supported) return
    val updated =
      ruleOverrides.value.withGroupEnabled(
        sourceId = group.sourceId,
        groupKey = group.groupKey,
        defaultEnabled = group.defaultEnabled,
        enabled = enabled,
      )
    persistRuleOverrides(updated)
  }

  fun setAllRuleGroupsEnabled(sourceId: String, enabled: Boolean) {
    val groups =
      when (sourceId) {
        IrSource.CLEAR_URLS.id -> clearUrlsGroups.value
        IrSource.UNTRACKER.id -> untrackerGroups.value
        else -> emptyList()
      }
    if (groups.isEmpty()) return
    persistRuleOverrides(ruleOverrides.value.setAllGroupsForSource(groups, enabled))
  }

  fun resetRuleGroups(sourceId: String) {
    persistRuleOverrides(ruleOverrides.value.resetSource(sourceId))
  }

  private fun persistRuleOverrides(overrides: RuleOverrides) {
    DataStorePreferences.putStringSync(
      RuleIds.RULE_OVERRIDES,
      LimiIrEngine.encodeRuleOverrides(overrides),
    )
  }

  fun syncCloudRules() {
    if (_isSyncingCloudRules.value) return
    viewModelScope.launch(ioDispatcher) {
      _isSyncingCloudRules.value = true
      try {
        val syncTasks =
          buildList<Pair<String, suspend () -> Unit>> {
            if (isFirefoxQueryStrippingRuleEnabled.value) {
              add("Firefox" to CloudRuleRepository::syncFirefoxQueryStripping)
            }
            if (isBraveCleanUrlsRuleEnabled.value) {
              add("Brave Clean URLs" to CloudRuleRepository::syncCleanUrls)
            }
            if (isBraveDebounceRuleEnabled.value) {
              add("Brave Debounce" to CloudRuleRepository::syncDebounce)
            }
            if (isBraveQueryFilterRuleEnabled.value) {
              add("Brave Query Filter" to CloudRuleRepository::syncQueryFilter)
            }
            if (isClearUrlsRuleEnabled.value) {
              add("ClearURLs" to CloudRuleRepository::syncClearUrls)
            }
            if (isUntrackerRuleEnabled.value) {
              add("Untracker" to CloudRuleRepository::syncUntracker)
            }
          }

        val failures = mutableListOf<Pair<String, Exception>>()
        for ((name, sync) in syncTasks) {
          try {
            sync()
          } catch (e: CancellationException) {
            throw e
          } catch (e: Exception) {
            failures += name to e
          }
        }

        if (failures.isNotEmpty()) {
          _cloudRulesSyncFailed.value = true
          val nonIoMessages = failures.mapNotNull { (name, err) ->
            if (err is IOException) null else "$name: ${err.message ?: err::class.simpleName}"
          }
          _cloudRulesSyncErrorMessage.value =
            nonIoMessages.takeIf { it.isNotEmpty() }?.joinToString("\n")
        }
      } finally {
        _isSyncingCloudRules.value = false
      }
    }
  }

  fun dismissCloudRulesSyncError() {
    _cloudRulesSyncFailed.value = false
    _cloudRulesSyncErrorMessage.value = null
  }

  val isIncreognitoModeEnabled =
    DataStorePreferences.getBooleanFlow(SettingIds.INCOGNITO_MODE, false)
      .asState(viewModelScope, false)

  val isUsedIntentFilter =
    DataStorePreferences.getBooleanFlow(SettingIds.USE_INTENT_FILTER, false)
      .asState(viewModelScope, false)

  val githubToken =
    DataStorePreferences.getStringFlow(SettingIds.GITHUB_TOKEN, "").asState(viewModelScope, "")

  fun setIncognitoModeEnabled(bool: Boolean) =
    DataStorePreferences.putBooleanSync(SettingIds.INCOGNITO_MODE, bool)

  fun setUsedIntentFilter(bool: Boolean) =
    DataStorePreferences.putBooleanSync(SettingIds.USE_INTENT_FILTER, bool)

  fun setGitHubToken(token: String) =
    DataStorePreferences.putStringSync(SettingIds.GITHUB_TOKEN, token.trim())

  fun startSharePanel(platformActions: LimiPlatformActions) {
    platformActions.openSharePanel()
  }

  fun startScanQRCode(platformActions: LimiPlatformActions) {
    viewModelScope.launch {
      try {
        val result = withContext(ioDispatcher) { platformActions.scanQrCodeFromCamera() }
        val text = if (result.isNotEmpty()) result.joinToString("\n") else "扫码结果为空"
        platformActions.openSharePanel(initialText = text)
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {}
    }
  }

  fun startSelectFromGallery(
    platformActions: LimiPlatformActions,
    image: PlatformImageRef?,
  ) {
    if (image != null) {
      platformActions.openSharePanel(image = image)
    }
  }
}
