package com.mubox.app.ui.components

import androidx.compose.ui.res.stringResource
import com.mubox.app.R
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.luminance
import com.mubox.app.model.AppGradientTheme
import com.mubox.app.ui.theme.backgroundGradientColors
import com.mubox.app.ui.theme.popupSurfaceBorderColor
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.RadioButtonChecked
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import com.mubox.app.ui.theme.Destructive
import com.mubox.app.ui.theme.Neutral500
import com.mubox.app.ui.theme.isLiquidGlassTheme
import com.mubox.app.ui.theme.liquidGlassButtonColors
import com.mubox.app.ui.theme.liquidGlassButtonContentColor
import com.mubox.app.ui.theme.liquidGlassButtonPanel
import com.mubox.app.ui.theme.liquidGlassMutedContentColor
import com.mubox.app.ui.theme.liquidGlassOutlinedTextFieldColors
import com.mubox.app.ui.theme.liquidGlassDialogPanel
import com.mubox.app.ui.theme.popupSurfaceColor
import com.mubox.app.ui.theme.liquidGlassPanel
import com.mubox.app.ui.theme.LiquidGlassDialogEffect
import com.mubox.app.ui.theme.liquidGlassPressFeedback
import com.mubox.app.ui.theme.liquidGlassTextFieldBorderColor
import com.mubox.app.ui.theme.liquidGlassTextFieldContainerColor
import com.mubox.app.ui.theme.liquidGlassTextFieldPanel
import com.mubox.app.ui.theme.liquidGlassTextButtonContentColor
import com.mubox.app.ui.theme.liquidGlassTextButtonColors
import com.mubox.app.ui.theme.liquidGlassTextButtonPanel
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween

@Composable
private fun Modifier.dialogPanel(shape: RoundedCornerShape = RoundedCornerShape(28.dp)): Modifier {
    return this.background(popupSurfaceColor(), shape)
        .liquidGlassDialogPanel(shape = shape, shadowElevation = 22.dp)
}

@Composable
private fun Modifier.dialogOptionPanel(isSelected: Boolean): Modifier {
    val shape = RoundedCornerShape(12.dp)
    if (isLiquidGlassTheme()) {
        return this.liquidGlassPanel(shape = shape, selected = isSelected, shadowElevation = 4.dp)
    } else {
        return background(
            if (isSelected) {
                MaterialTheme.colorScheme.primary.copy(alpha = 0.1f)
            } else {
                Color.Transparent
            },
            shape
        )
    }
}

@Composable
private fun confirmDialogActionButton(
    confirmText: String,
    isDestructive: Boolean,
    onConfirm: () -> Unit
) {
    val defaultContainerColor = if (isDestructive) Destructive else MaterialTheme.colorScheme.primary
    val defaultContentColor = if (isDestructive) Color.White else MaterialTheme.colorScheme.onPrimary
    val liquidContentColor = if (isDestructive) Destructive else MaterialTheme.colorScheme.primary
    val contentColor = liquidGlassButtonContentColor(
        defaultColor = defaultContentColor,
        liquidColor = liquidContentColor
    )

    Button(
        onClick = onConfirm,
        modifier = Modifier
            .fillMaxWidth()
            .height(50.dp)
            .liquidGlassButtonPanel(shape = RoundedCornerShape(25.dp)),
        colors = liquidGlassButtonColors(
            defaultContainerColor = defaultContainerColor,
            defaultContentColor = defaultContentColor,
            liquidContentColor = liquidContentColor
        ),
        shape = RoundedCornerShape(25.dp)
    ) {
        Text(
            text = confirmText,
            fontWeight = FontWeight.Bold,
            color = contentColor
        )
    }
}

@Composable
fun ConfirmDialog(
    title: String,
    message: String,
    confirmText: String = stringResource(R.string.common_confirm),
    isDestructive: Boolean = false,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        LiquidGlassDialogEffect()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .dialogPanel()
                .padding(24.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(24.dp))

            confirmDialogActionButton(
                confirmText = confirmText,
                isDestructive = isDestructive,
                onConfirm = onConfirm
            )

            Spacer(modifier = Modifier.height(8.dp))

            TextButton(
                onClick = onDismiss,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp)
                    .liquidGlassTextButtonPanel(shape = RoundedCornerShape(25.dp)),
                colors = liquidGlassTextButtonColors(
                    contentColor = liquidGlassTextButtonContentColor(
                        defaultColor = Neutral500,
                        liquidColor = liquidGlassMutedContentColor(Neutral500)
                    )
                )
            ) {
                Text(stringResource(R.string.common_cancel))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
@Suppress("LongMethod")
fun InputDialog(
    title: String,
    initialValue: String = "",
    placeholder: String = "",
    confirmText: String = stringResource(R.string.common_confirm),
    singleLine: Boolean = true,
    minLines: Int = 1,
    maxLines: Int = if (singleLine) 1 else 6,
    isConfirmEnabled: (String) -> Boolean = { true },
    sensitive: Boolean = false,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var text by rememberSaveable(initialValue) { mutableStateOf(initialValue) }
    var sensitiveVisible by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val scrollState = rememberScrollState()
    val textFieldShape = RoundedCornerShape(16.dp)

    Dialog(onDismissRequest = onDismiss) {
        LiquidGlassDialogEffect()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .dialogPanel()
                .padding(24.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(16.dp))

            BasicTextField(
                value = text,
                onValueChange = { text = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .liquidGlassTextFieldPanel(shape = textFieldShape)
                    .then(if (singleLine) Modifier.horizontalScroll(scrollState) else Modifier),
                singleLine = singleLine,
                minLines = minLines,
                maxLines = maxLines,
                visualTransformation = if (sensitive && !sensitiveVisible) {
                    PasswordVisualTransformation()
                } else {
                    VisualTransformation.None
                },
                textStyle = MaterialTheme.typography.bodyLarge.copy(
                    color = MaterialTheme.colorScheme.onSurface
                ),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                interactionSource = interactionSource,
                decorationBox = { innerTextField ->
                    OutlinedTextFieldDefaults.DecorationBox(
                        value = text,
                        innerTextField = innerTextField,
                        enabled = true,
                        singleLine = singleLine,
                        visualTransformation = if (sensitive && !sensitiveVisible) {
                            PasswordVisualTransformation()
                        } else {
                            VisualTransformation.None
                        },
                        interactionSource = interactionSource,
                        placeholder = {
                            Text(
                                text = placeholder,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                            )
                        },
                        colors = liquidGlassOutlinedTextFieldColors(
                            focusedTextColor = MaterialTheme.colorScheme.onSurface,
                            unfocusedTextColor = MaterialTheme.colorScheme.onSurface,
                            focusedBorderColor = liquidGlassTextFieldBorderColor(MaterialTheme.colorScheme.primary),
                            unfocusedBorderColor = liquidGlassTextFieldBorderColor(MaterialTheme.colorScheme.outline),
                            focusedContainerColor = liquidGlassTextFieldContainerColor(Color.Transparent),
                            unfocusedContainerColor = liquidGlassTextFieldContainerColor(Color.Transparent),
                            focusedLabelColor = MaterialTheme.colorScheme.primary,
                            unfocusedLabelColor = MaterialTheme.colorScheme.onSurfaceVariant
                        ),
                        container = {
                            OutlinedTextFieldDefaults.Container(
                                enabled = true,
                                isError = false,
                                interactionSource = interactionSource,
                                colors = liquidGlassOutlinedTextFieldColors(
                                    focusedBorderColor = liquidGlassTextFieldBorderColor(
                                        MaterialTheme.colorScheme.primary
                                    ),
                                    unfocusedBorderColor = liquidGlassTextFieldBorderColor(
                                        MaterialTheme.colorScheme.outline
                                    ),
                                    focusedContainerColor = liquidGlassTextFieldContainerColor(Color.Transparent),
                                    unfocusedContainerColor = liquidGlassTextFieldContainerColor(Color.Transparent)
                                ),
                                shape = textFieldShape
                            )
                        }
                    )
                }
            )

            if (sensitive) {
                TextButton(onClick = { sensitiveVisible = !sensitiveVisible }) {
                    Text(
                        stringResource(
                            if (sensitiveVisible) R.string.common_hide else R.string.common_show
                        )
                    )
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            Button(
                onClick = { onConfirm(text) },
                enabled = isConfirmEnabled(text),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp)
                    .liquidGlassButtonPanel(shape = RoundedCornerShape(25.dp)),
                colors = liquidGlassButtonColors(
                    defaultContainerColor = MaterialTheme.colorScheme.primary,
                    defaultContentColor = MaterialTheme.colorScheme.onPrimary
                ),
                shape = RoundedCornerShape(25.dp)
            ) {
                Text(
                    text = confirmText,
                    fontWeight = FontWeight.Bold,
                    color = liquidGlassButtonContentColor(MaterialTheme.colorScheme.onPrimary)
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            TextButton(
                onClick = onDismiss,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp)
                    .liquidGlassTextButtonPanel(shape = RoundedCornerShape(25.dp)),
                colors = liquidGlassTextButtonColors(
                    contentColor = liquidGlassTextButtonContentColor(
                        defaultColor = Neutral500,
                        liquidColor = liquidGlassMutedContentColor(Neutral500)
                    )
                )
            ) {
                Text(stringResource(R.string.common_cancel))
            }
        }
    }
}

internal fun resolveVisibleSelectedPackages(
    selectedPackages: Set<String>,
    visiblePackages: Set<String>,
    originalSelectedPackages: Set<String> = emptySet()
): List<String> {
    val invisibleKept = originalSelectedPackages.filter { it !in visiblePackages }
    val visibleKept = selectedPackages.filter { it in visiblePackages }
    return (invisibleKept + visibleKept).sorted()
}

@Composable
@Suppress("LongMethod")
private fun SingleSelectOptions(
    options: List<String>,
    selectedIndex: Int,
    onSelected: (Int) -> Unit,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp)
) {
    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(contentPadding),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        options.forEachIndexed { index, option ->
            val isSelected = index == selectedIndex
            val textColorState = animateColorAsState(
                targetValue = if (isSelected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                animationSpec = tween(220),
                label = "dialog_option_text_color"
            )
            val iconTintState = animateColorAsState(
                targetValue = if (isSelected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                animationSpec = tween(220),
                label = "dialog_option_icon_tint"
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .dialogOptionPanel(isSelected = isSelected)
                    .liquidGlassPressFeedback(
                        label = "liquid_glass_dialog_option_scale"
                    ) {
                        onSelected(index)
                    }
                    .padding(vertical = 14.dp, horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = if (isSelected) {
                        Icons.Rounded.RadioButtonChecked
                    } else {
                        Icons.Rounded.RadioButtonUnchecked
                    },
                    contentDescription = null,
                    tint = iconTintState.value,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(modifier = Modifier.width(16.dp))
                Text(
                    text = option,
                    style = MaterialTheme.typography.bodyLarge,
                    color = textColorState.value
                )
            }
        }
    }
}

@Composable
@Suppress("LongMethod", "CognitiveComplexMethod")
fun SingleSelectDialog(
    title: String,
    options: List<String>,
    selectedIndex: Int,
    optionsHeight: androidx.compose.ui.unit.Dp? = null,
    fullScreen: Boolean = false,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    // 以 selectedIndex 作为初始值，并在外部选中项变化时同步。
    var tempSelectedIndex by remember(selectedIndex) { mutableIntStateOf(selectedIndex) }
    val canConfirm = tempSelectedIndex in options.indices

    if (fullScreen) {
        FullScreenDialogPage(
            title = title,
            onDismiss = onDismiss,
            actions = {
                IconButton(
                    modifier = Modifier.fillMaxSize(),
                    onClick = { if (canConfirm) onSelect(tempSelectedIndex) },
                    enabled = canConfirm
                ) {
                    Text(
                        text = stringResource(R.string.common_ok),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onBackground.copy(
                            alpha = if (canConfirm) 1f else 0.38f
                        )
                    )
                }
            }
        ) { contentTopPadding ->
            SingleSelectOptions(
                options = options,
                selectedIndex = tempSelectedIndex,
                onSelected = { tempSelectedIndex = it },
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = 16.dp,
                    top = contentTopPadding + 12.dp,
                    end = 16.dp,
                    bottom = 12.dp
                )
            )
        }
        return
    }

    Dialog(onDismissRequest = onDismiss) {
        LiquidGlassDialogEffect()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .dialogPanel()
                .padding(24.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(16.dp))

            Box(
                modifier = Modifier
                    .then(
                        if (optionsHeight != null) {
                            Modifier.height(optionsHeight)
                        } else {
                            Modifier.weight(weight = 1f, fill = false)
                        }
                    )
            ) {
                SingleSelectOptions(
                    options = options,
                    selectedIndex = tempSelectedIndex,
                    onSelected = { tempSelectedIndex = it }
                )
            }

            Spacer(modifier = Modifier.height(24.dp))

            Button(
                onClick = { if (canConfirm) onSelect(tempSelectedIndex) },
                enabled = canConfirm,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp)
                    .liquidGlassButtonPanel(shape = RoundedCornerShape(25.dp)),
                colors = liquidGlassButtonColors(
                    defaultContainerColor = MaterialTheme.colorScheme.primary,
                    defaultContentColor = MaterialTheme.colorScheme.onPrimary
                ),
                shape = RoundedCornerShape(25.dp)
            ) {
                Text(
                    text = stringResource(R.string.common_ok),
                    fontWeight = FontWeight.Bold,
                    color = liquidGlassButtonContentColor(MaterialTheme.colorScheme.onPrimary)
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            TextButton(
                onClick = onDismiss,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp)
                    .liquidGlassTextButtonPanel(shape = RoundedCornerShape(25.dp)),
                colors = liquidGlassTextButtonColors(
                    contentColor = liquidGlassTextButtonContentColor(
                        defaultColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        liquidColor = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                )
            ) {
                Text(stringResource(R.string.common_cancel))
            }
        }
    }
}

/**
 * 应用主题双排选择：两列网格，渐变色块+名称+选中态。
 * 语义与 SingleSelectDialog 一致：点选只暂存，确定才生效，取消放弃。
 * 弹窗表面走统一磨砂半透 dialogPanel。
 */
@Composable
fun GradientThemeSelectDialog(
    title: String,
    selectedTheme: AppGradientTheme,
    onSelect: (AppGradientTheme) -> Unit,
    onDismiss: () -> Unit
) {
    var tempSelected by remember(selectedTheme) { mutableStateOf(selectedTheme) }
    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    Dialog(onDismissRequest = onDismiss) {
        LiquidGlassDialogEffect()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .dialogPanel()
                .padding(24.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(16.dp))
            LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(420.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                itemsIndexed(AppGradientTheme.entries) { _, theme ->
                    val isSelected = theme == tempSelected
                    val shape = RoundedCornerShape(14.dp)
                    Row(
                        modifier = Modifier
                            .clip(shape)
                            .border(
                                width = if (isSelected) 2.dp else 1.dp,
                                color = if (isSelected) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    popupSurfaceBorderColor()
                                },
                                shape = shape
                            )
                            .clickable { tempSelected = theme }
                            .padding(horizontal = 10.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(
                                    Brush.linearGradient(
                                        backgroundGradientColors(theme, isDark)
                                    ),
                                    RoundedCornerShape(10.dp)
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            if (isSelected) {
                                Text(
                                    text = "✓",
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(theme.displayNameRes),
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(24.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .weight(1f)
                        .height(50.dp)
                        .liquidGlassTextButtonPanel(shape = RoundedCornerShape(25.dp)),
                    colors = liquidGlassTextButtonColors(
                        contentColor = liquidGlassTextButtonContentColor(
                            defaultColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            liquidColor = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    )
                ) {
                    Text(stringResource(R.string.common_cancel))
                }
                Button(
                    onClick = { onSelect(tempSelected) },
                    modifier = Modifier
                        .weight(1f)
                        .height(50.dp)
                        .liquidGlassButtonPanel(shape = RoundedCornerShape(25.dp)),
                    colors = liquidGlassButtonColors(
                        defaultContainerColor = MaterialTheme.colorScheme.primary,
                        defaultContentColor = MaterialTheme.colorScheme.onPrimary
                    ),
                    shape = RoundedCornerShape(25.dp)
                ) {
                    Text(
                        text = stringResource(R.string.common_ok),
                        fontWeight = FontWeight.Bold,
                        color = liquidGlassButtonContentColor(MaterialTheme.colorScheme.onPrimary)
                    )
                }
            }
        }
    }
}
