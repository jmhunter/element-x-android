/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

@file:OptIn(DelicateCoilApi::class)

package io.element.android.appnav.bubble

import android.os.Parcelable
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import com.bumble.appyx.core.lifecycle.subscribe
import com.bumble.appyx.core.modality.BuildContext
import com.bumble.appyx.core.node.Node
import com.bumble.appyx.core.node.node
import com.bumble.appyx.core.plugin.Plugin
import com.bumble.appyx.navmodel.backstack.BackStack
import com.bumble.appyx.navmodel.backstack.active
import com.bumble.appyx.navmodel.backstack.operation.replace
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedInject
import io.element.android.annotations.ContributesNode
import io.element.android.appnav.di.SessionGraphFactory
import io.element.android.appnav.loggedin.SendQueues
import io.element.android.appnav.room.RoomFlowNode
import io.element.android.appnav.room.RoomNavigationTarget
import io.element.android.appnav.room.joined.JoinedRoomLoadedFlowNode
import io.element.android.libraries.architecture.BackstackView
import io.element.android.libraries.architecture.BaseFlowNode
import io.element.android.libraries.architecture.NodeInputs
import io.element.android.libraries.architecture.callback
import io.element.android.libraries.architecture.createNode
import io.element.android.libraries.architecture.inputs
import io.element.android.libraries.architecture.waitForChildAttached
import io.element.android.libraries.di.DependencyInjectionGraphOwner
import io.element.android.libraries.matrix.api.MatrixClient
import io.element.android.libraries.matrix.api.core.EventId
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.ThreadId
import io.element.android.libraries.matrix.api.core.asEventId
import io.element.android.libraries.matrix.api.core.toRoomIdOrAlias
import io.element.android.libraries.matrix.api.permalink.PermalinkBuilder
import io.element.android.libraries.matrix.api.permalink.PermalinkData
import io.element.android.libraries.matrixmedia.api.ImageLoaderHolder
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.parcelize.Parcelize
import timber.log.Timber
import java.util.Optional

private const val BUBBLE_COLLAPSE_TIMEOUT_MILLIS = 1_000L

/**
 * Displays a single room of a session in a notification bubble. Navigating to anything else than this room opens the main screen
 * of the application.
 */
@ContributesNode(AppScope::class)
@AssistedInject
class BubbleSessionFlowNode(
    @Assisted buildContext: BuildContext,
    @Assisted plugins: List<Plugin>,
    sessionGraphFactory: SessionGraphFactory,
    private val imageLoaderHolder: ImageLoaderHolder,
    private val permalinkBuilder: PermalinkBuilder,
) : BaseFlowNode<BubbleSessionFlowNode.NavTarget>(
    backstack = BackStack(
        initialElement = NavTarget.Room(focusedEventId = null),
        savedStateMap = buildContext.savedStateMap,
    ),
    buildContext = buildContext,
    plugins = plugins,
), DependencyInjectionGraphOwner {
    sealed interface NavTarget : Parcelable {
        /**
         * The room displayed in the bubble, optionally focused on an event.
         */
        @Parcelize
        data class Room(val focusedEventId: EventId?) : NavTarget

        /**
         * Nothing is displayed, while the bubble is being collapsed, see [collapseBubble].
         */
        @Parcelize
        data object Collapsed : NavTarget
    }

    data class Inputs(
        val matrixClient: MatrixClient,
        val roomId: RoomId,
    ) : NodeInputs

    private val inputs: Inputs = inputs()
    private val callback: BubbleFlowNode.Callback = callback()
    private val sessionId = inputs.matrixClient.sessionId
    override val graph = sessionGraphFactory.create(inputs.matrixClient)

    override fun onBuilt() {
        super.onBuilt()
        // The send queue of a room is disabled when sending fails, and the main screen re-enables it when the sync is running again.
        // The main screen may not be displayed while the bubble is, so do the same here, or messages sent from the bubble can stay
        // in the send queue.
        SendQueues(inputs.matrixClient, inputs.matrixClient.syncService).launchIn(lifecycleScope)
        lifecycle.subscribe(
            onResume = {
                SingletonImageLoader.setUnsafe(imageLoaderHolder.get(inputs.matrixClient))
                // The bubble is expanded again after being collapsed
                restoreRoomIfCollapsed()
            },
        )
    }

    /**
     * The room screen navigates up when the user goes back from it, and in the bubble nothing can handle it, so collapse the bubble.
     */
    override fun performUpNavigation(): Boolean {
        if (!super.performUpNavigation()) {
            collapseBubble()
        }
        return true
    }

    /**
     * The room screen always handles the back press, to mark the room as read before navigating up, so the system never
     * receives it and does not collapse the bubble. Remove the room screen, then let the system handle the back press.
     * The room is displayed again when the bubble is expanded.
     */
    private fun collapseBubble() {
        if (backstack.active?.key?.navTarget == NavTarget.Collapsed) return
        backstack.replace(NavTarget.Collapsed)
        lifecycleScope.launch {
            // Wait for the room screen, and so its back handlers, to be removed
            backstack.elements.first { elements -> elements.singleOrNull()?.key?.navTarget == NavTarget.Collapsed }
            callback.onBackPressedInRoot()
            // If the system did not collapse the bubble, display the room again rather than an empty bubble
            delay(BUBBLE_COLLAPSE_TIMEOUT_MILLIS)
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                Timber.w("The bubble was not collapsed, displaying the room again")
                restoreRoomIfCollapsed()
            }
        }
    }

    private fun restoreRoomIfCollapsed() {
        if (backstack.active?.key?.navTarget == NavTarget.Collapsed) {
            backstack.replace(NavTarget.Room(focusedEventId = null))
        }
    }

    override fun resolve(navTarget: NavTarget, buildContext: BuildContext): Node {
        if (navTarget !is NavTarget.Room) {
            return node(buildContext) {}
        }
        val joinedRoomCallback = object : JoinedRoomLoadedFlowNode.Callback {
            override fun onDone() {
                callback.onDone()
            }

            override fun navigateToRoom(roomId: RoomId, serverNames: List<String>, clearBackStack: Boolean) {
                callback.openInApp(sessionId, roomId)
            }

            override fun handlePermalinkClick(data: PermalinkData, pushToBackstack: Boolean) {
                if (data is PermalinkData.RoomLink) {
                    onRoomLinkClick(data)
                } else {
                    // Other links are handled by the messages screen, so this is not expected
                    Timber.w("Permalink of type ${data::class.simpleName} not handled in a bubble")
                }
            }

            override fun navigateToGlobalNotificationSettings() {
                callback.openInApp(sessionId, null)
            }

            override fun navigateToDeveloperSettings() {
                callback.openInApp(sessionId, null)
            }
        }
        val roomInputs = RoomFlowNode.Inputs(
            roomIdOrAlias = inputs.roomId.toRoomIdOrAlias(),
            roomDescription = Optional.empty(),
            serverNames = emptyList(),
            trigger = Optional.empty(),
            initialElement = RoomNavigationTarget.Root(eventId = navTarget.focusedEventId),
        )
        return createNode<RoomFlowNode>(buildContext, plugins = listOf(roomInputs, joinedRoomCallback))
    }

    private fun onRoomLinkClick(roomLink: PermalinkData.RoomLink) {
        when (val action = roomLink.toBubbleLinkAction(inputs.roomId)) {
            is BubbleLinkAction.ShowInBubble -> showInBubble(action.eventId, action.threadId)
            is BubbleLinkAction.OpenRoomInApp -> callback.openInApp(sessionId, action.roomId, action.eventId, action.threadId)
            is BubbleLinkAction.OpenAliasInApp -> permalinkBuilder.permalinkForRoomAlias(action.roomAlias)
                .onSuccess(callback::openPermalinkInApp)
                .onFailure { Timber.w(it, "Unable to build a permalink for a room alias") }
        }
    }

    /**
     * Display the room again, focused on the event or thread, as the main screen of the application does.
     */
    private fun showInBubble(eventId: EventId?, threadId: ThreadId?) {
        val navTarget = NavTarget.Room(focusedEventId = threadId?.asEventId() ?: eventId)
        backstack.replace(navTarget)
        if (threadId != null) {
            lifecycleScope.launch {
                waitForChildAttached<RoomFlowNode, NavTarget> { it == navTarget }
                    .attachThread(threadId, eventId)
            }
        }
    }

    @Composable
    override fun View(modifier: Modifier) {
        BackstackView(modifier = modifier)
    }
}
