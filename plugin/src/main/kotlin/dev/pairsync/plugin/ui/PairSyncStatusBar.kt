package dev.pairsync.plugin.ui

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.wm.StatusBar
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.openapi.wm.StatusBarWidgetFactory
import com.intellij.ui.awt.RelativePoint
import com.intellij.util.Consumer
import dev.pairsync.plugin.CollaborationService
import dev.pairsync.plugin.CollaborationView
import java.awt.event.MouseEvent
import kotlinx.coroutines.*

class PairSyncStatusBarFactory : StatusBarWidgetFactory {
    override fun getId() = "PairSync"
    override fun getDisplayName() = "PairSync"
    override fun createWidget(project: Project, scope: CoroutineScope): StatusBarWidget = Widget(project, scope)

    private class Widget(project: Project, private val scope: CoroutineScope) :
        StatusBarWidget, StatusBarWidget.TextPresentation {
        private val service = project.service<CollaborationService>()
        private var job: Job? = null
        private var view = service.state.value

        override fun ID() = "PairSync"
        override fun getPresentation(): StatusBarWidget.WidgetPresentation = this

        override fun install(statusBar: StatusBar) {
            job = scope.launch(Dispatchers.EDT) {
                service.state.collect { next ->
                    if (label(view) != label(next) || view.syncSummary() != next.syncSummary() ||
                        view.latencyMillis != next.latencyMillis) {
                        view = next
                        statusBar.updateWidget(ID())
                    } else view = next
                }
            }
        }

        private fun label(state: CollaborationView): String {
            val session = state.session
            if (session == null) return when {
                state.busy -> "Connecting"
                state.connection.startsWith("Connection lost") -> "Connection lost"
                else -> "Disconnected"
            }
            return when (val summary = state.syncSummary()) {
                "No attached documents", "All attached documents synchronized" ->
                    "${if (state.host) "Hosting" else "Connected"} · ${session.participants.size}"
                else -> summary
            }
        }

        override fun getText() = "PairSync · ${label(view)}"
        override fun getAlignment() = 0.5f
        override fun getTooltipText(): String =
            view.syncSummary() + (view.latencyMillis?.let { " · Relay RTT $it ms" } ?: "")

        override fun getClickConsumer() = Consumer<MouseEvent> { event ->
            val actions = ActionManager.getInstance()
            val group = DefaultActionGroup()
            for (name in listOf("ShowInfo", "Settings", "CopyInvitation", "StopFollowing", "Leave")) {
                actions.getAction("PairSync.$name")?.let(group::add)
            }
            JBPopupFactory.getInstance().createActionGroupPopup("PairSync", group,
                com.intellij.ide.DataManager.getInstance().getDataContext(event.component),
                JBPopupFactory.ActionSelectionAid.SPEEDSEARCH, false)
                .show(RelativePoint(event))
        }

        override fun dispose() {
            job?.cancel()
            job = null
        }
    }
}

