package dev.pairsync.plugin.settings

import com.intellij.openapi.Disposable
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import dev.pairsync.core.model.ConnectionState
import dev.pairsync.core.model.Participant
import dev.pairsync.core.model.ParticipantId
import dev.pairsync.plugin.ParticipantEditorPresence
import dev.pairsync.plugin.RemotePresenceMarkup
import dev.pairsync.plugin.ResolvedCaret
import dev.pairsync.plugin.contrasting
import dev.pairsync.plugin.participantColor
import dev.pairsync.plugin.ui.*
import java.awt.Dimension

internal class CustomizationPreview(project: Project) : Disposable {
    private val factory = EditorFactory.getInstance()
    private val source = "fn greet(name: &str) {\n    println!(\"Hello, {name}!\");\n}"
    private val editor = factory.createEditor(factory.createDocument(source), project)
    private val markup = RemotePresenceMarkup()
    private val first = Participant(ParticipantId.generate(), "Sam Rivera", ConnectionState.CONNECTED, 0)
    private val second = Participant(ParticipantId.generate(), "Alex Kim", ConnectionState.CONNECTED, 1)
    private val heading = JBLabel("Live preview", PairSyncIcons.logo, JBLabel.LEADING)
    private val people = listOf(plainLabel(), plainLabel())
    val component = section(heading, editor.component, row(*people.toTypedArray())).apply {
        accessibleContext.accessibleName = "PairSync appearance and editor preview"
        preferredSize = Dimension(JBUI.scale(430), JBUI.scale(190))
    }

    init {
        editor.settings.isLineNumbersShown = true
        editor.settings.isFoldingOutlineShown = false
        editor.settings.isLineMarkerAreaShown = false
        editor.settings.isVirtualSpace = false
        editor.document.setReadOnly(true)
    }

    fun render(settings: Preferences) {
        val gap = densityGap(settings.density)
        component.border = JBUI.Borders.empty(gap)
        heading.foreground = contrasting(colorFromHex(settings.accent), heading.background, 4.5)
        for ((member, label) in listOf(first, second).zip(people)) {
            label.text = member.displayName
            val color = participantColor(member, label.background, settings, own = member == first)
            label.icon = if (settings.avatars) AvatarIcon(initials(member.displayName), color) else null
            if (!settings.avatars) label.foreground = contrasting(color, label.background, 4.5)
            else label.foreground = com.intellij.util.ui.UIUtil.getLabelForeground()
        }
        markup.render(mapOf(editor to listOf(
            ParticipantEditorPresence(first, listOf(ResolvedCaret(12, 3 until 19))),
            ParticipantEditorPresence(second, listOf(ResolvedCaret(source.indexOf("Hello"), 28 until 43))),
        )), settings)
        component.revalidate()
        component.repaint()
    }

    override fun dispose() {
        markup.clear()
        if (!editor.isDisposed) factory.releaseEditor(editor)
    }
}

