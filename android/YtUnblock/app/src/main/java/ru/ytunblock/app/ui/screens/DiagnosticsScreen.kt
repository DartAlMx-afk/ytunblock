package ru.ytunblock.app.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ru.ytunblock.app.diagnostics.CheckStatus
import ru.ytunblock.app.diagnostics.DiagnosticCheck
import ru.ytunblock.app.diagnostics.DiagnosticsState
import ru.ytunblock.app.ui.theme.Accent
import ru.ytunblock.app.ui.theme.AppIcons
import ru.ytunblock.app.ui.theme.Ok
import ru.ytunblock.app.ui.theme.SurfaceDark
import ru.ytunblock.app.ui.theme.SurfaceElevated
import ru.ytunblock.app.ui.theme.TextPrimary
import ru.ytunblock.app.ui.theme.TextSecondary
import ru.ytunblock.app.ui.theme.Warn

/**
 * Экран «Проверка»: последовательная диагностика сети, обхода и движков.
 * Отчёт копируется в буфер обмена и отправляется через share — cookies
 * в него не попадают (см. [ru.ytunblock.app.diagnostics.DiagnosticsController]).
 */
@Composable
fun DiagnosticsScreen(
    state: DiagnosticsState,
    onRun: () -> Unit,
    onMessage: (String) -> Unit,
    onBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current

    fun copyReport() {
        val text = state.report
        if (text.isBlank()) {
            onMessage("Сначала запустите проверку")
            return
        }
        val manager = context.getSystemService(ClipboardManager::class.java)
        val ok = runCatching {
            manager?.setPrimaryClip(ClipData.newPlainText("YtUnblock — отчёт", text))
        }.isSuccess
        if (ok) {
            Log.i("Diagnostics", "отчёт скопирован в буфер: ${text.length} символов")
            onMessage("Отчёт скопирован в буфер обмена")
        } else {
            onMessage("Не удалось скопировать отчёт")
        }
    }

    fun shareReport() {
        val text = state.report
        if (text.isBlank()) {
            onMessage("Сначала запустите проверку")
            return
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "YtUnblock — отчёт проверки")
            putExtra(Intent.EXTRA_TEXT, text)
        }
        runCatching { context.startActivity(Intent.createChooser(intent, "Отправить отчёт")) }
            .onFailure { onMessage("Не нашлось приложения для отправки") }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (onBack != null) {
                IconButton(onClick = onBack) {
                    Icon(AppIcons.ArrowBack, contentDescription = "Назад", tint = TextSecondary)
                }
                Spacer(Modifier.width(4.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(
                    "Проверка",
                    fontSize = 26.sp,
                    fontWeight = FontWeight.Bold,
                    color = TextPrimary,
                )
                Text(
                    "Сеть, обход, YouTube, движки, cookies и фон",
                    fontSize = 12.sp,
                    color = TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(onClick = onRun, enabled = !state.running) {
                Icon(
                    AppIcons.Refresh,
                    contentDescription = "Запустить проверку",
                    tint = if (state.running) TextSecondary else Accent,
                )
            }
        }

        Spacer(Modifier.height(12.dp))

        SummaryCard(state = state, onRun = onRun)

        Spacer(Modifier.height(12.dp))

        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            contentPadding = PaddingValues(bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(state.checks, key = { it.id }) { check -> CheckRow(check) }
        }

        if (state.savedPath != null) {
            Text(
                "Отчёт сохранён: files/diagnostics.txt",
                fontSize = 10.sp,
                color = TextSecondary,
                modifier = Modifier.padding(bottom = 6.dp),
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = ::copyReport,
                enabled = state.report.isNotBlank(),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Accent,
                    contentColor = Color.White,
                ),
                modifier = Modifier.weight(1f).height(48.dp),
            ) {
                Icon(AppIcons.CheckCircle, null, modifier = Modifier.size(17.dp))
                Spacer(Modifier.width(7.dp))
                Text("Скопировать отчёт", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
            OutlinedButton(
                onClick = ::shareReport,
                enabled = state.report.isNotBlank(),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.weight(0.6f).height(48.dp),
            ) {
                Icon(AppIcons.OpenInNew, null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(7.dp))
                Text("Отправить", fontSize = 13.sp)
            }
        }
    }
}

@Composable
private fun SummaryCard(state: DiagnosticsState, onRun: () -> Unit) {
    val done = state.checks.count {
        it.status == CheckStatus.OK || it.status == CheckStatus.ERROR || it.status == CheckStatus.SKIP
    }
    val total = state.checks.size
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
                        state.running -> Warn
                        state.errorCount > 0 -> Accent
                        state.finished -> Ok
                        else -> Color(0xFF6B7280)
                    }
                ),
        )
        Spacer(Modifier.width(11.dp))
        Column(Modifier.weight(1f)) {
            Text(
                when {
                    state.running -> "Проверяем… $done из $total"
                    state.finished -> "Готово: ${state.okCount} OK · ${state.errorCount} " +
                        plural(state.errorCount, "ошибка", "ошибки", "ошибок")
                    else -> "Проверка ещё не запускалась"
                },
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = TextPrimary,
            )
            Text(
                when {
                    state.running -> "Пункты выполняются по очереди, это занимает до минуты"
                    state.finished && state.skipCount > 0 ->
                        "Пропущено: ${state.skipCount} · отчёт можно скопировать"
                    state.finished -> "Отчёт можно скопировать или отправить"
                    else -> "Проверит сеть, обход и движки без изменения настроек"
                },
                fontSize = 11.sp,
                color = TextSecondary,
            )
        }
        Spacer(Modifier.width(8.dp))
        if (state.running) {
            CircularProgressIndicator(
                modifier = Modifier.size(22.dp),
                color = Accent,
                strokeWidth = 2.dp,
            )
        } else {
            Button(
                onClick = onRun,
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = SurfaceElevated,
                    contentColor = TextPrimary,
                ),
            ) {
                Text(if (state.finished) "Повторить" else "Запустить", fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun CheckRow(check: DiagnosticCheck) {
    val statusColor = when (check.status) {
        CheckStatus.OK -> Ok
        CheckStatus.ERROR -> MaterialTheme.colorScheme.error
        CheckStatus.SKIP -> TextSecondary
        CheckStatus.RUNNING -> Warn
        CheckStatus.PENDING -> TextSecondary
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(SurfaceDark)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) {
            when (check.status) {
                CheckStatus.RUNNING -> CircularProgressIndicator(
                    modifier = Modifier.size(15.dp),
                    color = Warn,
                    strokeWidth = 2.dp,
                )

                else -> Icon(
                    imageVector = when (check.status) {
                        CheckStatus.OK -> AppIcons.CheckCircle
                        CheckStatus.ERROR -> AppIcons.ErrorOutline
                        else -> AppIcons.Schedule
                    },
                    contentDescription = null,
                    tint = statusColor,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    check.title,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = TextPrimary,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    statusText(check.status),
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = statusColor,
                    modifier = Modifier.padding(end = 6.dp),
                )
                if (check.durationMs > 0) {
                    Text(
                        formatDuration(check.durationMs),
                        fontSize = 10.sp,
                        color = statusColor,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
            if (check.detail.isNotBlank()) {
                Spacer(Modifier.height(3.dp))
                Text(
                    check.detail,
                    fontSize = 10.sp,
                    lineHeight = 14.sp,
                    fontFamily = FontFamily.Monospace,
                    color = if (check.status == CheckStatus.ERROR) {
                        MaterialTheme.colorScheme.error.copy(alpha = 0.85f)
                    } else {
                        TextSecondary
                    },
                )
            }
        }
    }
}

private fun formatDuration(ms: Long): String =
    if (ms < 1_000) "$ms мс" else String.format(java.util.Locale.US, "%.1f с", ms / 1000.0)

private fun statusText(status: CheckStatus): String = when (status) {
    CheckStatus.OK -> "OK"
    CheckStatus.ERROR -> "ошибка"
    CheckStatus.SKIP -> "пропущено"
    CheckStatus.RUNNING -> "идёт"
    CheckStatus.PENDING -> "ожидание"
}

private fun plural(count: Int, one: String, few: String, many: String): String {
    val mod100 = count % 100
    val mod10 = count % 10
    return when {
        mod100 in 11..14 -> many
        mod10 == 1 -> one
        mod10 in 2..4 -> few
        else -> many
    }
}
