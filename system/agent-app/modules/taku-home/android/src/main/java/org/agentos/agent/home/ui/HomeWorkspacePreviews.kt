package org.agentos.agent.home.ui

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Transition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.AbsoluteRoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.agentos.agent.home.R
import org.agentos.agent.home.design.IconButtonStyle
import org.agentos.agent.home.design.TakuElevation
import org.agentos.agent.home.design.TakuIcon
import org.agentos.agent.home.design.TakuIconButton
import org.agentos.agent.home.design.TakuIcons
import org.agentos.agent.home.design.TakuMotion
import org.agentos.agent.home.design.TakuRadius
import org.agentos.agent.home.design.TakuSize
import org.agentos.agent.home.design.TakuSpacing
import org.agentos.agent.home.design.TakuTheme

private val PreviewWidth = 104.dp
private val PreviewHeight = 176.dp
private val BookmarkTapWidth = 48.dp
private val SidebarAnchor = BiasAbsoluteAlignment(horizontalBias = 1f, verticalBias = 0.62f)
private val PreviewActionsHeight = 48.dp

@Composable
internal fun BoxScope.HomeWorkspacePreviews(
  controller: HomeController,
  visibility: Transition<Boolean>,
  onExpandedChange: (Boolean) -> Unit,
) {
  val screens = controller.workspaceScreens
  val expanded = visibility.targetState
  val showing = expanded || visibility.currentState || visibility.isRunning
  if (screens.isEmpty() && !showing) return

  var opening by remember { mutableIntStateOf(0) }
  val close = { onExpandedChange(false) }
  BackHandler(enabled = showing, onBack = close)

  if (showing) {
    Box(Modifier.matchParentSize().clickable(
      interactionSource = null,
      indication = null,
      onClickLabel = stringResource(R.string.home_workspace_hide_previews),
      onClick = close,
    ))
  }

  val actionHeightPx = with(LocalDensity.current) { PreviewActionsHeight.roundToPx() }
  val sidebarAlignment = remember(actionHeightPx) {
    Alignment { size, space, direction ->
      val previewSize = IntSize(size.width, (size.height - actionHeightPx).coerceAtLeast(0))
      val anchor = SidebarAnchor.align(previewSize, space, direction)
      IntOffset(anchor.x, anchor.y.coerceAtMost(space.height - size.height))
    }
  }
  Box(
    modifier = Modifier.align(sidebarAlignment).height(PreviewHeight + PreviewActionsHeight),
    contentAlignment = AbsoluteAlignment.TopRight,
  ) {
    val gap = TakuSpacing.xs
    val margin = TakuSpacing.sm
    val edge = TransformOrigin(pivotFractionX = 1f, pivotFractionY = 0.5f)
    visibility.AnimatedVisibility(
      visible = { it },
      modifier = Modifier.absolutePadding(right = BookmarkTapWidth).clipToBounds(),
      enter = slideInHorizontally(TakuMotion.settle()) { it / 3 } +
        scaleIn(TakuMotion.settle(), initialScale = 0.55f, transformOrigin = edge) + fadeIn(TakuMotion.scrim()),
      exit = slideOutHorizontally(TakuMotion.settle()) { it / 3 } +
        scaleOut(TakuMotion.settle(), targetScale = 0.55f, transformOrigin = edge) + fadeOut(TakuMotion.scrim()),
    ) {
      var lastPreviewScreens by remember { mutableStateOf(screens) }
      if (screens.isNotEmpty()) SideEffect { lastPreviewScreens = screens }
      val listState = remember(opening) { LazyListState() }
      val frames = remember(opening) { mutableStateMapOf<String, Bitmap?>() }
      if (expanded) {
        LaunchedEffect(listState) {
          snapshotFlow {
            val layout = listState.layoutInfo
            val visibleIdentities = layout.visibleItemsInfo
              .filter { item ->
                maxOf(item.offset, layout.viewportStartOffset) <
                  minOf(item.offset + item.size, layout.viewportEndOffset)
              }
              .mapTo(mutableSetOf()) { it.key }
            controller.workspaceScreens.filter { it.allocationId in visibleIdentities }
          }.collect { visibleScreens ->
            for (screen in visibleScreens) {
              val identity = screen.allocationId
              if (!visibility.targetState || identity in frames) continue
              // Reserve the attempt before reading, including frames that stay unavailable.
              frames[identity] = null
              launch {
                val frame = controller.readWorkspacePreview(screen.previewUri)
                val stillListed = controller.workspaceScreens.any { it.allocationId == identity }
                if (visibility.targetState && stillListed) frames[identity] = frame
              }
            }
          }
        }
      }

      LazyRow(
        state = listState,
        horizontalArrangement = Arrangement.spacedBy(gap),
        userScrollEnabled = expanded,
        overscrollEffect = null,
        // Keep taps between cards inside the preview strip.
        modifier = Modifier.absolutePadding(right = margin).pointerInput(Unit) { detectTapGestures {} },
      ) {
        items(screens.ifEmpty { lastPreviewScreens }, key = { it.allocationId }) { screen ->
          val closing = controller.isClosingWorkspace(screen)
          val enabled = expanded && !screen.stopping && !closing
          val label = screen.appLabel?.let { stringResource(R.string.home_workspace_close_named_screen, it, screen.displayId) }
            ?: stringResource(R.string.home_workspace_close_screen, screen.displayId)
          Column(horizontalAlignment = Alignment.CenterHorizontally) {
            WorkspacePreviewCard(
              label = if (closing) R.string.home_workspace_closing else screen.statusLabel,
              frame = frames[screen.allocationId],
              enabled = enabled,
              onOpen = {
                close()
                controller.openWorkspace(screen)
              },
            )
            Box(Modifier.height(PreviewActionsHeight), contentAlignment = Alignment.Center) {
              TakuIconButton(
                TakuIcons.Close,
                label,
                onClick = { controller.releaseWorkspace(screen) },
                modifier = Modifier.alpha(if (enabled) 1f else 0.45f),
                style = IconButtonStyle.Inverse,
                iconSize = 16.dp,
                enabled = enabled,
              )
            }
          }
        }
      }
    }

    if (screens.isNotEmpty()) {
      Box(Modifier.height(PreviewHeight), contentAlignment = AbsoluteAlignment.CenterRight) {
        WorkspaceBookmark(screens.size, expanded) {
          if (expanded) {
            close()
          } else {
            opening++
            onExpandedChange(true)
          }
        }
      }
    }
  }
}

@Composable
private fun WorkspaceBookmark(count: Int, expanded: Boolean, onToggle: () -> Unit) {
  val colors = TakuTheme.colors
  Box(
    modifier = Modifier.size(width = BookmarkTapWidth, height = 88.dp).clickable(
      interactionSource = null,
      indication = null,
      role = Role.Button,
      onClickLabel = stringResource(
        if (expanded) R.string.home_workspace_hide_previews else R.string.home_workspace_show_previews,
      ),
      onClick = onToggle,
    ),
    contentAlignment = AbsoluteAlignment.CenterRight,
  ) {
    Column(
      modifier = Modifier.size(width = 32.dp, height = 88.dp)
        .clip(AbsoluteRoundedCornerShape(topLeft = TakuRadius.lg, bottomLeft = TakuRadius.lg))
        .background(colors.surfaceInverse),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.Center,
    ) {
      TakuIcon(TakuIcons.WorkspaceScreen, TakuSize.iconMd, tint = colors.iconOnInverse)
      BasicText(count.toString(), style = TakuTheme.type.bodySmMedium.copy(color = colors.textOnInverse))
    }
  }
}

private val HomeWorkspaceScreen.statusLabel: Int
  get() = when {
    stopping -> R.string.home_workspace_switching
    controlOwner == "user" -> R.string.home_workspace_user_control
    controlOwner == "paused" -> R.string.home_workspace_paused
    status == "running" -> R.string.home_workspace_running
    status == "ready" || status == "idle" -> R.string.home_workspace_ready
    status == "waiting_for_app" || status == "waiting_for_user" -> R.string.home_workspace_waiting
    else -> R.string.home_workspace_unavailable
  }

@Composable
private fun WorkspacePreviewCard(label: Int, frame: Bitmap?, enabled: Boolean, onOpen: () -> Unit) {
  val colors = TakuTheme.colors
  val shape = RoundedCornerShape(TakuRadius.md)
  Box(
    Modifier.size(width = PreviewWidth, height = PreviewHeight)
      .shadow(TakuElevation.badge, shape)
      .background(colors.fillPlaceholder)
      .border(1.dp, colors.strokeHairline, shape)
      .clickable(
        interactionSource = null,
        indication = null,
        enabled = enabled,
        role = Role.Button,
        onClickLabel = stringResource(R.string.home_workspace_open_screen),
        onClick = onOpen,
      ),
  ) {
    if (frame != null) Image(
      bitmap = remember(frame) { frame.asImageBitmap() },
      contentDescription = null,
      modifier = Modifier.fillMaxSize(),
      contentScale = ContentScale.Fit,
    )
    BasicText(
      text = stringResource(label),
      modifier = Modifier.align(AbsoluteAlignment.TopLeft).padding(TakuSpacing.xs)
        .clip(CircleShape).background(colors.surfaceInverse)
        .padding(horizontal = TakuSpacing.sm, vertical = TakuSpacing.xxs),
      style = TakuTheme.type.bodySmMedium.copy(color = colors.textOnInverse),
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
    )
  }
}
