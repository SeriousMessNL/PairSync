package dev.pairsync.plugin.ui

import com.intellij.openapi.util.IconLoader
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import dev.pairsync.plugin.settings.Density
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Font
import java.awt.Graphics
import javax.swing.*
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.text.JTextComponent

internal object PairSyncIcons {
    val logo = IconLoader.getIcon("/icons/branch.svg", PairSyncIcons::class.java)
}

internal fun column(vararg children: Component) = JPanel().apply {
    layout = BoxLayout(this, BoxLayout.Y_AXIS)
    for (child in children) {
        if (child is JComponent) child.alignmentX = Component.LEFT_ALIGNMENT
        add(child)
    }
}

internal fun row(vararg children: Component) = JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEADING, JBUI.scale(4), 0)).apply {
    children.forEach(::add)
}

internal fun actionButton(title: String, action: () -> Unit) = JButton(title).apply { addActionListener { action() } }

internal fun fieldLabel(title: String, control: JComponent) = JBLabel(title).apply { labelFor = control }

internal fun plainLabel(text: String = "") = JBLabel(text).apply { putClientProperty("html.disable", true) }

internal fun labeledText(component: JTextComponent, title: String) {
    component.accessibleContext.accessibleName = title
}

internal fun JTextComponent.onTextChanged(listener: () -> Unit) {
    document.addDocumentListener(object : DocumentListener {
        override fun insertUpdate(e: DocumentEvent) = listener()
        override fun removeUpdate(e: DocumentEvent) = listener()
        override fun changedUpdate(e: DocumentEvent) = listener()
    })
}

internal fun verticalGap(size: Int) = Box.createVerticalStrut(JBUI.scale(size))

internal fun densityGap(density: Density) = if (density == Density.Compact) 6 else 12

internal fun initials(name: String) = name.trim().split(Regex("\\s+")).filter(String::isNotEmpty)
    .take(2).joinToString("") { it.take(1).uppercase() }.ifBlank { "?" }

internal class AvatarIcon(private val letters: String, private val color: Color, private val size: Int = 26) : Icon {
    override fun getIconWidth() = JBUI.scale(size)
    override fun getIconHeight() = iconWidth

    override fun paintIcon(component: Component, graphics: Graphics, x: Int, y: Int) {
        val g = graphics.create() as java.awt.Graphics2D
        try {
            g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
            g.color = color
            g.fillOval(x, y, iconWidth, iconHeight)
            g.color = dev.pairsync.plugin.readableText(color)
            g.font = component.font.deriveFont(Font.BOLD, component.font.size2D * 0.78f)
            val metrics = g.fontMetrics
            g.drawString(letters, x + (iconWidth - metrics.stringWidth(letters)) / 2,
                y + (iconHeight - metrics.height) / 2 + metrics.ascent)
        } finally {
            g.dispose()
        }
    }
}

internal fun section(top: Component, center: Component, bottom: Component? = null) =
    JPanel(BorderLayout(JBUI.scale(6), JBUI.scale(6))).apply {
        add(top, BorderLayout.NORTH)
        add(center, BorderLayout.CENTER)
        if (bottom != null) add(bottom, BorderLayout.SOUTH)
    }

