package personal.limi.ui.screen

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideIn
import androidx.compose.animation.slideOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.AppBarWithSearch
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExpandedFullScreenContainedSearchBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SearchBarDefaults
import androidx.compose.material3.SearchBarValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberContainedSearchBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import limi.shared.generated.resources.Res
import limi.shared.generated.resources.back
import limi.shared.generated.resources.clear
import limi.shared.generated.resources.clear_urls_rule
import limi.shared.generated.resources.rule_group_rule_count
import limi.shared.generated.resources.rule_group_unsupported
import limi.shared.generated.resources.rule_groups_disable_all
import limi.shared.generated.resources.rule_groups_empty
import limi.shared.generated.resources.rule_groups_enable_all
import limi.shared.generated.resources.rule_groups_enabled_summary
import limi.shared.generated.resources.rule_groups_reset_default
import limi.shared.generated.resources.rule_groups_search_in_source
import limi.shared.generated.resources.untracker_rule
import org.jetbrains.compose.resources.stringResource
import personal.limi.ir.model.IrRuleGroupInfo
import personal.limi.ir.model.IrSource
import personal.limi.ir.model.RuleOverrides
import personal.limi.ui.MainViewModel
import personal.limi.ui.components.preference.preferenceLazyGroup
import personal.limi.ui.components.preference.switch

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun RuleGroupScreen(
  sourceId: String,
  viewModel: MainViewModel,
  onBack: () -> Unit,
) {
  val listState = rememberLazyListState()
  val searchResultsListState = rememberLazyListState()
  val scope = rememberCoroutineScope()

  val searchBarState = rememberContainedSearchBarState()
  val searchState = rememberTextFieldState()
  val scrollBehavior = SearchBarDefaults.enterAlwaysSearchBarScrollBehavior()
  val appBarColors =
    SearchBarDefaults.appBarWithSearchColors(
      searchBarColors = SearchBarDefaults.containedColors(state = searchBarState),
    )

  val groups by
    when (sourceId) {
      IrSource.CLEAR_URLS.id -> viewModel.clearUrlsGroups.collectAsState()
      IrSource.UNTRACKER.id -> viewModel.untrackerGroups.collectAsState()
      else -> viewModel.clearUrlsGroups.collectAsState()
    }
  val overrides by viewModel.ruleOverrides.collectAsState()

  val sourceTitle =
    when (sourceId) {
      IrSource.CLEAR_URLS.id -> stringResource(Res.string.clear_urls_rule)
      IrSource.UNTRACKER.id -> stringResource(Res.string.untracker_rule)
      else -> sourceId
    }

  val supportedGroups = remember(groups) { groups.filter { it.supported } }
  val enabledCount =
    remember(supportedGroups, overrides) {
      supportedGroups.count { group ->
        overrides.isGroupEnabled(group.sourceId, group.groupKey, group.defaultEnabled)
      }
    }

  val searchQuery = searchState.text.toString().trim()
  val filteredGroups =
    remember(groups, searchQuery) {
      if (searchQuery.isEmpty()) {
        groups
      } else {
        groups.filter { group ->
          group.name.contains(searchQuery, ignoreCase = true) ||
            group.groupKey.contains(searchQuery, ignoreCase = true) ||
            group.description.contains(searchQuery, ignoreCase = true)
        }
      }
    }

  val backDesc = stringResource(Res.string.back)
  val clearTextDesc = stringResource(Res.string.clear)
  val unsupportedText = stringResource(Res.string.rule_group_unsupported)
  val emptyText = stringResource(Res.string.rule_groups_empty)
  val searchPlaceholder = stringResource(Res.string.rule_groups_search_in_source, sourceTitle)
  val headerTitle =
    if (supportedGroups.isNotEmpty()) {
      val summary =
        stringResource(
          Res.string.rule_groups_enabled_summary,
          enabledCount,
          supportedGroups.size,
        )
      "$sourceTitle · $summary"
    } else {
      sourceTitle
    }

  var showOverflowMenu by remember { mutableStateOf(false) }

  val inputField =
    @Composable {
      SearchBarDefaults.InputField(
        textFieldState = searchState,
        searchBarState = searchBarState,
        colors = appBarColors.searchBarColors.inputFieldColors,
        onSearch = { scope.launch { searchBarState.animateToCollapsed() } },
        placeholder = {
          Text(
            text = searchPlaceholder,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.clearAndSetSemantics {},
          )
        },
        leadingIcon = {
          if (searchBarState.currentValue == SearchBarValue.Expanded) {
            IconButton(
              onClick = { scope.launch { searchBarState.animateToCollapsed() } },
              shapes = IconButtonDefaults.shapes(),
            ) {
              Icon(
                imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                contentDescription = backDesc,
              )
            }
          } else {
            Icon(
              imageVector = Icons.Outlined.Search,
              contentDescription = null,
            )
          }
        },
        trailingIcon = {
          if (searchState.text.isNotEmpty()) {
            IconButton(
              onClick = { searchState.clearText() },
              shapes = IconButtonDefaults.shapes(),
            ) {
              Icon(
                imageVector = Icons.Outlined.Close,
                contentDescription = clearTextDesc,
              )
            }
          }
        },
      )
    }

  val groupSummaries = filteredGroups.map { group ->
    val countText = stringResource(Res.string.rule_group_rule_count, group.ruleCount)
    when {
      !group.supported -> unsupportedText
      group.description.isNotBlank() -> "${group.description} · $countText"
      else -> countText
    }
  }

  Scaffold(
    modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
    topBar = {
      AppBarWithSearch(
        scrollBehavior = scrollBehavior,
        state = searchBarState,
        colors = appBarColors,
        inputField = inputField,
        navigationIcon = {
          AnimatedVisibility(
            visible = searchBarState.targetValue == SearchBarValue.Collapsed,
            enter =
              slideIn(
                animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
                initialOffset = { IntOffset(-it.width, 0) },
              ),
            exit =
              slideOut(
                animationSpec = tween(durationMillis = 150),
                targetOffset = { IntOffset(-it.width, 0) },
              ),
          ) {
            IconButton(
              onClick = onBack,
              shapes = IconButtonDefaults.shapes(),
            ) {
              Icon(
                imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                contentDescription = backDesc,
              )
            }
          }
        },
        actions = {
          if (supportedGroups.isNotEmpty()) {
            AnimatedVisibility(
              visible = searchBarState.targetValue == SearchBarValue.Collapsed,
              enter =
                slideIn(
                  animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
                  initialOffset = { IntOffset(it.width, 0) },
                ),
              exit =
                slideOut(
                  animationSpec = tween(durationMillis = 150),
                  targetOffset = { IntOffset(it.width, 0) },
                ),
            ) {
              Box {
                IconButton(
                  onClick = { showOverflowMenu = true },
                  shapes = IconButtonDefaults.shapes(),
                ) {
                  Icon(
                    imageVector = Icons.Outlined.MoreVert,
                    contentDescription = null,
                  )
                }
                DropdownMenu(
                  expanded = showOverflowMenu,
                  onDismissRequest = { showOverflowMenu = false },
                ) {
                  DropdownMenuItem(
                    text = { Text(stringResource(Res.string.rule_groups_enable_all)) },
                    onClick = {
                      showOverflowMenu = false
                      viewModel.setAllRuleGroupsEnabled(sourceId, enabled = true)
                    },
                  )
                  DropdownMenuItem(
                    text = { Text(stringResource(Res.string.rule_groups_disable_all)) },
                    onClick = {
                      showOverflowMenu = false
                      viewModel.setAllRuleGroupsEnabled(sourceId, enabled = false)
                    },
                  )
                  DropdownMenuItem(
                    text = { Text(stringResource(Res.string.rule_groups_reset_default)) },
                    onClick = {
                      showOverflowMenu = false
                      viewModel.resetRuleGroups(sourceId)
                    },
                  )
                }
              }
            }
          }
        },
      )

      ExpandedFullScreenContainedSearchBar(
        state = searchBarState,
        inputField = inputField,
        colors = appBarColors.searchBarColors,
        windowInsets = {
          SearchBarDefaults.fullScreenWindowInsets.only(
            WindowInsetsSides.Top + WindowInsetsSides.Horizontal,
          )
        },
      ) {
        val expandedBottomPadding =
          WindowInsets.navigationBars.union(WindowInsets.ime).asPaddingValues()
        RuleGroupListContent(
          groups = filteredGroups,
          summaries = groupSummaries,
          overrides = overrides,
          headerTitle = null,
          emptyText = emptyText,
          listState = searchResultsListState,
          contentPadding =
            PaddingValues(
              top = 4.dp,
              bottom = expandedBottomPadding.calculateBottomPadding() + 8.dp,
            ),
          onToggleGroup = { group, checked -> viewModel.setRuleGroupEnabled(group, checked) },
        )
      }
    },
  ) { innerPadding ->
    RuleGroupListContent(
      groups = filteredGroups,
      summaries = groupSummaries,
      overrides = overrides,
      headerTitle = headerTitle,
      emptyText = emptyText,
      listState = listState,
      contentPadding = innerPadding,
      modifier = Modifier.consumeWindowInsets(innerPadding),
      onToggleGroup = { group, checked -> viewModel.setRuleGroupEnabled(group, checked) },
    )
  }
}

@Composable
private fun RuleGroupListContent(
  groups: List<IrRuleGroupInfo>,
  summaries: List<String>,
  overrides: RuleOverrides,
  headerTitle: String?,
  emptyText: String,
  listState: androidx.compose.foundation.lazy.LazyListState,
  contentPadding: PaddingValues,
  onToggleGroup: (IrRuleGroupInfo, Boolean) -> Unit,
  modifier: Modifier = Modifier,
) {
  if (groups.isEmpty()) {
    Box(
      modifier = modifier.fillMaxSize().padding(contentPadding),
      contentAlignment = Alignment.Center,
    ) {
      Text(
        text = emptyText,
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  } else {
    LazyColumn(
      state = listState,
      modifier = modifier.fillMaxSize(),
      contentPadding = contentPadding,
    ) {
      preferenceLazyGroup(title = headerTitle) {
        groups.forEachIndexed { index, group ->
          val isEnabled =
            group.supported &&
              overrides.isGroupEnabled(group.sourceId, group.groupKey, group.defaultEnabled)
          switch(
            title = group.name,
            summary = summaries[index],
            checked = isEnabled,
            enabled = group.supported,
            key = group.fullKey,
            onCheckedChange = { checked -> onToggleGroup(group, checked) },
          )
        }
      }
    }
  }
}
