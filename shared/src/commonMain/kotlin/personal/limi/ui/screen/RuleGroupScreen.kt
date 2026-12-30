package personal.limi.ui.screen

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.dp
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
import limi.shared.generated.resources.rule_groups_search_placeholder
import limi.shared.generated.resources.untracker_rule
import org.jetbrains.compose.resources.stringResource
import personal.limi.ir.model.IrSource
import personal.limi.ui.MainViewModel
import personal.limi.ui.components.preference.preferenceLazyGroup
import personal.limi.ui.components.preference.switch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RuleGroupScreen(
  sourceId: String,
  viewModel: MainViewModel,
  onBack: () -> Unit,
) {
  val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
  val listState = rememberLazyListState()
  val layoutDirection = LocalLayoutDirection.current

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

  val searchState = rememberTextFieldState()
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

  var showOverflowMenu by remember { mutableStateOf(false) }

  Scaffold(
    modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
    topBar = {
      TopAppBar(
        title = {
          Column {
            Text(text = sourceTitle)
            if (supportedGroups.isNotEmpty()) {
              Text(
                text =
                  stringResource(
                    Res.string.rule_groups_enabled_summary,
                    enabledCount,
                    supportedGroups.size,
                  ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }
        },
        scrollBehavior = scrollBehavior,
        colors =
          TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.surface,
            scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
          ),
        navigationIcon = {
          IconButton(onClick = onBack) {
            Icon(
              imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
              contentDescription = stringResource(Res.string.back),
            )
          }
        },
        actions = {
          if (supportedGroups.isNotEmpty()) {
            Box {
              IconButton(onClick = { showOverflowMenu = true }) {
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
        },
      )
    },
  ) { innerPadding ->
    val unsupportedText = stringResource(Res.string.rule_group_unsupported)
    val searchPlaceholder = stringResource(Res.string.rule_groups_search_placeholder)
    val clearTextDesc = stringResource(Res.string.clear)
    val emptyText = stringResource(Res.string.rule_groups_empty)

    Column(
      modifier =
        Modifier.fillMaxSize()
          .padding(
            start = innerPadding.calculateStartPadding(layoutDirection),
            end = innerPadding.calculateEndPadding(layoutDirection),
            top = innerPadding.calculateTopPadding(),
          ),
    ) {
      if (groups.isNotEmpty()) {
        TextField(
          state = searchState,
          placeholder = { Text(searchPlaceholder) },
          shape = TextFieldDefaults.roundedShape,
          colors = TextFieldDefaults.tonalColors(),
          lineLimits = TextFieldLineLimits.SingleLine,
          trailingIcon = {
            if (searchState.text.isNotEmpty()) {
              IconButton(onClick = { searchState.clearText() }) {
                Icon(
                  imageVector = Icons.Outlined.Close,
                  contentDescription = clearTextDesc,
                )
              }
            }
          },
          modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        )
      }

      if (filteredGroups.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
          Text(
            text = emptyText,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      } else {
        val groupSummaries = filteredGroups.map { group ->
          val countText = stringResource(Res.string.rule_group_rule_count, group.ruleCount)
          when {
            !group.supported -> unsupportedText
            group.description.isNotBlank() -> "${group.description} · $countText"
            else -> countText
          }
        }

        LazyColumn(
          state = listState,
          modifier = Modifier.fillMaxSize(),
        ) {
          preferenceLazyGroup {
            filteredGroups.forEachIndexed { index, group ->
              val isEnabled =
                group.supported &&
                  overrides.isGroupEnabled(group.sourceId, group.groupKey, group.defaultEnabled)
              switch(
                title = group.name,
                summary = groupSummaries[index],
                checked = isEnabled,
                enabled = group.supported,
                key = group.fullKey,
                onCheckedChange = { checked -> viewModel.setRuleGroupEnabled(group, checked) },
              )
            }
          }
          item { Spacer(Modifier.height(innerPadding.calculateBottomPadding() + 8.dp)) }
        }
      }
    }
  }
}
