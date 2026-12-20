package com.openai.codex.jetbrains.bridge;

import com.intellij.openapi.project.Project;
import com.intellij.openapi.vcs.FilePath;
import com.intellij.openapi.vcs.VcsFileListenerIgnoredFilesProvider;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

public final class OpenDiffVcsIgnoredFilesProvider implements VcsFileListenerIgnoredFilesProvider {
    @Override
    public boolean isAdditionIgnored(@NotNull Project project, @NotNull FilePath filePath, @Nullable Object requestor) {
        return requestor instanceof OpenDiffCreateRequestor creation
            && creation.getProject() == project
            && creation.getPath().equals(filePath.getIOFile().toPath());
    }
}
