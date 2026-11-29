package dev.pairsync.plugin

import com.intellij.ide.ApplicationInitializedListener
import com.intellij.ide.impl.OpenProjectTask
import com.intellij.diagnostic.LoadingState
import com.intellij.openapi.project.ex.ProjectManagerEx
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.SwingUtilities
import javax.swing.Timer

/** New temporary projects use the IDE's new-project entry point instead of importing foreign projects. */
class SandboxExerciseStartup : ApplicationInitializedListener {
    override suspend fun execute() {
        val supplied = System.getProperty("pairsync.newSandboxProject") ?: return
        val path = Path.of(supplied).toAbsolutePath().normalize()
        check(path.fileName.toString() == "rust-project" &&
            path.parent.fileName.toString() in setOf("A", "B") &&
            Files.isRegularFile(path.resolve("Cargo.toml")) && Files.notExists(path.resolve(".idea")))
        SwingUtilities.invokeLater {
            val waitForIde = Timer(250, null)
            waitForIde.addActionListener {
                if (!LoadingState.APP_STARTED.isOccurred) return@addActionListener
                waitForIde.stop()
                val manager = ProjectManagerEx.getInstanceEx()
                val fresh = checkNotNull(manager.newProject(path, OpenProjectTask {
                    projectName = "rust-project"
                    isProjectCreatedWithWizard = true
                }))
                manager.openProject(path, OpenProjectTask {
                    project = fresh
                    forceOpenInNewFrame = true
                })
            }
            waitForIde.start()
        }
    }
}
