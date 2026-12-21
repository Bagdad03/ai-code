package com.openai.codex.jetbrains.actions

import com.intellij.notification.Notification
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.io.FileUtil
import com.intellij.util.system.CpuArch
import com.intellij.util.system.OS
import com.openai.codex.jetbrains.update.LocalUpdateReservation
import com.openai.codex.jetbrains.update.PluginUpdateArchive
import com.openai.codex.jetbrains.update.PluginUpdateCoordinator
import java.io.IOException
import java.net.URLClassLoader
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path

class UpdateAiCodeAction : AnAction(), DumbAware {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(event: AnActionEvent) {
        event.presentation.isEnabledAndVisible =
            event.project != null && OS.CURRENT == OS.Windows && CpuArch.CURRENT == CpuArch.X86_64
    }

    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        val chooser = FileChooserDescriptorFactory.createSingleFileDescriptor("zip").withTitle("Choose the AI Code Update ZIP")
        val archive = FileChooser.chooseFile(chooser, project, null)?.toNioPath() ?: return
        ProgressManager.getInstance().run(UpdateTask(project, archive))
    }

    private class UpdateTask(project: Project, private val archive: Path) :
        Task.Backgroundable(project, "Preparing AI Code Update", true) {
        private var work: Path? = null
        private var reservation: FileChannel? = null

        override fun run(indicator: ProgressIndicator) {
            indicator.isIndeterminate = true
            val plugins = PathManager.getPluginsDir().toRealPath()
            reservation = LocalUpdateReservation.acquire(plugins)
            val directory = Files.createTempDirectory(plugins.parent, "ai-code-update-")
            work = directory
            val copy = Files.copy(archive, directory.resolve("update.zip"))
            val staged = Files.createDirectory(directory.resolve("plugin"))
            PluginUpdateArchive.extract(copy, staged, indicator::checkCanceled)
            PluginUpdateArchive.requireWindowsRuntime(staged)
        }

        override fun onSuccess() {
            val directory = work ?: return
            val lock = reservation ?: return
            try {
                PluginUpdateCoordinator.verifyArchive(directory.resolve("update.zip"), directory.resolve("plugin"))
                schedule(requireNotNull(project), directory, lock)
                work = null
                reservation = null
            } catch (failure: Exception) {
                onThrowable(failure)
            } catch (failure: LinkageError) {
                onThrowable(failure)
            }
        }

        override fun onCancel() = cleanStage()

        override fun onThrowable(error: Throwable) {
            cleanStage()
            LOG.warn("Could not prepare AI Code update", error)
            val message = if (error is IOException) error.message else "Could not prepare the update. See the IDE log."
            Notification("AI Code", "AI Code Update", message.orEmpty(), NotificationType.ERROR)
                .notify(project?.takeUnless { it.isDisposed })
        }

        private fun cleanStage() {
            try {
                work?.let {
                    if (!FileUtil.delete(it.toFile())) LOG.warn("Could not remove AI Code staging directory: $it")
                }
            } finally {
                work = null
                runCatching { reservation?.close() }.onFailure { LOG.warn("Could not release the update lock", it) }
                reservation = null
            }
        }
    }

    companion object {
        private val LOG = Logger.getInstance(UpdateAiCodeAction::class.java)

        private fun schedule(project: Project, work: Path, reservation: FileChannel) {
            val jar = PathManager.getJarPathForClass(UpdateAiCodeAction::class.java)?.let(Path::of)
                ?: throw IOException("Could not locate the installed AI Code plugin.")
            val installed = jar.parent?.parent ?: throw IOException("Could not locate the installed AI Code directory.")
            val loader = URLClassLoader(arrayOf(jar.toUri().toURL()), ApplicationManager::class.java.classLoader)
            try {
                val coordinator = loader.loadClass("com.openai.codex.jetbrains.update.PluginUpdateCoordinator")
                coordinator.getMethod(
                    "schedule", Project::class.java, Path::class.java, Path::class.java,
                    FileChannel::class.java, URLClassLoader::class.java,
                ).invoke(null, project, work, installed, reservation, loader)
            } catch (failure: Throwable) {
                loader.close()
                throw failure
            }
        }
    }
}
