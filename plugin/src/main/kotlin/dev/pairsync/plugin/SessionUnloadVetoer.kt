package dev.pairsync.plugin

import com.intellij.ide.plugins.DynamicPluginVetoer
import com.intellij.ide.plugins.IdeaPluginDescriptor
import com.intellij.openapi.project.ProjectManager

/** Let sessions finish their editor and socket cleanup before the IDE removes the plugin classloader. */
class SessionUnloadVetoer : DynamicPluginVetoer {
    override fun vetoPluginUnload(pluginDescriptor: IdeaPluginDescriptor): String? {
        if (pluginDescriptor.pluginId.idString != "dev.pairsync") return null
        val active = ProjectManager.getInstance().openProjects.any { project ->
            project.getServiceIfCreated(CollaborationService::class.java)?.hasLiveSessionWork() == true
        }
        return if (active) "Leave the PairSync session and wait for it to disconnect before unloading the plugin." else null
    }
}
