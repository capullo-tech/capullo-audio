package tech.capullo.audio.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp

// The three values below are layout choices that came with the drawer from CapulloTube
// (2026-11). Nothing was measured; they are what looked right on the phones at hand.

/**
 * The drawer never covers more than this part of the window below the status bar, so the top of
 * the player stays in view above it and a tap there closes the drawer.
 */
private const val MAX_HEIGHT_FRACTION = 0.85f

/** The height Material3's drag handle takes with its padding; it comes off the content's room. */
private val HANDLE_SPACE = 48.dp

/** The gap between the drawer and each side of the window. */
private val SIDE_MARGIN = 8.dp

/**
 * The bottom drawer of a player screen: the lyrics, a queue. A modal bottom sheet that is a
 * little narrower than the window and never reaches its top.
 *
 * [twoSteps] lets the drawer rest half open before it is fully open. Without [showHandle] there
 * is no drag handle; the drawer is still closed by a swipe down or a tap outside it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerDrawer(
    onDismiss: () -> Unit,
    showHandle: Boolean = true,
    twoSteps: Boolean = true,
    content: @Composable BoxScope.() -> Unit,
) {
    val windowHeight = with(LocalDensity.current) {
        LocalWindowInfo.current.containerSize.height.toDp()
    }
    val statusBar = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val maxSheetHeight = (windowHeight - statusBar) * MAX_HEIGHT_FRACTION
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = !twoSteps),
        modifier = Modifier.padding(horizontal = SIDE_MARGIN),
        dragHandle = if (showHandle) ({ BottomSheetDefaults.DragHandle() }) else null,
    ) {
        val handleSpace = if (showHandle) HANDLE_SPACE else 0.dp
        val maxContentHeight = maxSheetHeight - handleSpace

        Box(
            Modifier.fillMaxWidth().heightIn(max = maxContentHeight).navigationBarsPadding(),
            content = content,
        )
    }
}
