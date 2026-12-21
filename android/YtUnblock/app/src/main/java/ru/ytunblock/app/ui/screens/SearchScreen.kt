package ru.ytunblock.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import ru.ytunblock.app.net.FeedState
import ru.ytunblock.app.net.YtVideo
import ru.ytunblock.app.ui.components.MainMenuButton
import ru.ytunblock.app.ui.components.VideoFeed
import ru.ytunblock.app.ui.theme.Accent
import ru.ytunblock.app.ui.theme.AppIcons

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SearchScreen(
    state: FeedState,
    history: List<String>,
    initialQuery: String,
    deferredIds: Set<String>,
    onSearch: (String) -> Unit,
    onClearHistory: () -> Unit,
    onRetry: () -> Unit,
    onEnableDemo: () -> Unit,
    onDisableDemo: () -> Unit,
    onLoadMore: () -> Unit,
    onVideoClick: (YtVideo) -> Unit,
    onDefer: (YtVideo) -> Unit,
    onDownload: (YtVideo) -> Unit,
    onChannelClick: (YtVideo) -> Unit,
    onOpenVpn: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenDiagnostics: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    var query by remember { mutableStateOf(initialQuery) }
    val focus = LocalFocusManager.current
    val showHistory = query.isBlank() && !state.loading && state.error == null

    fun submit() {
        val value = query.trim()
        if (value.isBlank()) return
        focus.clearFocus()
        onSearch(value)
    }

    Column(modifier = modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text("Поиск", fontWeight = FontWeight.SemiBold) },
            actions = { MainMenuButton(onOpenVpn = onOpenVpn, onOpenSettings = onOpenSettings) },
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.background,
            ),
        )

        OutlinedTextField(
            value = query,
            onValueChange = { query = it.take(100) },
            placeholder = { Text("Что посмотреть?") },
            leadingIcon = {
                Icon(AppIcons.Search, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            },
            trailingIcon = {
                if (query.isNotEmpty()) {
                    IconButton(onClick = {
                        query = ""
                        focus.clearFocus()
                    }) {
                        Icon(
                            AppIcons.Close,
                            contentDescription = "Очистить",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
            singleLine = true,
            shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { submit() }),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = Accent.copy(alpha = 0.7f),
                unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
                focusedContainerColor = MaterialTheme.colorScheme.surface,
                unfocusedContainerColor = MaterialTheme.colorScheme.surface,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
        )

        if (showHistory) {
            Column(Modifier.fillMaxSize()) {
                if (history.isEmpty()) {
                    Column(
                        modifier = Modifier.fillMaxSize().padding(horizontal = 32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Icon(
                            AppIcons.Search,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(40.dp),
                        )
                        Spacer(Modifier.height(12.dp))
                        Text(
                            "Введите запрос",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "Найдём видео на YouTube и покажем их списком.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                } else {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 20.dp, end = 8.dp, top = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "Недавние запросы",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = onClearHistory) {
                            Text("Очистить", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    FlowRow(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        history.forEach { entry ->
                            AssistChip(
                                onClick = {
                                    query = entry
                                    onSearch(entry)
                                },
                                label = { Text(entry) },
                                leadingIcon = {
                                    Icon(
                                        AppIcons.Schedule,
                                        contentDescription = null,
                                        modifier = Modifier.size(15.dp),
                                    )
                                },
                                colors = AssistChipDefaults.assistChipColors(
                                    containerColor = MaterialTheme.colorScheme.surface,
                                    labelColor = MaterialTheme.colorScheme.onSurface,
                                ),
                                border = AssistChipDefaults.assistChipBorder(
                                    enabled = true,
                                    borderColor = MaterialTheme.colorScheme.outlineVariant,
                                ),
                            )
                        }
                    }
                }
            }
        } else {
            VideoFeed(
                state = state,
                deferredIds = deferredIds,
                onRetry = onRetry,
                onEnableDemo = onEnableDemo,
                onDisableDemo = onDisableDemo,
                onLoadMore = onLoadMore,
                onVideoClick = onVideoClick,
                onDefer = onDefer,
                onDownload = onDownload,
                onChannelClick = onChannelClick,
                onDiagnostics = onOpenDiagnostics,
                emptyTitle = "Ничего не найдено",
                emptyText = "Попробуйте другой запрос: короче или иначе сформулированный.",
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}
