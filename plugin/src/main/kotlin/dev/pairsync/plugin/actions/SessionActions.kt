package dev.pairsync.plugin.actions

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.components.service
import com.intellij.openapi.options.ShowSettingsUtil
import dev.pairsync.plugin.CollaborationService
import dev.pairsync.plugin.settings.PairSyncConfigurable

class PairSyncSettingsAction : AnAction() {
    override fun actionPerformed(event: AnActionEvent) {
        event.project?.let { ShowSettingsUtil.getInstance().showSettingsDialog(it, PairSyncConfigurable::class.java) }
    }
}

class CopyInvitationAction : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
    override fun update(event: AnActionEvent) {
        event.presentation.isEnabled = event.project?.service<CollaborationService>()?.state?.value?.host == true
    }
    override fun actionPerformed(event: AnActionEvent) { event.project?.service<CollaborationService>()?.copyInvitation() }
}

class LeaveSessionAction : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
    override fun update(event: AnActionEvent) {
        event.presentation.isEnabled = event.project?.service<CollaborationService>()?.state?.value?.busy == true
    }
    override fun actionPerformed(event: AnActionEvent) { event.project?.service<CollaborationService>()?.leave() }
}

class StopFollowingAction : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.EDT
    override fun update(event: AnActionEvent) {
        event.presentation.isEnabled = event.project?.service<CollaborationService>()?.state?.value?.following != null
    }
    override fun actionPerformed(event: AnActionEvent) {
        event.project?.service<CollaborationService>()?.followParticipant(null)
    }
}

