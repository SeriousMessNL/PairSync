package dev.pairsync.plugin

import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorCustomElementRenderer
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.util.ui.JBUI
import dev.pairsync.core.model.Participant
import dev.pairsync.core.model.ParticipantId
import dev.pairsync.plugin.settings.Preferences
import dev.pairsync.plugin.settings.colorFromHex
import java.awt.Color
import java.awt.Graphics2D
import java.awt.geom.Rectangle2D
import kotlin.math.pow

internal data class ResolvedCaret(val offset: Int, val selection: IntRange?)

internal data class ParticipantEditorPresence(val participant: Participant, val carets: List<ResolvedCaret>)

internal fun participantColor(
    participant: Participant, background: Color, settings: Preferences = Preferences(), own: Boolean = false,
): Color {
    val slot = participant.colorSlot ?: Math.floorMod(participant.id.hashCode(), 128)
    val hue = (slot * 0.38196601125 % 1.0).toFloat()
    val palette = listOf(settings.accent, settings.second, settings.third).map { contrasting(colorFromHex(it), background) }
    val preferred = palette.getOrNull(slot)?.takeIf { candidate ->
        palette.take(slot).none { previous ->
            (candidate.red - previous.red).let { it * it } +
                (candidate.green - previous.green).let { it * it } +
                (candidate.blue - previous.blue).let { it * it } < 1_600
        }
    }
    val color = if (own && settings.personalColor.isNotEmpty()) colorFromHex(settings.personalColor)
        else preferred ?: Color.getHSBColor(hue, 0.75f, 0.87f)
    return contrasting(color, background)
}

internal fun contrasting(color: Color, background: Color, minimum: Double = 3.0): Color {
    if (contrast(color, background) >= minimum) return color
    val towards = readableText(background)
    for (step in 1..20) {
        fun blend(from: Int, to: Int) = from + (to - from) * step / 20
        val result = Color(blend(color.red, towards.red), blend(color.green, towards.green),
            blend(color.blue, towards.blue))
        if (contrast(result, background) >= minimum) return result
    }
    return towards
}

internal fun readableText(background: Color): Color =
    if (contrast(Color.WHITE, background) > contrast(Color.BLACK, background)) Color.WHITE else Color.BLACK

private fun contrast(first: Color, second: Color): Double {
    fun luminance(color: Color): Double {
        fun linear(channel: Int): Double {
            val value = channel / 255.0
            return if (value <= 0.04045) value / 12.92 else ((value + 0.055) / 1.055).pow(2.4)
        }
        return linear(color.red) * 0.2126 + linear(color.green) * 0.7152 + linear(color.blue) * 0.0722
    }
    val a = luminance(first) + 0.05
    val b = luminance(second) + 0.05
    return maxOf(a, b) / minOf(a, b)
}

internal fun presenceName(participant: Participant): String =
    participant.displayName.filterNot(Char::isISOControl).take(80).ifBlank { "Participant" }

/** Owns only the markers created by PairSync, one independent set per editor split. */
internal class RemotePresenceMarkup {
    private data class Markers(
        val presence: ParticipantEditorPresence,
        val color: Color,
        val thickness: Int,
        val labels: Boolean,
        val carets: List<Inlay<*>>,
    ) {
        fun remove(editor: Editor) {
            if (editor.isDisposed) return
            carets.forEach { if (it.isValid) it.dispose() }
        }
    }

    private data class Selection(val offsets: IntRange, val color: Color)
    private data class SelectionMarkers(
        val inputs: List<Selection>, val opacity: Int, val spans: List<Pair<IntRange, RangeHighlighter>>,
    ) {
        fun remove(editor: Editor) {
            if (editor.isDisposed) return
            spans.forEach { (_, marker) -> if (marker.isValid) editor.markupModel.removeHighlighter(marker) }
        }
    }

    private class EditorMarkers {
        val carets = mutableMapOf<ParticipantId, Markers>()
        var selections: SelectionMarkers? = null
    }

    private val editors = mutableMapOf<Editor, EditorMarkers>()

    fun render(desired: Map<Editor, List<ParticipantEditorPresence>>, settings: Preferences = Preferences()) {
        if (!settings.showPresence) {
            clear()
            return
        }
        (editors.keys - desired.keys).forEach(::release)
        for ((editor, participants) in desired) {
            if (editor.isDisposed) continue
            val markers = editors.getOrPut(editor, ::EditorMarkers)
            val existing = markers.carets
            val ids = if (settings.showCursors) participants.mapTo(mutableSetOf()) { it.participant.id } else emptySet()
            for (id in existing.keys - ids) existing.remove(id)?.remove(editor)
            val selections = mutableListOf<Selection>()
            for (presence in participants) {
                val id = presence.participant.id
                val color = participantColor(presence.participant, editor.colorsScheme.defaultBackground, settings)
                if (settings.showSelections) {
                    presence.carets.mapNotNull { it.selection }.forEach { selections.add(Selection(it, color)) }
                }
                if (!settings.showCursors) continue
                val old = existing[id]
                if (old?.presence?.participant == presence.participant && old.color == color &&
                    old.thickness == settings.cursorThickness && old.labels == settings.showLabels &&
                    old.carets.all { it.isValid } && old.carets.map { it.offset } == presence.carets.map { it.offset }
                ) continue
                old?.remove(editor)
                existing[id] = install(editor, presence, color, settings)
            }
            val previous = markers.selections
            if (previous?.inputs != selections || previous.opacity != settings.selectionOpacity ||
                previous.spans.any { (range, marker) ->
                    !marker.isValid || range != (marker.startOffset until marker.endOffset)
                }) {
                previous?.remove(editor)
                markers.selections = installSelections(editor, selections, settings.selectionOpacity)
            }
        }
    }

    fun release(editor: Editor) {
        val markers = editors.remove(editor) ?: return
        markers.carets.values.forEach { it.remove(editor) }
        markers.selections?.remove(editor)
    }

    fun clear() {
        editors.keys.toList().forEach(::release)
    }

    private fun installSelections(editor: Editor, selections: List<Selection>, opacity: Int): SelectionMarkers {
        val boundaries = selections.flatMap { listOf(it.offsets.first, it.offsets.last + 1) }.distinct().sorted()
        // The editor chooses a single background per span. Blend overlaps ourselves.
        val spans = boundaries.zipWithNext().mapNotNull { (start, end) ->
            val colors = selections.filter { start in it.offsets }.map(Selection::color).distinct()
            if (colors.isEmpty()) return@mapNotNull null
            val tint = Color(colors.sumOf(Color::getRed) / colors.size,
                colors.sumOf(Color::getGreen) / colors.size,
                colors.sumOf(Color::getBlue) / colors.size,
                minOf(200, (opacity * 255 + 50) / 100 + 16 * (colors.size - 1)))
            val attrs = TextAttributes().apply { backgroundColor = tint }
            val marker = editor.markupModel.addRangeHighlighter(start, end, HighlighterLayer.SELECTION - 1,
                attrs, HighlighterTargetArea.EXACT_RANGE)
            (start until end) to marker
        }
        return SelectionMarkers(selections, opacity, spans)
    }

    private fun install(editor: Editor, presence: ParticipantEditorPresence, color: Color, settings: Preferences): Markers {
        val carets = presence.carets.mapIndexedNotNull { index, caret ->
            val label = if (index == 0 && settings.showLabels) presenceName(presence.participant) else ""
            editor.inlayModel.addInlineElement(caret.offset, false, RemoteCaretRenderer(color, label, settings.cursorThickness))
        }
        return Markers(presence, color, settings.cursorThickness, settings.showLabels, carets)
    }
}

internal class RemoteCaretRenderer(private val color: Color, private val label: String, private val thickness: Int) : EditorCustomElementRenderer {
    override fun calcWidthInPixels(inlay: Inlay<*>): Int {
        if (label.isEmpty()) return JBUI.scale(thickness + 1)
        val editor = inlay.editor
        val font = editor.colorsScheme.getFont(EditorFontType.PLAIN)
        return editor.contentComponent.getFontMetrics(font).stringWidth(label) + JBUI.scale(thickness + 8)
    }

    override fun paint(inlay: Inlay<*>, g: Graphics2D, targetRegion: Rectangle2D, textAttributes: TextAttributes) {
        val x = targetRegion.x.toInt()
        val y = targetRegion.y.toInt()
        val width = targetRegion.width.toInt()
        val height = targetRegion.height.toInt()
        val graphics = g.create() as Graphics2D
        try {
            graphics.color = color
            val stem = JBUI.scale(thickness)
            graphics.fillRect(x, y, stem, height)
            if (label.isEmpty()) return
            graphics.fillRoundRect(x + stem, y, width - stem - 1, height, JBUI.scale(5), JBUI.scale(5))
            graphics.color = readableText(color)
            graphics.font = inlay.editor.colorsScheme.getFont(EditorFontType.PLAIN)
            graphics.drawString(label, x + stem + JBUI.scale(3), y + (height - graphics.fontMetrics.height) / 2 +
                graphics.fontMetrics.ascent)
        } finally {
            graphics.dispose()
        }
    }
}
