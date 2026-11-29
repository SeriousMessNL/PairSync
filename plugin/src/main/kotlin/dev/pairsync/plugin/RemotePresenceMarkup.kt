package dev.pairsync.plugin

import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorCustomElementRenderer
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.ui.ColorUtil
import dev.pairsync.core.model.Participant
import dev.pairsync.core.model.ParticipantId
import java.awt.Color
import java.awt.Graphics2D
import java.awt.geom.Rectangle2D

internal data class ResolvedCaret(val offset: Int, val selection: IntRange?)

internal data class ParticipantEditorPresence(val participant: Participant, val carets: List<ResolvedCaret>)

internal fun participantColor(participant: Participant, background: Color): Color {
    val slot = participant.colorSlot ?: Math.floorMod(participant.id.hashCode(), 128)
    // Consecutive slots spread around the hue wheel. The lightness adapts to each editor.
    val hue = (slot * 0.38196601125 % 1.0).toFloat()
    return if (ColorUtil.isDark(background)) Color.getHSBColor(hue, 0.52f, 1f)
    else Color.getHSBColor(hue, 0.86f, 0.58f)
}

internal fun presenceName(participant: Participant): String =
    participant.displayName.filterNot(Char::isISOControl).take(80).ifBlank { "Participant" }

/** Owns only the markers created by PairSync, one independent set per editor split. */
internal class RemotePresenceMarkup {
    private data class Markers(
        val presence: ParticipantEditorPresence,
        val color: Color,
        val carets: List<Inlay<*>>,
    ) {
        fun remove(editor: Editor) {
            if (editor.isDisposed) return
            carets.forEach { if (it.isValid) it.dispose() }
        }
    }

    private data class Selection(val offsets: IntRange, val color: Color)
    private data class SelectionMarkers(val inputs: List<Selection>, val spans: List<Pair<IntRange, RangeHighlighter>>) {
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

    fun render(desired: Map<Editor, List<ParticipantEditorPresence>>) {
        (editors.keys - desired.keys).forEach(::release)
        for ((editor, participants) in desired) {
            if (editor.isDisposed) continue
            val markers = editors.getOrPut(editor, ::EditorMarkers)
            val existing = markers.carets
            val ids = participants.mapTo(mutableSetOf()) { it.participant.id }
            for (id in existing.keys - ids) existing.remove(id)?.remove(editor)
            val selections = mutableListOf<Selection>()
            for (presence in participants) {
                val id = presence.participant.id
                val color = participantColor(presence.participant, editor.colorsScheme.defaultBackground)
                presence.carets.mapNotNull { it.selection }.forEach { selections.add(Selection(it, color)) }
                val old = existing[id]
                if (old?.presence?.participant == presence.participant && old.color == color &&
                    old.carets.all { it.isValid } && old.carets.map { it.offset } == presence.carets.map { it.offset }
                ) continue
                old?.remove(editor)
                existing[id] = install(editor, presence, color)
            }
            val previous = markers.selections
            if (previous?.inputs != selections || previous.spans.any { (range, marker) ->
                    !marker.isValid || range != (marker.startOffset until marker.endOffset)
                }) {
                previous?.remove(editor)
                markers.selections = installSelections(editor, selections)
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

    private fun installSelections(editor: Editor, selections: List<Selection>): SelectionMarkers {
        val boundaries = selections.flatMap { listOf(it.offsets.first, it.offsets.last + 1) }.distinct().sorted()
        // The editor chooses a single background per span. Blend overlaps ourselves.
        val spans = boundaries.zipWithNext().mapNotNull { (start, end) ->
            val colors = selections.filter { start in it.offsets }.map(Selection::color).distinct()
            if (colors.isEmpty()) return@mapNotNull null
            val tint = Color(colors.sumOf(Color::getRed) / colors.size,
                colors.sumOf(Color::getGreen) / colors.size,
                colors.sumOf(Color::getBlue) / colors.size,
                minOf(110, 62 + 16 * (colors.size - 1)))
            val attrs = TextAttributes().apply { backgroundColor = tint }
            val marker = editor.markupModel.addRangeHighlighter(start, end, HighlighterLayer.SELECTION - 1,
                attrs, HighlighterTargetArea.EXACT_RANGE)
            (start until end) to marker
        }
        return SelectionMarkers(selections, spans)
    }

    private fun install(editor: Editor, presence: ParticipantEditorPresence, color: Color): Markers {
        val carets = presence.carets.mapIndexedNotNull { index, caret ->
            val label = if (index == 0) presenceName(presence.participant) else ""
            editor.inlayModel.addInlineElement(caret.offset, false, RemoteCaretRenderer(color, label))
        }
        return Markers(presence, color, carets)
    }
}

internal class RemoteCaretRenderer(private val color: Color, private val label: String) : EditorCustomElementRenderer {
    override fun calcWidthInPixels(inlay: Inlay<*>): Int {
        if (label.isEmpty()) return 3
        val editor = inlay.editor
        val font = editor.colorsScheme.getFont(EditorFontType.PLAIN)
        return editor.contentComponent.getFontMetrics(font).stringWidth(label) + 10
    }

    override fun paint(inlay: Inlay<*>, g: Graphics2D, targetRegion: Rectangle2D, textAttributes: TextAttributes) {
        val x = targetRegion.x.toInt()
        val y = targetRegion.y.toInt()
        val width = targetRegion.width.toInt()
        val height = targetRegion.height.toInt()
        val graphics = g.create() as Graphics2D
        try {
            graphics.color = color
            graphics.fillRect(x, y, 2, height)
            if (label.isEmpty()) return
            graphics.fillRoundRect(x + 2, y, width - 3, height, 5, 5)
            graphics.color = if (ColorUtil.isDark(color)) Color.WHITE else Color.BLACK
            graphics.font = inlay.editor.colorsScheme.getFont(EditorFontType.PLAIN)
            graphics.drawString(label, x + 5, y + (height - graphics.fontMetrics.height) / 2 +
                graphics.fontMetrics.ascent)
        } finally {
            graphics.dispose()
        }
    }
}
