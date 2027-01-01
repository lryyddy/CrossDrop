package com.fastdrop.transfer.ui

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.window.layout.FoldingFeature

/** Keep the original platform dialog on ordinary displays. A spanning dialog uses
 * the larger uninterrupted region, including when the IME changes its insets. */
@Composable
internal fun FoldDialog(
    onDismissRequest: () -> Unit,
    properties: DialogProperties = DialogProperties(usePlatformDefaultWidth = false),
    content: @Composable () -> Unit
) {
    val fold = LocalFold.current
    if (fold == null) {
        Dialog(onDismissRequest, properties, content)
        return
    }
    val close by rememberUpdatedState(onDismissRequest)
    Dialog(onDismissRequest, DialogProperties(
        dismissOnBackPress = properties.dismissOnBackPress,
        dismissOnClickOutside = properties.dismissOnClickOutside,
        usePlatformDefaultWidth = false,
        decorFitsSystemWindows = false
    )) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val vertical = fold.orientation == FoldingFeature.Orientation.VERTICAL
            val bounds = fold.bounds
            val extent = if (vertical) maxWidth else maxHeight
            val first = with(LocalDensity.current) {
                (if (vertical) bounds.left else bounds.top).toDp()
            }.coerceIn(0.dp, extent)
            val second = (extent - with(LocalDensity.current) {
                (if (vertical) bounds.right else bounds.bottom).toDp()
            }).coerceIn(0.dp, extent)
            val size = maxOf(first, second)
            val alignment = if (first >= second) Alignment.TopStart else Alignment.BottomEnd
            if (properties.dismissOnClickOutside) {
                Box(Modifier.matchParentSize().pointerInput(Unit) { detectTapGestures { close() } })
            }
            val area = if (vertical) Modifier.width(size).fillMaxHeight() else Modifier.height(size).fillMaxWidth()
            Box(area.align(alignment).safeDrawingPadding().imePadding(), contentAlignment = Alignment.Center) {
                // Hit test the dialog itself before the transparent dismiss region behind it.
                Box(Modifier.pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } },
                    contentAlignment = Alignment.Center) { content() }
            }
        }
    }
}

@Composable
internal fun FoldAlertDialog(
    onDismissRequest: () -> Unit, confirmButton: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)? = null, title: @Composable () -> Unit,
    text: @Composable () -> Unit
) {
    if (LocalFold.current == null) {
        androidx.compose.material3.AlertDialog(onDismissRequest, confirmButton,
            dismissButton = dismissButton, title = title, text = text)
    } else {
        FoldDialog(onDismissRequest) {
            Surface(Modifier.widthIn(max = 560.dp).fillMaxWidth(.94f),
                shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                Column(Modifier.padding(horizontal = 18.dp, vertical = 12.dp)) {
                    ProvideTextStyle(MaterialTheme.typography.titleMedium, title)
                    Box(Modifier.weight(1f, fill = false).padding(vertical = 8.dp)) {
                        ProvideTextStyle(MaterialTheme.typography.bodyMedium, text)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        dismissButton?.invoke()
                        confirmButton()
                    }
                }
            }
        }
    }
}
