package dev.pairsync.plugin.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.treeStructure.Tree
import dev.pairsync.plugin.CollaborationService
import dev.pairsync.plugin.CollaborationView
import dev.pairsync.protocol.ProjectEntry
import dev.pairsync.protocol.ProjectEntryKind
import java.awt.Component
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.*
import javax.swing.tree.*

internal class PairSyncFilesPanel(project: Project, private val service: CollaborationService) {
    private val root = DefaultMutableTreeNode("Shared project")
    private val tree = Tree(DefaultTreeModel(root)).apply {
        name = "PairSync manifest"
        isRootVisible = false
        showsRootHandles = true
        selectionModel.selectionMode = TreeSelectionModel.SINGLE_TREE_SELECTION
        accessibleContext.accessibleName = "Shared project files"
    }
    private val manifestLabel = plainLabel()
    private val status = JBTextArea(2, 12).apply {
        isEditable = false
        isOpaque = false
        lineWrap = true
        wrapStyleWord = true
        border = null
        font = com.intellij.util.ui.UIUtil.getLabelFont()
    }
    private val includes = JBTextField(12).apply { name = "PairSync include paths" }
    private val destination = JBTextField(12).apply { name = "PairSync workspace destination" }
    private val transfer = JProgressBar()
    private var view = CollaborationView()
    private var shown = emptyList<ProjectEntry>()
    private val publish = actionButton("Share project") { service.publishProject(includes.text) }
    private val initialize = actionButton("Initialize workspace") { service.initializeWorkspaceAt(destination.text.trim()) }
    private val choose = actionButton("Choose directory…") {
        FileChooser.chooseFile(FileChooserDescriptorFactory.createSingleFolderDescriptor()
            .withTitle("Choose Empty Workspace Directory"), project, null) { destination.text = it.path }
    }
    private val apply = actionButton("Apply project changes", service::applyProjectChanges)
    private val refresh = actionButton("Refresh manifest", service::refreshManifest)
    private val cancel = actionButton("Cancel project operation", service::cancelProjectWork)
    private val open = actionButton("Open shared file") { selected()?.let(service::openProjectEntry) }
    private val shareActive = actionButton("Share active file", service::shareActive)
    private val includeOptions = column(fieldLabel("Include paths (optional)", includes), includes, publish)
    private val installOptions = column(fieldLabel("Workspace destination", destination), destination, row(choose, initialize))
    private val commands = column(open, shareActive, refresh, apply, cancel)
    val component = section(manifestLabel, JBScrollPane(tree), column(commands, includeOptions, installOptions, transfer, status)).apply {
        name = "PairSync files"
    }

    init {
        tree.cellRenderer = object : DefaultTreeCellRenderer() {
            override fun getTreeCellRendererComponent(tree: JTree, value: Any?, selected: Boolean, expanded: Boolean,
                leaf: Boolean, row: Int, focused: Boolean): Component {
                super.getTreeCellRendererComponent(tree, value, selected, expanded, leaf, row, focused)
                putClientProperty("html.disable", true)
                val entry = (value as? DefaultMutableTreeNode)?.userObject as? ProjectEntry ?: return this
                icon = if (entry.kind == ProjectEntryKind.DIRECTORY) AllIcons.Nodes.Folder
                    else FileTypeManager.getInstance().getFileTypeByFileName(entry.path.substringAfterLast('/')).icon
                val document = view.documents[entry.path]?.substringAfter(" — ")
                text = entry.path.substringAfterLast('/') + (document?.let { " · $it" } ?: "")
                return this
            }
        }
        tree.addTreeSelectionListener { updateOpen() }
        tree.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(event: MouseEvent) {
                if (event.clickCount == 2 && open.isEnabled && tree.getPathForLocation(event.x, event.y) == tree.selectionPath) open.doClick()
            }
        })
        tree.inputMap.put(KeyStroke.getKeyStroke("ENTER"), "PairSync.open")
        tree.actionMap.put("PairSync.open", object : AbstractAction() {
            override fun actionPerformed(e: java.awt.event.ActionEvent) {
                if (open.isEnabled) open.doClick()
                else tree.selectionPath?.let { if (tree.isExpanded(it)) tree.collapsePath(it) else tree.expandPath(it) }
            }
        })
        destination.onTextChanged { updateInit() }
    }

    fun render(state: CollaborationView) {
        view = state
        val manifest = state.manifest
        if (shown != manifest.entries) {
            val expanded = (0 until tree.rowCount).mapNotNull { index ->
                tree.getPathForRow(index)?.takeIf(tree::isExpanded)?.let(::entry)?.fileId
            }.toSet()
            val selectedId = selected()?.fileId
            val first = shown.isEmpty()
            shown = manifest.entries
            root.removeAllChildren()
            val nodes = mutableMapOf("" to root)
            for (item in shown) {
                val node = DefaultMutableTreeNode(item, item.kind == ProjectEntryKind.DIRECTORY)
                nodes.getValue(item.path.substringBeforeLast('/', "")).add(node)
                nodes[item.path] = node
            }
            (tree.model as DefaultTreeModel).reload()
            for (node in nodes.values) {
                val item = node.userObject as? ProjectEntry ?: continue
                val path = TreePath(node.path)
                if (item.fileId in expanded || first && '/' !in item.path && item.kind == ProjectEntryKind.DIRECTORY) tree.expandPath(path)
                if (item.fileId == selectedId) tree.selectionPath = path
            }
        }
        tree.repaint()
        manifestLabel.text = if (manifest.revision == 0) "No project manifest" else
            "Manifest r${manifest.revision} · ${manifest.entries.size} entries"
        includeOptions.isVisible = state.host && state.projectProtocol
        publish.isEnabled = includeOptions.isVisible && !state.projectBusy
        publish.text = if (manifest.revision == 0) "Share project" else "Review and publish project changes"
        includes.isEnabled = publish.isEnabled
        shareActive.isVisible = manifest.revision == 0
        shareActive.isEnabled = state.session != null
        shareActive.text = if (state.host) "Share active file" else "Synchronize active file"
        refresh.isVisible = state.projectProtocol
        refresh.isEnabled = !state.projectBusy
        apply.isVisible = state.workspaceReady
        apply.isEnabled = state.workspaceRevision < manifest.revision && !state.projectBusy
        cancel.isVisible = state.projectBusy && !state.host
        installOptions.isVisible = !state.host && manifest.revision > 0 && !state.workspaceReady
        choose.isEnabled = !state.projectBusy
        destination.isEnabled = !state.projectBusy
        updateInit()
        updateOpen()
        if (status.text != state.projectStatus) status.text = state.projectStatus
        transfer.isVisible = state.transfer != null
        state.transfer?.let {
            transfer.maximum = it.total.coerceAtLeast(1)
            transfer.value = it.bytes
            transfer.isStringPainted = true
            transfer.string = "${it.bytes} / ${it.total} bytes"
        }
    }

    private fun entry(path: TreePath): ProjectEntry? = (path.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? ProjectEntry
    private fun selected() = tree.selectionPath?.let(::entry)

    private fun updateInit() {
        initialize.isEnabled = installOptions.isVisible && !view.projectBusy && destination.text.isNotBlank()
    }

    private fun updateOpen() {
        open.isEnabled = !view.projectBusy && (view.host || view.workspaceReady) &&
            selected()?.let { it.kind != ProjectEntryKind.DIRECTORY } == true
    }
}

