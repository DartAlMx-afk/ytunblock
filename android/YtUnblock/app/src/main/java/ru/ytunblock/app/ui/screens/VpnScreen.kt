package ru.ytunblock.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ru.ytunblock.app.ui.theme.Accent
import ru.ytunblock.app.ui.theme.AppIcons
import ru.ytunblock.app.ui.theme.Ok
import ru.ytunblock.app.ui.theme.SurfaceDark
import ru.ytunblock.app.ui.theme.SurfaceElevated
import ru.ytunblock.app.ui.theme.TextPrimary
import ru.ytunblock.app.ui.theme.TextSecondary
import ru.ytunblock.app.ui.theme.Warn
import ru.ytunblock.app.net.DohStatus
import ru.ytunblock.app.vpn.Strategies

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VpnScreen(
    running: Boolean,
    status: String,
    stats: String,
    port: Int,
    strategyId: String,
    logs: List<String>,
    onToggle: () -> Unit,
    onSelectStrategy: (String) -> Unit,
    onClearLog: () -> Unit,
    onBack: (() -> Unit)? = null,
    dns: DohStatus? = null,
    modifier: Modifier = Modifier,
) {
    val selected = Strategies.byId(strategyId)
    val listState = rememberLazyListState()
    LaunchedEffect(logs.size) {
        if (logs.isNotEmpty()) listState.scrollToItem(logs.size - 1)
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (onBack != null) {
                IconButton(onClick = onBack) {
                    Icon(
                        AppIcons.ArrowBack,
                        contentDescription = "Назад",
                        tint = TextSecondary,
                    )
                }
                Spacer(Modifier.width(4.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(
                    "Обход",
                    fontSize = 26.sp,
                    fontWeight = FontWeight.Bold,
                    color = TextPrimary,
                )
                Text(
                    "YouTube без помех · трафик других приложений не затрагивается",
                    fontSize = 12.sp,
                    color = TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        Spacer(Modifier.height(14.dp))

        // --- статус ---
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(SurfaceDark)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(16.dp))
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(11.dp)
                    .clip(CircleShape)
                    .background(
                        when {
                            running -> Ok
                            status.startsWith("Ошибка") -> Accent
                            status == "Запуск…" -> Warn
                            else -> Color(0xFF6B7280)
                        }
                    )
            )
            Spacer(Modifier.width(11.dp))
            Column(Modifier.weight(1f)) {
                Text(status, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = TextPrimary)
                Text(
                    when {
                        port > 0 -> "Порт $port · только YouTube"
                        running -> "Только YouTube"
                        else -> "Трафик идёт напрямую"
                    },
                    fontSize = 11.sp,
                    color = TextSecondary,
                )
                if (stats.isNotBlank()) {
                    Text(
                        stats,
                        fontSize = 10.sp,
                        color = TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        Spacer(Modifier.height(14.dp))

        DnsCard(dns)

        Spacer(Modifier.height(12.dp))

        Text("СТРАТЕГИЯ", fontSize = 10.sp, color = TextSecondary, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(6.dp))

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.Top,
        ) {
            Strategies.all.forEach { s ->
                FilterChip(
                    selected = s.id == strategyId,
                    onClick = { onSelectStrategy(s.id) },
                    enabled = !running,
                    label = { Text(s.title, fontSize = 12.sp) },
                    shape = RoundedCornerShape(10.dp),
                    colors = FilterChipDefaults.filterChipColors(
                        containerColor = SurfaceDark,
                        labelColor = TextSecondary,
                        selectedContainerColor = Accent.copy(alpha = 0.16f),
                        selectedLabelColor = Accent,
                    ),
                    border = FilterChipDefaults.filterChipBorder(
                        enabled = !running,
                        selected = s.id == strategyId,
                        borderColor = MaterialTheme.colorScheme.outlineVariant,
                        selectedBorderColor = Accent,
                    ),
                )
            }
        }
        Text(
            selected.subtitle,
            fontSize = 11.sp,
            color = TextSecondary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 4.dp, top = 2.dp),
        )

        Spacer(Modifier.height(12.dp))

        Button(
            onClick = onToggle,
            modifier = Modifier.fillMaxWidth().height(52.dp),
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (running) SurfaceElevated else Accent,
                contentColor = Color.White,
            ),
        ) {
            Text(
                if (running) "Выключить" else "Включить",
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
            )
        }

        if (running) {
            Text(
                "Выключите обход, чтобы сменить стратегию",
                fontSize = 10.sp,
                color = TextSecondary,
                modifier = Modifier.padding(start = 4.dp, top = 4.dp),
            )
        }

        Spacer(Modifier.height(10.dp))

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("ЖУРНАЛ", fontSize = 10.sp, color = TextSecondary, fontWeight = FontWeight.Bold)
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onClearLog) { Text("Очистить", fontSize = 11.sp, color = TextSecondary) }
        }

        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(12.dp))
                .background(SurfaceDark)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp))
                .padding(10.dp),
        ) {
            if (logs.isEmpty()) {
                item {
                    Text("Здесь появятся сообщения о работе обхода", fontSize = 11.sp, color = TextSecondary)
                }
            }
            items(logs) { line ->
                Text(
                    line,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    color = when {
                        line.contains("ОШИБКА") -> Accent
                        line.contains("[hev]") -> Warn
                        else -> Color(0xFFC6CCD8)
                    },
                    modifier = Modifier.padding(vertical = 1.dp),
                )
            }
        }
    }
}

/**
 * Строка про DNS. Если системный резолвер отдаёт подменённый адрес, а DoH
 * работает — показываем зелёное «обходим через DoH»: приложение и плеер
 * получают настоящие адреса, от пользователя ничего не требуется.
 */
@Composable
private fun DnsCard(dns: DohStatus?) {
    val active = dns?.ok == true
    val color = when {
        active -> Ok
        dns == null -> TextSecondary
        else -> Warn
    }
    val title = when {
        dns == null -> "DNS: проверяем…"
        active && dns.intercepted == true -> "DNS: обходим через DoH"
        active -> "DNS: системный в порядке"
        else -> "DNS: DoH недоступен"
    }
    val subtitle = when {
        dns == null -> "Свой резолвер: Cloudflare, Google, Quad9"
        active -> buildString {
            append("${dns.host} → ${dns.dohAddress}")
            append(" · ${dns.provider} · ${dns.elapsedMs} мс")
            if (dns.cached) append(" (кэш)")
            if (dns.intercepted == true) append(" · системный: ${dns.systemAddress}")
        }

        else -> "используется системный резолв · ${dns.error ?: "нет ответа"}"
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(SurfaceDark)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(14.dp))
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(9.dp)
                .clip(CircleShape)
                .background(color),
        )
        Spacer(Modifier.width(11.dp))
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = color)
            Text(
                subtitle,
                fontSize = 10.sp,
                color = TextSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
