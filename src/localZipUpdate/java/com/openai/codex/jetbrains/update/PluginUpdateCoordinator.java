package com.openai.codex.jetbrains.update;

import com.intellij.ide.plugins.DynamicPlugins;
import com.intellij.ide.plugins.IdeaPluginDescriptor;
import com.intellij.ide.plugins.PluginDescriptorLoader;
import com.intellij.ide.plugins.PluginMainDescriptor;
import com.intellij.ide.plugins.PluginManagementPolicy;
import com.intellij.ide.plugins.PluginManagerCore;
import com.intellij.ide.plugins.PluginManagerMain;
import com.intellij.ide.plugins.PluginXmlPathResolver;
import com.intellij.ide.startup.StartupActionScriptManager;
import com.intellij.notification.Notification;
import com.intellij.notification.NotificationType;
import com.intellij.openapi.actionSystem.ActionManager;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.application.PathManager;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.extensions.PluginDescriptor;
import com.intellij.openapi.extensions.PluginId;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectManager;
import com.intellij.openapi.util.io.NioFiles;
import com.intellij.util.text.VersionComparatorUtil;

import java.io.IOException;
import java.net.URLClassLoader;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/** Loaded with the IDE platform as parent so it survives unloading AI Code. */
public final class PluginUpdateCoordinator {
    private static final Logger LOG = Logger.getInstance(PluginUpdateCoordinator.class);
    private static final PluginId ID = PluginId.getId("dev.codexreview.cli");
    private static final PluginId TERMINAL = PluginId.getId("org.jetbrains.plugins.terminal");
    private static final String ACTION = "CodexReview.OpenTerminal";
    private static final String LAUNCHER = "com.openai.codex.jetbrains.terminal.CodexReviewTerminalLauncher";
    private static final String WINDOWS_SUFFIX = "-windows-x86_64";
    private static final Pattern VERSION = Pattern.compile("[0-9][A-Za-z0-9._+-]{0,99}");

    private PluginUpdateCoordinator() {}

    public static void verifyArchive(Path archive, Path staged) throws IOException {
        var candidate = readDescriptor(staged);
        if (!PluginManagerMain.checkThirdPartyPluginsAllowed(List.of(candidate))
            || !PluginManagementPolicy.Companion.getInstance().canInstallPlugin(candidate)) {
            throw new IOException("The IDE's plugin policy does not allow this update.");
        }
        if (!verifySignature(candidate, archive)) {
            throw new IOException("The AI Code ZIP did not pass the IDE's signature check.");
        }
    }

    private static boolean verifySignature(IdeaPluginDescriptor descriptor, Path archive) throws IOException {
        // IDEA 263 moved the signature check to PluginSignatureVerifier.Companion.
        String packageName = "com.intellij.ide.plugins.marketplace.";
        var parameters = new Class<?>[] {IdeaPluginDescriptor.class, Path.class, boolean.class, boolean.class};
        try {
            Class<?> checker;
            Object receiver = null;
            try {
                checker = Class.forName(packageName + "PluginSignatureChecker");
            } catch (ClassNotFoundException absent) {
                receiver = Class.forName(packageName + "PluginSignatureVerifier").getField("Companion").get(null);
                checker = receiver.getClass();
            }
            return Boolean.TRUE.equals(checker.getMethod("verifyIfRequired", parameters)
                .invoke(receiver, descriptor, archive, false, true));
        } catch (ReflectiveOperationException | LinkageError failure) {
            throw new IOException("Could not verify the AI Code ZIP using this IDE's plugin signature checker.", failure);
        }
    }

    public static void schedule(Project project, Path work, Path expected, FileChannel reservation, URLClassLoader loader) {
        ApplicationManager.getApplication().invokeLater(() -> {
            try {
                String version = activate(project, work.resolve("plugin"), expected);
                notify(project, "Updated AI Code to " + version + ".", NotificationType.INFORMATION);
            } catch (Exception | LinkageError | AssertionError failure) {
                LOG.warn("AI Code local update failed", failure);
                String message = failure instanceof IOException ? failure.getMessage() : "Could not update AI Code. See the IDE log.";
                notify(project, message, NotificationType.ERROR);
            } finally {
                try (loader; reservation) {
                    NioFiles.deleteRecursively(work);
                } catch (IOException failure) {
                    LOG.warn("Could not release AI Code update resources at " + work, failure);
                }
            }
        }, ModalityState.nonModal());
    }

    private static String activate(Project project, Path staged, Path expected) throws Exception {
        Path plugins = PathManager.getPluginsDir().toRealPath();
        if (project.isDisposed()) throw new IOException("Open a project before updating AI Code.");
        IdeaPluginDescriptor previous = PluginManagerCore.findPlugin(ID);
        if (!(previous instanceof PluginMainDescriptor old) || !PluginManagerCore.isLoaded(ID) || old.isBundled()
            || !old.getPluginPath().equals(expected) || !plugins.equals(expected.toRealPath().getParent())) {
            throw new IOException("The installed AI Code plugin changed. Choose the update ZIP again.");
        }

        PluginUpdateArchive.requireWindowsRuntime(staged);
        var candidate = readDescriptor(staged);
        String version = candidate.getVersion();
        if (!VERSION.matcher(version).matches() || VersionComparatorUtil.compare(baseVersion(version), baseVersion(old.getVersion())) <= 0) {
            throw new IOException("Choose a newer AI Code version.");
        }
        if (!PluginManagerCore.isCompatible(candidate)) throw new IOException("This AI Code version is incompatible with this IDE.");
        if (!PluginManagementPolicy.Companion.getInstance().canInstallPlugin(candidate)) {
            throw new IOException("The IDE's plugin policy does not allow this update.");
        }
        String suffix = version.endsWith(WINDOWS_SUFFIX) ? "" : WINDOWS_SUFFIX;
        // Startup deletion is path-based. Never reuse a directory reserved for an earlier attempt.
        Path target = plugins.resolve("codex-cli-review-" + version + suffix + "-" + UUID.randomUUID());
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Could not reserve a new AI Code directory.");
        requireIdle(old);

        boolean moved = false;
        try {
            if (!DynamicPlugins.INSTANCE.unloadPlugin(old) || PluginManagerCore.isLoaded(ID)) {
                throw new IOException("IDEA could not unload the current AI Code version.");
            }
            Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE);
            moved = true;
            load(project, target);
            LOG.debug("Scheduling uninstallation of plugin " + old + " after restart");
            StartupActionScriptManager.addActionCommandsToBeginning(
                List.of(new StartupActionScriptManager.DeleteCommand(old.getPluginPath())));
        } catch (Exception | LinkageError | AssertionError failure) {
            boolean restored = rollback(project, expected, target, moved, failure);
            String message = restored ? "The previous AI Code version was restored."
                                      : "Could not restore the previous AI Code version in this process. Restart IDEA to recover.";
            throw new IOException("AI Code update failed. " + message, failure);
        }
        return version;
    }

    private static String baseVersion(String version) {
        return version.endsWith(WINDOWS_SUFFIX) ? version.substring(0, version.length() - WINDOWS_SUFFIX.length()) : version;
    }

    private static void requireIdle(PluginDescriptor old) throws Exception {
        Class<?> launcher = old.getPluginClassLoader().loadClass(LAUNCHER);
        var hasOpenTabs = launcher.getMethod("hasOpenTabs");
        for (Project project : ProjectManager.getInstance().getOpenProjects()) {
            Object service = project.getServiceIfCreated(launcher);
            if (service != null && Boolean.TRUE.equals(hasOpenTabs.invoke(service))) {
                throw new IOException("Close all AI Code tabs in every project before updating.");
            }
        }
        List<String> executables = List.of(
            old.getPluginPath().resolve(PluginUpdateArchive.CODEX).toString(),
            old.getPluginPath().resolve(PluginUpdateArchive.CODE_MODE_HOST).toString()
        );
        try (var processes = ProcessHandle.allProcesses()) {
            boolean running = processes.map(p -> p.info().command().orElse(""))
                .anyMatch(command -> executables.stream().anyMatch(command::equalsIgnoreCase));
            if (running) throw new IOException("Close the running bundled Codex processes before updating.");
        }
    }

    private static IdeaPluginDescriptor readDescriptor(Path path) throws IOException {
        var descriptor = PluginDescriptorLoader.loadDescriptor(path, false, PluginXmlPathResolver.DEFAULT_PATH_RESOLVER);
        if (descriptor == null || !ID.equals(descriptor.getPluginId())) {
            throw new IOException("The archive does not contain an AI Code plugin descriptor.");
        }
        return descriptor;
    }

    private static void load(Project project, Path path) throws IOException {
        var descriptor = (PluginMainDescriptor) readDescriptor(path);
        if (!DynamicPlugins.INSTANCE.loadPlugin(descriptor, project)) {
            throw new IOException("IDEA declined to activate AI Code.");
        }
        checkActive(project, path);
    }

    private static void checkActive(Project project, Path path) throws IOException {
        if (!isActive(path) || ActionManager.getInstance().getAction(ACTION) == null) {
            throw new IOException("IDEA could not activate AI Code from " + path.getFileName() + ".");
        }
        if (PluginManagerCore.isLoaded(TERMINAL)) {
            IdeaPluginDescriptor active = PluginManagerCore.findPlugin(ID);
            try {
                Class<?> launcher = active.getPluginClassLoader().loadClass(LAUNCHER);
                if (project.getService(launcher) == null) throw new IOException("The AI Code terminal launcher is missing.");
            } catch (ClassNotFoundException failure) {
                throw new IOException("The AI Code terminal launcher is missing.", failure);
            }
        }
    }

    private static boolean isActive(Path path) {
        IdeaPluginDescriptor descriptor = PluginManagerCore.findPlugin(ID);
        return descriptor != null && descriptor.getPluginPath().equals(path) && PluginManagerCore.isLoaded(ID);
    }

    private static boolean rollback(Project project, Path previous, Path target, boolean moved, Throwable failure) {
        boolean restored = false;
        try {
            if (moved) {
                IdeaPluginDescriptor current = PluginManagerCore.findPlugin(ID);
                if (current instanceof PluginMainDescriptor candidate && candidate.getPluginPath().equals(target)) {
                    DynamicPlugins.INSTANCE.unloadPlugin(candidate);
                    if (isActive(target)) throw new IOException("IDEA could not unload the failed update.");
                }
            }
            if (isActive(previous)) checkActive(project, previous);
            else load(project, previous);
            restored = true;
        } catch (Exception | LinkageError | AssertionError rollbackFailure) {
            failure.addSuppressed(rollbackFailure);
        }
        if (moved) {
            try {
                try {
                    if (isActive(target)) throw new IOException("The replacement is still loaded.");
                    NioFiles.deleteRecursively(target);
                } catch (IOException deferred) {
                    StartupActionScriptManager.addActionCommand(new StartupActionScriptManager.DeleteCommand(target));
                }
            } catch (Exception | LinkageError cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
        }
        return restored;
    }

    private static void notify(Project project, String message, NotificationType type) {
        new Notification("AI Code", "AI Code Update", message, type)
            .notify(project == null || project.isDisposed() ? null : project);
    }
}
