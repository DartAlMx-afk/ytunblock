package ru.ytunblock.app.ui.screens

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import ru.ytunblock.app.ui.theme.Accent
import ru.ytunblock.app.ui.theme.AppIcons
import ru.ytunblock.app.ui.theme.Ok
import ru.ytunblock.app.ui.theme.SurfaceDark
import ru.ytunblock.app.ui.theme.SurfaceElevated
import ru.ytunblock.app.ui.theme.TextPrimary
import ru.ytunblock.app.ui.theme.TextSecondary

private const val STEP_COUNT = 3

/**
 * Онбординг первого запуска: разрешение VPN, исключение из экономии батареи
 * и уведомления. Показывается один раз; повторно открывается из настроек.
 * На vivo/iQOO дополнительно подсказываем про «Автозапуск» в прошивке.
 */
@Composable
fun OnboardingScreen(
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var step by rememberSaveable { mutableStateOf(0) }
    var vpnAllowed by remember { mutableStateOf(vpnGranted(context)) }
    var batteryIgnored by remember { mutableStateOf(isBatteryIgnored(context)) }
    var notificationsGranted by remember { mutableStateOf(notificationsAllowed(context)) }
    val vivoFamily = remember { isVivoFamily() }

    val vpnLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        vpnAllowed = result.resultCode == Activity.RESULT_OK || vpnGranted(context)
    }
    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        notificationsGranted = granted || notificationsAllowed(context)
    }

    // Пользователь возвращается из системных настроек — обновляем галочки.
    LaunchedEffect(Unit) {
        while (true) {
            vpnAllowed = vpnAllowed || vpnGranted(context)
            batteryIgnored = isBatteryIgnored(context)
            notificationsGranted = notificationsAllowed(context)
            delay(1_000)
        }
    }

    BackHandler(enabled = step > 0) { step-- }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { if (step > 0) step-- else onDone() }) {
                Icon(
                    if (step > 0) AppIcons.ArrowBack else AppIcons.Close,
                    contentDescription = if (step > 0) "Назад" else "Закрыть",
                    tint = TextSecondary,
                )
            }
            Column(Modifier.weight(1f)) {
                Text(
                    "Первый запуск",
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    color = TextPrimary,
                )
                Text(
                    "Шаг ${step + 1} из $STEP_COUNT · можно пропустить",
                    fontSize = 12.sp,
                    color = TextSecondary,
                )
            }
        }

        Spacer(Modifier.height(14.dp))
        StepDots(current = step)
        Spacer(Modifier.height(10.dp))

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val icon = when (step) {
                0 -> AppIcons.Shield
                1 -> AppIcons.Bolt
                else -> AppIcons.Bell
            }
            val title = when (step) {
                0 -> "Разрешите VPN"
                1 -> "Не экономить батарею"
                else -> "Уведомления"
            }
            val text = when (step) {
                0 -> "Через VPN приложение отправляет в обход только трафик YouTube — " +
                    "остальные приложения работают как обычно. Разрешение спросит система."
                1 -> "Система может останавливать обход и загрузки в фоне. Если отключить " +
                    "оптимизацию для YtUnblock, туннель и скачивания будут стабильнее."
                else -> "Уведомление показывает состояние обхода и управление плеером " +
                    "на экране блокировки. Без него приложение тоже работает."
            }

            Spacer(Modifier.height(6.dp))
            Box(
                modifier = Modifier
                    .size(84.dp)
                    .clip(RoundedCornerShape(26.dp))
                    .background(Accent.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, contentDescription = null, tint = Accent, modifier = Modifier.size(40.dp))
            }
            Spacer(Modifier.height(18.dp))
            Text(
                title,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
                color = TextPrimary,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text,
                fontSize = 14.sp,
                lineHeight = 20.sp,
                color = TextSecondary,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            Spacer(Modifier.height(18.dp))

            when (step) {
                0 -> PermissionAction(
                    granted = vpnAllowed,
                    grantedText = "Разрешение VPN выдано",
                    buttonText = "Разрешить VPN",
                    onClick = {
                        val prepare = VpnService.prepare(context)
                        if (prepare != null) {
                            runCatching { vpnLauncher.launch(prepare) }
                                .onFailure { openAppSettings(context) }
                        } else {
                            vpnAllowed = true
                        }
                    },
                )

                1 -> PermissionAction(
                    granted = batteryIgnored,
                    grantedText = "Экономия батареи не мешает",
                    buttonText = "Отключить оптимизацию",
                    onClick = { requestIgnoreBattery(context) },
                )

                else -> {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                        InfoLine("На этой версии Android отдельное разрешение не нужно")
                    } else {
                        PermissionAction(
                            granted = notificationsGranted,
                            grantedText = "Уведомления разрешены",
                            buttonText = "Разрешить уведомления",
                            onClick = {
                                runCatching {
                                    notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                }.onFailure { openAppSettings(context) }
                            },
                        )
                    }
                }
            }

            if (vivoFamily && step == 1) {
                Spacer(Modifier.height(18.dp))
                VivoHint(onOpenSettings = { openAppSettings(context) })
            }
        }

        Spacer(Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onDone) {
                Text("Пропустить", color = TextSecondary, fontSize = 13.sp)
            }
            Spacer(Modifier.weight(1f))
            Button(
                onClick = { if (step < STEP_COUNT - 1) step++ else onDone() },
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Accent,
                    contentColor = Color.White,
                ),
                modifier = Modifier.height(48.dp),
            ) {
                Text(
                    if (step < STEP_COUNT - 1) "Далее" else "Готово",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

@Composable
private fun StepDots(current: Int) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        repeat(STEP_COUNT) { index ->
            Box(
                Modifier
                    .weight(1f)
                    .height(4.dp)
                    .clip(CircleShape)
                    .background(if (index <= current) Accent else SurfaceElevated)
            )
        }
    }
}

@Composable
private fun PermissionAction(
    granted: Boolean,
    grantedText: String,
    buttonText: String,
    onClick: () -> Unit,
) {
    if (granted) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(12.dp))
                .background(SurfaceDark)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                AppIcons.CheckCircle,
                contentDescription = null,
                tint = Ok,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(grantedText, fontSize = 13.sp, color = TextPrimary)
        }
    } else {
        Button(
            onClick = onClick,
            shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = Accent,
                contentColor = Color.White,
            ),
            modifier = Modifier.fillMaxWidth(0.85f).height(48.dp),
        ) {
            Text(buttonText, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun InfoLine(text: String) {
    Text(
        text,
        fontSize = 12.sp,
        color = TextSecondary,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(SurfaceDark)
            .padding(horizontal = 14.dp, vertical = 10.dp),
    )
}

@Composable
private fun VivoHint(onOpenSettings: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(SurfaceDark)
            .padding(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(AppIcons.Bolt, contentDescription = null, tint = Accent, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Text(
                "Для vivo / iQOO",
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = TextPrimary,
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(
            "Разрешите «Автозапуск» для YtUnblock: Настройки → Приложения → YtUnblock → " +
                "Автозапуск. Иначе прошивка может выгружать обход из памяти. " +
                "Там же полезно снять ограничение фоновой активности.",
            fontSize = 12.sp,
            lineHeight = 17.sp,
            color = TextSecondary,
        )
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = onOpenSettings, shape = RoundedCornerShape(10.dp)) {
            Icon(AppIcons.Settings, null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text("Открыть настройки приложения", fontSize = 12.sp)
        }
    }
}

// -------------------------------------------------------------------- utils

private fun vpnGranted(context: Context): Boolean =
    runCatching { VpnService.prepare(context) == null }.getOrDefault(false)

private fun isBatteryIgnored(context: Context): Boolean = runCatching {
    context.getSystemService(PowerManager::class.java)
        .isIgnoringBatteryOptimizations(context.packageName)
}.getOrDefault(false)

private fun requestIgnoreBattery(context: Context) {
    val direct = Intent(
        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
        Uri.parse("package:${context.packageName}"),
    )
    val launched = runCatching { context.startActivity(direct) }.isSuccess
    if (!launched) {
        runCatching { context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
    }
}

private fun notificationsAllowed(context: Context): Boolean =
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        true
    } else {
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }

private fun isVivoFamily(): Boolean {
    val maker = Build.MANUFACTURER.lowercase()
    val brand = Build.BRAND.lowercase()
    return maker.contains("vivo") || brand.contains("vivo") ||
        maker.contains("iqoo") || brand.contains("iqoo")
}

private fun openAppSettings(context: Context) {
    val intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.parse("package:${context.packageName}"),
    )
    runCatching { context.startActivity(intent) }
}
