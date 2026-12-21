package ru.ytunblock.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ru.ytunblock.app.CookieCheckState
import ru.ytunblock.app.EngineState
import ru.ytunblock.app.data.AppSettings
import ru.ytunblock.app.data.Cookies
import ru.ytunblock.app.data.DownloadItem
import ru.ytunblock.app.data.DownloadStatus
import ru.ytunblock.app.data.Storage
import ru.ytunblock.app.ui.components.SectionLabel
import ru.ytunblock.app.ui.theme.Accent
import ru.ytunblock.app.ui.theme.AppIcons
import ru.ytunblock.app.vpn.Strategies
import java.io.File

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    settings: AppSettings,
    engine: EngineState,
    cookieCheck: CookieCheckState,
    downloads: List<DownloadItem>,
    vpnAutostart: Boolean,
    vpnStrategy: String,
    vpnRunning: Boolean,
    onQuality: (Int) -> Unit,
    onSubfolder: (String) -> Unit,
    onDeleteAfterWatch: (Boolean) -> Unit,
    onVpnAutostart: (Boolean) -> Unit,
    onVpnStrategy: (String) -> Unit,
    onRetryEngine: () -> Unit,
    onClearFinished: () -> Unit,
    onMessage: (String) -> Unit,
    onCookiesSave: (String) -> Unit,
    onCookiesClear: () -> Unit,
    onVerifyCookies: () -> Unit,
    onGoogleLogin: () -> Unit,
    onDemoMode: (Boolean) -> Unit,
    onOpenVpn: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onShowOnboarding: () -> Unit,
    onBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var folder by remember(settings.subfolder) { mutableStateOf(settings.subfolder) }
    var cookiesText by remember(settings.cookiesRaw) { mutableStateOf(settings.cookiesRaw) }
    val totalSize = remember(downloads) { Storage.totalSize(context) }
    val doneCount = downloads.count { it.status == DownloadStatus.DONE }

    Column(modifier = modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text("Настройки") },
            navigationIcon = {
                if (onBack != null) {
                    IconButton(onClick = onBack) {
                        Icon(
                            AppIcons.ArrowBack,
                            contentDescription = "Назад",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.background,
            ),
        )

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item { SectionLabel("Качество по умолчанию") }
            item {
                SettingsCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        listOf(360, 720, 1080).forEach { quality ->
                            FilterChip(
                                selected = settings.quality == quality,
                                onClick = { onQuality(quality) },
                                label = { Text("${quality}p") },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = Accent.copy(alpha = 0.18f),
                                    selectedLabelColor = Accent,
                                ),
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Применяется к плееру и скачиванию. 720p стартует быстрее: " +
                            "обычно это один готовый поток без склейки. 1080p — больше трафика. " +
                            "Если такого качества у видео нет, возьмём ближайшее доступное.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            item { SectionLabel("Папка загрузок") }
            item {
                SettingsCard {
                    OutlinedTextField(
                        value = folder,
                        onValueChange = { folder = it.take(40) },
                        label = { Text("Подпапка (необязательно)") },
                        placeholder = { Text("например, Музыка") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Файлы: ${File(context.filesDir, "downloads").absolutePath}" +
                            if (folder.isBlank()) "" else "/$folder",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        Button(
                            onClick = {
                                onSubfolder(folder)
                                onMessage("Папка сохранена")
                            },
                            enabled = folder != settings.subfolder,
                            shape = RoundedCornerShape(10.dp),
                        ) { Text("Сохранить") }
                    }
                }
            }

            item { SectionLabel("Обход YouTube") }
            item {
                SettingsCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(AppIcons.Shield, null, tint = Accent, modifier = Modifier.size(22.dp))
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Включать при загрузке", fontWeight = FontWeight.Medium)
                            Text(
                                "После перезагрузки телефона обход запустится сам. Понадобится разрешение VPN.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Switch(checked = vpnAutostart, onCheckedChange = onVpnAutostart)
                    }
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "Стратегия по умолчанию",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Spacer(Modifier.height(6.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.Top,
                    ) {
                        Strategies.all.forEach { s ->
                            FilterChip(
                                selected = s.id == vpnStrategy,
                                onClick = { onVpnStrategy(s.id) },
                                label = { Text(s.title, fontSize = 12.sp) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = Accent.copy(alpha = 0.16f),
                                    selectedLabelColor = Accent,
                                ),
                            )
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        if (vpnRunning) {
                            "Обход включён. Новая стратегия применится после выключения и включения."
                        } else {
                            "Стратегию можно сменить и на экране «Обход»."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(onClick = onOpenVpn) {
                        Icon(AppIcons.Shield, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Открыть экран «Обход»")
                    }
                }
            }

            item { SectionLabel("Просмотр") }
            item {
                SettingsCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(AppIcons.DeleteSweep, null, tint = Accent, modifier = Modifier.size(22.dp))
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Удалять после просмотра", fontWeight = FontWeight.Medium)
                            Text(
                                "В нашем плеере отслеживается 90% просмотра — файл удаляется автоматически.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Switch(
                            checked = settings.deleteAfterWatch,
                            onCheckedChange = onDeleteAfterWatch,
                        )
                    }
                }
            }

            item { SectionLabel("Аккаунт YouTube") }
            item {
                SettingsCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier
                                .size(9.dp)
                                .background(
                                    color = if (Cookies.isSignedIn(settings.cookiesRaw)) {
                                        androidx.compose.ui.graphics.Color(0xFF6FD08C)
                                    } else {
                                        MaterialTheme.colorScheme.outline
                                    },
                                    shape = androidx.compose.foundation.shape.CircleShape,
                                )
                        )
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Cookies для запросов", fontWeight = FontWeight.Medium)
                            Text(
                                Cookies.statusText(settings.cookiesRaw),
                                style = MaterialTheme.typography.bodySmall,
                                color = if (Cookies.isSignedIn(settings.cookiesRaw)) {
                                    androidx.compose.ui.graphics.Color(0xFF6FD08C)
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Button(
                        onClick = onGoogleLogin,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(AppIcons.Person, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Войти через Google")
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Откроется страница входа Google. Приложение заберёт cookies входа и само " +
                            "подставит их в запросы — пароль останется на странице Google.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(14.dp))
                    Text(
                        "Запасной вариант — вставить cookies вручную",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(6.dp))
                    OutlinedTextField(
                        value = cookiesText,
                        onValueChange = { cookiesText = it.take(20_000) },
                        label = { Text("Cookies") },
                        placeholder = {
                            Text("SID=…; HSID=…; SSID=… или строки Netscape cookies.txt")
                        },
                        minLines = 3,
                        maxLines = 6,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Вставьте заголовок Cookie из браузера или файл cookies.txt. " +
                            "С ними рекомендации и поиск идут от вашего аккаунта. " +
                            "Строка хранится только на этом устройстве.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                onCookiesSave(cookiesText)
                                onMessage("Cookies сохранены")
                            },
                            enabled = cookiesText.trim() != settings.cookiesRaw.trim(),
                            shape = RoundedCornerShape(10.dp),
                        ) { Text("Сохранить") }
                        TextButton(
                            onClick = {
                                cookiesText = ""
                                onCookiesClear()
                                onMessage("Cookies удалены")
                            },
                            enabled = settings.cookiesRaw.isNotBlank() || cookiesText.isNotBlank(),
                        ) { Text("Очистить", color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = onVerifyCookies,
                        enabled = !cookieCheck.running,
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        if (cookieCheck.running) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text("Проверяем…")
                        } else {
                            Icon(AppIcons.Refresh, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Проверить cookies")
                        }
                    }
                    if (cookieCheck.message != null) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = cookieCheck.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = when (cookieCheck.ok) {
                                true -> androidx.compose.ui.graphics.Color(0xFF6FD08C)
                                false -> MaterialTheme.colorScheme.error
                                null -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                        cookieCheck.detail?.let { detail ->
                            Text(
                                text = detail,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            item { SectionLabel("Хранилище") }
            item {
                SettingsCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(AppIcons.Storage, null, tint = Accent, modifier = Modifier.size(22.dp))
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Занято файлами", fontWeight = FontWeight.Medium)
                            Text(
                                "${Storage.formatBytes(totalSize)} • готовых видео: $doneCount",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        TextButton(onClick = {
                            onClearFinished()
                            onMessage("Список завершённых очищен (файлы остались)")
                        }) { Text("Очистить список") }
                    }
                }
            }

            item { SectionLabel("Движки") }
            item {
                SettingsCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = if (engine.ready) AppIcons.CheckCircle else AppIcons.Memory,
                            contentDescription = null,
                            tint = if (engine.ready) androidx.compose.ui.graphics.Color(0xFF6FD08C) else MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(22.dp),
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                if (engine.ready) "Загрузка готова" else "Ошибка запуска",
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                "yt-dlp ${engine.ytdlpVersion ?: "…"} • ffmpeg на месте",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (!engine.ready && engine.error != null) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = engine.error,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Обход работает на ciadpi и tun2socks. Встроенный yt-dlp обновлён до 2024.10.22 — " +
                            "последней версии, совместимой со встроенным Python. Если YouTube снова изменит " +
                            "формат, скачивание может перестать работать.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(onClick = onRetryEngine) {
                        Icon(AppIcons.Memory, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Перезапустить движок")
                    }
                }
            }

            item { SectionLabel("Проверка и первый запуск") }
            item {
                SettingsCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(AppIcons.CheckCircle, null, tint = Accent, modifier = Modifier.size(22.dp))
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Проверка соединения", fontWeight = FontWeight.Medium)
                            Text(
                                "DNS, обход, YouTube, InnerTube, резолв потока, cookies и фон. " +
                                    "Отчёт копируется в буфер и отправляется текстом.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Button(
                        onClick = onOpenDiagnostics,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(AppIcons.CheckCircle, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(7.dp))
                        Text("Открыть проверку")
                    }
                    TextButton(onClick = onShowOnboarding) {
                        Icon(AppIcons.Bell, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "Подсказки первого запуска",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            item { SectionLabel("О приложении") }
            item {
                SettingsCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(AppIcons.Bolt, null, tint = Accent, modifier = Modifier.size(22.dp))
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Демо-режим", fontWeight = FontWeight.Medium)
                            Text(
                                "Тестовые карточки без обращения к YouTube — чтобы проверить интерфейс.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Switch(checked = settings.demoMode, onCheckedChange = onDemoMode)
                    }
                    Spacer(Modifier.height(12.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(AppIcons.HighQuality, null, tint = Accent, modifier = Modifier.size(22.dp))
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text("YtUnblock 1.0.0", fontWeight = FontWeight.Medium)
                            Text(
                                "Обход и загрузки в одном приложении",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "Обход затрагивает только YouTube. Видео скачиваются в память приложения. " +
                            "Соблюдайте авторские права и условия YouTube.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            item {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(AppIcons.Folder, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        "ru.ytunblock.app",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsCard(content: @Composable ColumnScope.() -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), content = content)
    }
}
