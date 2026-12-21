package com.openai.codex.jetbrains.actions

import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.VcsRoot
import com.intellij.openapi.vfs.VirtualFile
import com.openai.codex.jetbrains.bridge.matchingDirectoryRoot
import java.nio.file.Path

internal data class CodexGitRoots(val directories: List<Path>, val initialDirectory: Path?)

/** The implementation is loaded through the optional VCS descriptor. */
internal interface CodexGitRootLookup {
    fun find(projectRoot: Path, contextFile: VirtualFile?): CodexGitRoots
}

internal class IdeaCodexGitRootLookup(private val project: Project) : CodexGitRootLookup {
    override fun find(projectRoot: Path, contextFile: VirtualFile?): CodexGitRoots {
        val vcs = ProjectLevelVcsManager.getInstance(project)
        val realProjectRoot = runCatching { projectRoot.toRealPath() }.getOrNull()
        val roots = vcs.getAllVcsRoots().mapNotNull(::gitDirectory).distinct().filter { root ->
            root.matchingDirectoryRoot(projectRoot, realProjectRoot) == null ||
                realProjectRoot != null && runCatching { root.toRealPath().startsWith(realProjectRoot) }.getOrDefault(false)
        }.sorted()
        val editorFile = FileEditorManager.getInstance(project).selectedFiles.firstOrNull()
        val selected = sequenceOf(contextFile, editorFile).filterNotNull().firstNotNullOfOrNull { file ->
            gitDirectory(vcs.getVcsRootObjectFor(file))?.takeIf { it in roots }
        }
        val initialDirectory = selected
            ?: projectRoot.takeIf { it in roots }
            ?: realProjectRoot?.takeIf { it in roots }
            ?: roots.singleOrNull()?.let { root ->
                if (root.matchingDirectoryRoot(projectRoot, realProjectRoot) != null) root else projectRoot
            }
        return CodexGitRoots(roots, initialDirectory)
    }

    private fun gitDirectory(root: VcsRoot?): Path? = root?.path
        ?.takeIf { root.vcs?.name == "Git" && it.isValid && it.isDirectory && it.isInLocalFileSystem }
        ?.toNioPath()?.toAbsolutePath()?.normalize()
}
