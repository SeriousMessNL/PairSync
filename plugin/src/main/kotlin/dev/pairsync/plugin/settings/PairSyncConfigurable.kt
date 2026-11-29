package dev.pairsync.plugin.settings

import com.intellij.ide.ui.LafManagerListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Disposer
import com.intellij.ui.ColorPanel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import dev.pairsync.plugin.CollaborationService
import dev.pairsync.plugin.ui.*
import dev.pairsync.protocol.ProtocolVersion
import kotlinx.coroutines.*
import java.awt.BorderLayout
import java.nio.file.Files
import javax.swing.*

class PairSyncConfigurable(private val project: Project) : SearchableConfigurable {
    private var settingsForm: SettingsForm? = null

    override fun getId() = "dev.pairsync.settings"
    override fun getDisplayName() = "PairSync"
    override fun createComponent(): JComponent =
        (settingsForm ?: SettingsForm(project).also { settingsForm = it }).component
    override fun isModified() = settingsForm?.modified() == true
    override fun apply() { settingsForm?.apply() }
    override fun reset() { settingsForm?.reset() }
    override fun disposeUIResources() {
        settingsForm?.dispose()
        settingsForm = null
    }
}

private class SettingsForm(private val project: Project) {
    private data class Field(val load: (Preferences) -> Unit, val read: (Preferences) -> Preferences)
    private val settings = PairSyncSettings.get()
    private val projectSettings = project.service<PairSyncProjectSettings>()
    private val lifetime = Disposer.newDisposable("PairSync settings")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    private val tabs = JBTabbedPane()
    private val preview = CustomizationPreview(project)
    private val exclusionsField = JBTextField(24)
    private val focusPreview = plainLabel()
    private val advanced = plainLabel()
    private val pluginVersion = javaClass.getResourceAsStream("/pairsync-version.txt")
        ?.bufferedReader()?.use { it.readText().trim() } ?: "unknown"
    private var loading = false
    private val pages = linkedMapOf<String, Page>()

    private inner class Page {
        val fields = mutableListOf<Field>()
        val rows = mutableListOf<Pair<String, JComponent>>()
        fun check(title: String, get: (Preferences) -> Boolean, set: (Preferences, Boolean) -> Preferences) {
            val input = JCheckBox(title).apply { addActionListener { changed() } }
            rows.add("" to input)
            fields.add(Field({ input.isSelected = get(it) }, { set(it, input.isSelected) }))
        }

        fun number(title: String, min: Int, max: Int, get: (Preferences) -> Int, set: (Preferences, Int) -> Preferences) {
            val input = JSpinner(SpinnerNumberModel(min, min, max, 1)).apply { addChangeListener { changed() } }
            val number = (input.editor as JSpinner.DefaultEditor).textField
            labeledText(number, title)
            number.onTextChanged(::changed)
            rows.add(title to input)
            fields.add(Field({ input.value = get(it); number.text = get(it).toString() }, {
                val value = number.text.toIntOrNull()
                require(value != null && value in min..max) { "$title must be between $min and $max." }
                set(it, value)
            }))
        }

        fun text(title: String, get: (Preferences) -> String, set: (Preferences, String) -> Preferences): JBTextField {
            val input = JBTextField(24).apply { name = title }
            rows.add(title to input)
            input.onTextChanged(::changed)
            fields.add(Field({ input.text = get(it) }, { set(it, input.text.trim()) }))
            return input
        }

        fun color(title: String, get: (Preferences) -> String, set: (Preferences, String) -> Preferences): JBTextField {
            val input = JBTextField(8).apply { name = title }
            labeledText(input, title)
            val picker = ColorPanel().apply {
                accessibleContext?.accessibleName = "Choose $title color"
                toolTipText = "Choose $title color"
                addActionListener { selectedColor?.let { input.text = it.hex() } }
            }
            input.onTextChanged {
                picker.selectedColor = runCatching { colorFromHex(input.text) }.getOrDefault(java.awt.Color.GRAY)
                changed()
            }
            rows.add(title to row(input, picker))
            fields.add(Field({ input.text = get(it) }, { set(it, input.text.trim().uppercase()) }))
            return input
        }
    }

    val component: JComponent

    init {
        Disposer.register(lifetime, preview)
        Disposer.register(lifetime) { scope.cancel() }
        page("Appearance") {
            val preset = JComboBox(arrayOf("Custom", *Palette.entries.map { it.title }.toTypedArray()))
            rows.add("Color preset" to preset)
            val accent = color("Accent", { it.accent }) { p, v -> p.copy(accent = v) }
            val second = color("Participant color 2", { it.second }) { p, v -> p.copy(second = v) }
            val third = color("Participant color 3", { it.third }) { p, v -> p.copy(third = v) }
            preset.addActionListener {
                if (!loading && preset.selectedIndex > 0) {
                    val value = Palette.entries[preset.selectedIndex - 1]
                    accent.text = value.accent
                    second.text = value.second
                    third.text = value.third
                }
            }
            fields.add(Field({ value ->
                preset.selectedIndex = Palette.entries.indexOfFirst {
                    it.accent == value.accent && it.second == value.second && it.third == value.third
                } + 1
            }, { it }))
            val density = JComboBox(Density.entries.toTypedArray()).apply { addActionListener { changed() } }
            rows.add("Layout density" to density)
            fields.add(Field({ density.selectedItem = it.density }, { it.copy(density = density.selectedItem as Density) }))
            check("Show participant avatars", { it.avatars }) { p, v -> p.copy(avatars = v) }
            rows.add("" to plainLabel("Controls follow the IDE theme."))
        }
        page("Profile") {
            text("Display name", { it.displayName }) { p, v -> p.copy(displayName = v) }
            color("My participant color", { it.personalColor }) { p, v -> p.copy(personalColor = v) }
            rows.add("" to plainLabel("An empty color uses the session palette. Your preference is local."))
        }
        page("Editor") {
            check("Show remote editor presence", { it.showPresence }) { p, v -> p.copy(showPresence = v) }
            check("Show remote cursors", { it.showCursors }) { p, v -> p.copy(showCursors = v) }
            number("Cursor thickness (logical px)", 1, 5, { it.cursorThickness }) { p, v -> p.copy(cursorThickness = v) }
            check("Show cursor names", { it.showLabels }) { p, v -> p.copy(showLabels = v) }
            check("Show remote selections", { it.showSelections }) { p, v -> p.copy(showSelections = v) }
            number("Selection opacity (%)", 5, 70, { it.selectionOpacity }) { p, v -> p.copy(selectionOpacity = v) }
        }
        page("Collaboration") {
            check("Follow across shared file switches", { it.followFileSwitches }) { p, v -> p.copy(followFileSwitches = v) }
            check("Center the followed caret in the viewport", { it.centerFollowedCaret }) { p, v -> p.copy(centerFollowedCaret = v) }
            check("Show active files in the participant list", { it.showActiveFile }) { p, v -> p.copy(showActiveFile = v) }
        }
        page("Chat") {
            check("Show chat notifications while the IDE is inactive", { it.chatNotify }) { p, v -> p.copy(chatNotify = v) }
            check("Play a sound while the IDE is inactive", { it.chatSound }) { p, v -> p.copy(chatSound = v) }
            check("Show timestamps", { it.chatTimestamps }) { p, v -> p.copy(chatTimestamps = v) }
            check("Show unread counts", { it.chatUnread }) { p, v -> p.copy(chatUnread = v) }
            check("Send with Enter", { it.enterSends }) { p, v -> p.copy(enterSends = v) }
            number("Messages kept in memory per session", 25, 500, { it.chatHistory }) { p, v -> p.copy(chatHistory = v) }
            rows.add("" to plainLabel("Shift+Enter inserts a line break. Ctrl+Enter sends."))
        }
        page("Connection") {
            text("Relay URL", { it.relayUrl }) { p, v -> p.copy(relayUrl = v) }
            number("Connect timeout (seconds)", 1, 120, { it.connectSeconds }) { p, v -> p.copy(connectSeconds = v) }
            number("Request timeout (seconds)", 1, 120, { it.requestSeconds }) { p, v -> p.copy(requestSeconds = v) }
            number("Heartbeat interval (seconds)", 5, 120, { it.heartbeatSeconds }) { p, v -> p.copy(heartbeatSeconds = v) }
            number("Heartbeat timeout (seconds)", 1, 120, { it.heartbeatTimeoutSeconds }) { p, v -> p.copy(heartbeatTimeoutSeconds = v) }
            rows.add("" to plainLabel("127.0.0.1 connects to this computer. Use wss:// for a remote TLS relay."))
            rows.add("" to plainLabel("Connection changes apply to the next session."))
        }
        page("Privacy") {
            check("Publish my active file, caret, selection, and focus", { it.publishPresence }) { p, v -> p.copy(publishPresence = v) }
            rows.add("Project sharing exclusions" to exclusionsField)
            rows.add("" to plainLabel("Use project-relative files or directories separated by semicolons."))
            rows.add("" to plainLabel("Exclusions apply on the next publish or explicit attachment."))
        }
        page("Advanced") {
            check("Log connection lifecycle metadata", { it.diagnostics }) { p, v -> p.copy(diagnostics = v) }
            rows.add("" to plainLabel("Plugin $pluginVersion · supported protocols 3–${ProtocolVersion.CURRENT}"))
            rows.add("" to advanced)
        }
        component = JPanel(BorderLayout(JBUI.scale(8), JBUI.scale(8))).apply {
            name = "PairSync settings"
            add(tabs, BorderLayout.CENTER)
            add(column(preview.component, focusPreview, row(
                actionButton("Import customization…", ::importFile), actionButton("Export customization…", ::exportFile),
                actionButton("Reset all PairSync preferences…") {
                    if (Messages.showYesNoDialog(project, "Restore all PairSync defaults in this settings draft?",
                            "Reset PairSync Preferences", Messages.getQuestionIcon()) == Messages.YES
                    ) load(Preferences(), ProjectPreferences())
                },
            )), BorderLayout.SOUTH)
        }
        tabs.addChangeListener {
            preview.component.isVisible = tabs.selectedIndex in 0..2
            focusPreview.isVisible = preview.component.isVisible
        }
        val bus = ApplicationManager.getApplication().messageBus.connect(lifetime)
        bus.subscribe(LafManagerListener.TOPIC, LafManagerListener { changed() })
        scope.launch {
            project.service<CollaborationService>().state.collect { view ->
                val version = view.protocol?.let { " · v$it" }.orEmpty()
                val latency = view.latencyMillis?.let { " · $it ms" }.orEmpty()
                advanced.text = "${view.connection}$version$latency · ${view.syncSummary()}"
            }
        }
        reset()
    }

    private fun page(title: String, body: Page.() -> Unit) {
        val page = Page().apply(body)
        pages[title] = page
        tabs.addTab(title, JBScrollPane(panel {
            for ((label, input) in page.rows) {
                if (label.isEmpty()) row { cell(input).align(AlignX.FILL) }
                else row(label) { cell(input).resizableColumn() }
            }
            row {
                button("Restore $title defaults") {
                    loading = true
                    try {
                        page.fields.forEach { it.load(Preferences()) }
                        if (title == "Privacy") exclusionsField.text = ""
                    } finally { loading = false }
                    changed()
                }
            }
        }))
    }

    private fun read(): Preferences = pages.values.flatMap { it.fields }.fold(settings.getState()) { draft, field -> field.read(draft) }

    fun modified(): Boolean = runCatching { read() != settings.getState() ||
        exclusionsField.text.trim() != projectSettings.getState().excludedPaths }.getOrDefault(true)

    fun apply() {
        try {
            val verified = read().validated()
            val excluded = exclusionsField.text.trim()
            exclusions(excluded)
            settings.apply(verified)
            projectSettings.apply(excluded)
        } catch (error: IllegalArgumentException) {
            throw ConfigurationException(error.message ?: "Invalid PairSync preferences")
        }
    }

    fun reset() = load(settings.getState(), projectSettings.getState())
    fun dispose() = Disposer.dispose(lifetime)

    private fun load(value: Preferences, projectValue: ProjectPreferences) {
        loading = true
        try {
            pages.values.flatMap { it.fields }.forEach { it.load(value) }
            exclusionsField.text = projectValue.excludedPaths
        } finally { loading = false }
        changed()
    }

    private fun changed() {
        if (loading) return
        val draft = runCatching { read().validated() }.getOrNull()
        focusPreview.text = if (draft == null) "Correct the invalid value to update the preview." else ""
        if (draft != null) preview.render(draft)
    }

    private fun importFile() {
        FileChooser.chooseFile(FileChooserDescriptorFactory.createSingleFileDescriptor("json")
            .withTitle("Import PairSync Customization"), project, null) { file ->
            val baseline = runCatching { read().validated() }.getOrElse {
                Messages.showErrorDialog(project, "Correct invalid settings before importing.", "PairSync Import")
                return@chooseFile
            }
            scope.launch {
                try {
                    val imported = withContext(Dispatchers.IO) { CustomizationJson.read(file.toNioPath(), baseline) }
                    if (Messages.showYesNoDialog(project,
                            "Load the appearance and editor settings into this draft? Use Apply to save them.",
                            "Import PairSync Customization", Messages.getQuestionIcon()) == Messages.YES
                    ) load(imported, ProjectPreferences(exclusionsField.text))
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    Messages.showErrorDialog(project, error.message ?: "Unable to read customization file.", "PairSync Import")
                }
            }
        }
    }

    private fun exportFile() {
        val draft = runCatching { read().validated() }.getOrElse {
            Messages.showErrorDialog(project, "Correct invalid settings before exporting.", "PairSync Export")
            return
        }
        val chooser = FileChooserFactory.getInstance().createSaveFileDialog(
            FileSaverDescriptor("Export PairSync Customization", "Appearance and editor preferences", "json"), project)
        val file = chooser.save("pairsync-customization.json") ?: return
        scope.launch {
            try {
                withContext(Dispatchers.IO) { Files.write(file.file.toPath(), CustomizationJson.export(draft)) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                Messages.showErrorDialog(project, "Unable to write the customization file.", "PairSync Export")
            }
        }
    }
}

