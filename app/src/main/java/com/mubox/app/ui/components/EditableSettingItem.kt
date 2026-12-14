package com.mubox.app.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import com.mubox.app.R

@Composable
fun EditableTextItem(
    title: String,
    value: String,
    onValueChange: (String) -> Unit,
    icon: ImageVector? = null,
    subtitle: String? = null,
    sensitive: Boolean = false,
    enabled: Boolean = true
) {
    var showDialog by remember { mutableStateOf(false) }
    // 凭据默认打码，点眼睛临时明文；离开页面自动恢复（remember 不持久化）。
    var sensitiveVisible by remember { mutableStateOf(false) }
    val displayValue = if (sensitive && !sensitiveVisible && value.isNotEmpty()) {
        "•".repeat(value.length.coerceIn(8, 16))
    } else {
        value
    }

    if (showDialog) {
        InputDialog(
            title = stringResource(R.string.common_edit_title, title),
            initialValue = value,
            confirmText = stringResource(R.string.common_ok),
            sensitive = sensitive,
            onConfirm = {
                onValueChange(it)
                showDialog = false
            },
            onDismiss = { showDialog = false }
        )
    }

    val eyeTrailing: @Composable (() -> Unit)? =
        if (sensitive && value.isNotEmpty()) {
            {
                IconButton(onClick = { sensitiveVisible = !sensitiveVisible }) {
                    Icon(
                        imageVector = if (sensitiveVisible) {
                            Icons.Rounded.VisibilityOff
                        } else {
                            Icons.Rounded.Visibility
                        },
                        contentDescription = stringResource(
                            if (sensitiveVisible) R.string.common_hide else R.string.common_show
                        )
                    )
                }
            }
        } else {
            null
        }

    SettingItem(
        title = title,
        value = displayValue,
        subtitle = subtitle,
        icon = icon,
        enabled = enabled,
        onClick = { showDialog = true },
        trailing = eyeTrailing
    )
}

@Composable
fun EditableMultilineTextItem(
    title: String,
    value: String,
    onValueChange: (String) -> Unit,
    icon: ImageVector? = null,
    subtitle: String? = null,
    placeholder: String = ""
) {
    var showDialog by remember { mutableStateOf(false) }

    if (showDialog) {
        InputDialog(
            title = stringResource(R.string.common_edit_title, title),
            initialValue = value,
            placeholder = placeholder,
            confirmText = stringResource(R.string.common_ok),
            singleLine = false,
            minLines = 4,
            maxLines = 8,
            onConfirm = {
                onValueChange(it)
                showDialog = false
            },
            onDismiss = { showDialog = false }
        )
    }

    SettingItem(
        title = title,
        value = value,
        subtitle = subtitle,
        icon = icon,
        onClick = { showDialog = true }
    )
}

@Composable
fun EditableSelectionItem(
    title: String,
    value: String,
    options: List<String>,
    onValueChange: (String) -> Unit,
    icon: ImageVector? = null,
    subtitle: String? = null,
    optionsHeight: androidx.compose.ui.unit.Dp? = null
) {
    var showDialog by remember { mutableStateOf(false) }

    if (showDialog) {
        SingleSelectDialog(
            title = stringResource(R.string.common_select_title, title),
            options = options,
            selectedIndex = options.indexOf(value).coerceAtLeast(0),
            optionsHeight = optionsHeight,
            onSelect = { index ->
                onValueChange(options[index])
                showDialog = false
            },
            onDismiss = { showDialog = false }
        )
    }

    SettingItem(
        title = title,
        value = value,
        subtitle = subtitle,
        icon = icon,
        onClick = { showDialog = true }
    )
}
