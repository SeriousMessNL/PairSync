package dev.pairsync.plugin.ui
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.content.ContentFactory
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.BoxLayout
import javax.swing.JButton

class PairSyncToolWindowFactory : ToolWindowFactory {


    override fun createToolWindowContent(
        project: Project,
        toolWindow: ToolWindow

    ) {
        val panel = JPanel()
        panel.layout = BoxLayout(panel, BoxLayout.Y_AXIS)
        val statusLabel = JLabel("Status: Disconnected")
        panel.add(statusLabel)
        val participantsLabel = JLabel("Participants: (0)")
        val emptySessionsLabel = JLabel("No active session")
        val createSessionButton = JButton("Create session")
        panel.add(createSessionButton)
        createSessionButton.addActionListener {
            Messages.showInfoMessage(project, "Session creation is not implemented yet.", "PairSync")
        }
        val joinSessionButton = JButton("Join session")
        panel.add(joinSessionButton)
        panel.add(participantsLabel)
        joinSessionButton.addActionListener {
            Messages.showInfoMessage(project, "Session joining is not implemented yet.", "PairSync")
        }
        panel.add(emptySessionsLabel)
        val contentFactory = ContentFactory.getInstance()
        val content = contentFactory.createContent(panel, "", false)
        toolWindow.contentManager.addContent(content)

    }

}

