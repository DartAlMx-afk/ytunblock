package ru.ytunblock.app.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import ru.ytunblock.app.ui.theme.AppIcons

/**
 * Верхнее меню: обход и настройки больше не занимают место в нижней навигации,
 * но остаются в одном нажатии с любого основного экрана.
 */
@Composable
fun MainMenuButton(
    onOpenVpn: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }

    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(
                AppIcons.MoreVert,
                contentDescription = "Ещё",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text("Обход YouTube") },
                leadingIcon = { Icon(AppIcons.Shield, null, modifier = Modifier.size(18.dp)) },
                onClick = {
                    expanded = false
                    onOpenVpn()
                },
            )
            DropdownMenuItem(
                text = { Text("Настройки") },
                leadingIcon = { Icon(AppIcons.Settings, null, modifier = Modifier.size(18.dp)) },
                onClick = {
                    expanded = false
                    onOpenSettings()
                },
            )
        }
    }
}
