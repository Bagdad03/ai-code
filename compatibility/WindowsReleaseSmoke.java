package smokeplugins;

import com.intellij.ide.plugins.InstalledPluginsState;
import com.intellij.ide.plugins.InstallFromDiskAction;
import com.intellij.ide.plugins.IdeaPluginDescriptor;
import com.intellij.ide.plugins.PluginManagerConfigurable;
import com.intellij.ide.plugins.PluginManagerCore;
import com.intellij.ide.plugins.newui.ListPluginComponent;
import com.intellij.openapi.actionSystem.ActionManager;
import com.intellij.openapi.actionSystem.DefaultActionGroup;
import com.intellij.openapi.actionSystem.ActionUiKind;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.CommonDataKeys;
import com.intellij.openapi.actionSystem.impl.SimpleDataContext;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.extensions.PluginId;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.options.ShowSettingsUtil;
import com.intellij.openapi.options.advanced.AdvancedSettings;
import com.intellij.openapi.fileChooser.FileSystemTree;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.openapi.util.registry.Registry;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.startup.ProjectActivity;
import com.intellij.openapi.updateSettings.impl.UpdateSettings;
import kotlin.Unit;
import kotlin.coroutines.Continuation;
import org.jetbrains.plugins.terminal.TerminalProjectOptionsProvider;
import org.jetbrains.plugins.terminal.TerminalToolWindowManager;

import javax.swing.*;
import java.awt.Component;
import java.awt.Container;
import java.awt.Dialog;
import java.awt.Window;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.*;
import java.util.Arrays;
import java.util.Objects;
import java.util.stream.Stream;

public final class WindowsReleaseSmoke implements ProjectActivity {
    static final PluginId ID = PluginId.getId("dev.codexreview.cli");
    static final String VERSION = System.getProperty("smoke.version");
    static final String STAGE = System.getProperty("smoke.stage");
    static final String CLI = System.getProperty("smoke.cli");

    @Override public Object execute(Project project, Continuation<? super Unit> done) {
        if (project.getBasePath() != null && project.getBasePath().endsWith("review-project")) {
            DumbService.getInstance(project).runWhenSmart(() -> new Trial(project).start());
        }
        return Unit.INSTANCE;
    }

    private enum Phase { READY, COMMAND, PRESET, BASE, SELECT, REVIEW, FOLLOWUP, DONE }

    private static final class Trial {
        final Project project;
        final Path root;
        final Timer timer = new Timer(200, null);
        PluginManagerConfigurable configurable;
        boolean navigated, applied, finished, diskAction, diskChosen, chooserClosed;
        Object launcher;
        Phase phase = Phase.READY;
        long due;
        int review;
        String thread;
        final String[] cases = {"worktree", "pinned", "drift"};

        Trial(Project project) {
            this.project = project;
            root = Path.of(project.getBasePath()).getParent();
        }

        void start() {
            try {
                var update = UpdateSettings.getInstance();
                update.setThirdPartyPluginsAllowed(true);
                update.setPluginsAutoUpdateEnabled(false);
                var plugin = installed();
                note(STAGE + " loaded=" + version(plugin));
                timer.addActionListener(event -> {
                    if (finished) return;
                    try {
                        if (STAGE.equals("install")) install();
                        else terminal();
                    } catch (Throwable failure) { finish(failure); }
                });
                if (STAGE.equals("install")) {
                    require(plugin == null, "Disk install expects an empty profile");
                    AdvancedSettings.setBoolean("ide.ui.native.file.chooser", false);
                    Registry.get("ide.ui.new.file.chooser").setValue(false);
                    openSettings();
                } else {
                    require(VERSION.equals(version(plugin)), "Wrong plugin version " + version(plugin));
                    TerminalProjectOptionsProvider.getInstance(project)
                        .setShellPathWithoutDefault("powershell.exe -NoLogo -NoProfile");
                    openFromChooser(plugin);
                }
                if (!finished) timer.start();
            } catch (Throwable failure) { finish(failure); }
        }

        void install() throws Exception {
            Dialog settings = null;
            for (Window w : Window.getWindows()) {
                if (!(w instanceof Dialog dialog) || !dialog.isShowing()) continue;
                if (Objects.toString(dialog.getTitle(), "").startsWith("Settings")) {
                    settings = dialog;
                    continue;
                }
                if (diskAction && !diskChosen && dialog instanceof JDialog chooser && chooseDiskFile(chooser)) return;
                if (diskChosen) {
                    var confirm = button(dialog, "Trust and Install", "Accept", "Restart Later", "Later");
                    if (confirm != null) {
                        click(confirm);
                        return;
                    }
                }
            }
            if (settings == null) {
                if (applied) finish(null);
                return;
            }
            if (!navigated && configurable != null) {
                navigated = true;
                configurable.openInstalledTab("AI Code");
                return;
            }
            if (navigated && !diskAction) {
                settings.toFront();
                openDiskChooser();
            }
            if (!diskChosen || !chooserClosed || applied) return;
            boolean listed = components(settings).filter(Component::isShowing).filter(ListPluginComponent.class::isInstance)
                .map(ListPluginComponent.class::cast).map(ListPluginComponent::getPluginModel)
                .anyMatch(d -> ID.equals(d.getPluginId()) && VERSION.equals(d.getVersion()));
            if (listed || InstalledPluginsState.getInstance().wasInstalled(ID) || VERSION.equals(version(installed()))) {
                var ok = button(settings, "OK");
                if (ok != null) {
                    applied = true;
                    note("Apply installation");
                    click(ok);
                }
            }
        }

        void openDiskChooser() throws Exception {
            var panelField = PluginManagerConfigurable.class.getDeclaredField("myPanel");
            panelField.setAccessible(true);
            Object panel = panelField.get(configurable);
            if (panel == null) return;
            DefaultActionGroup group;
            if (panel.getClass().getSimpleName().equals("UnifiedPluginsPageSession")) {
                var actions = panel.getClass().getDeclaredField("actions");
                actions.setAccessible(true);
                group = (DefaultActionGroup)invoke(actions.get(panel), "getGroup");
            } else {
                var gear = panel.getClass().getDeclaredMethod("createGearActions");
                gear.setAccessible(true);
                group = (DefaultActionGroup)gear.invoke(panel);
            }
            var action = Arrays.stream(group.getChildren(ActionManager.getInstance())).filter(a -> a instanceof InstallFromDiskAction
                || Objects.toString(a.getTemplatePresentation().getText()).startsWith("Install Plugin from Disk"))
                .findFirst().orElseThrow(() -> new AssertionError("Install Plugin from Disk missing from Plugins menu"));
            var context = SimpleDataContext.getSimpleContext(CommonDataKeys.PROJECT, project);
            diskAction = true;
            note("CLICK Settings > Plugins > " + action.getTemplatePresentation().getText());
            ApplicationManager.getApplication().invokeLater(() -> {
                try {
                    action.actionPerformed(AnActionEvent.createEvent(action, context, null, "Settings", ActionUiKind.POPUP, null));
                    chooserClosed = true;
                } catch (Throwable failure) { finish(failure); }
            }, ModalityState.current());
        }

        boolean chooseDiskFile(JDialog chooser) throws Exception {
            var wrapper = DialogWrapper.findInstance(chooser.getRootPane());
            if (wrapper == null || !wrapper.getClass().getName().contains("FileChooser")) return false;
            var field = wrapper.getClass().getDeclaredField("myFileSystemTree");
            field.setAccessible(true);
            var tree = (FileSystemTree)field.get(wrapper);
            var path = Path.of(System.getProperty("smoke.zip"));
            var archive = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path);
            require(archive != null, "Candidate ZIP absent in file chooser");
            if (!archive.equals(tree.getSelectedFile()) || !wrapper.isOKActionEnabled()) tree.select(archive, () -> {});
            else {
                diskChosen = true;
                note("SELECT candidate ZIP through IDEA file chooser");
                ApplicationManager.getApplication().invokeLater(wrapper::performOKAction, ModalityState.current());
            }
            return true;
        }

        void openSettings() {
            ApplicationManager.getApplication().invokeLater(() -> {
                try {
                    ShowSettingsUtil.getInstance().showSettingsDialog(project, PluginManagerConfigurable.class, cfg -> configurable = cfg);
                } catch (Throwable error) { finish(error); }
            });
        }

        void openFromChooser(IdeaPluginDescriptor plugin) throws Exception {
            Path workspace = Path.of(project.getBasePath());
            var editorRoot = workspace.resolve("first repo");
            var expected = workspace.resolve("second repo");
            var file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(editorRoot.resolve("sample.txt"));
            require(file != null, "Missing sample in first repo");
            FileEditorManager.getInstance(project).openFile(file, true);
            var loader = plugin.getPluginClassLoader();
            var settingsType = loader.loadClass("com.openai.codex.jetbrains.settings.AiCodeSettings");
            var settings = ApplicationManager.getApplication().getService(settingsType);
            settingsType.getMethod("setSystemCodexPath", String.class).invoke(settings, CLI);
            launcher = project.getService(loader.loadClass("com.openai.codex.jetbrains.terminal.CodexReviewTerminalLauncher"));

            var chooser = new Timer(100, null);
            chooser.addActionListener(event -> {
                for (var window : Window.getWindows()) {
                    if (!(window instanceof Dialog dialog) || !dialog.isShowing() || !"Open AI Code".equals(dialog.getTitle())) continue;
                    chooser.stop();
                    try {
                        var roots = components(dialog).filter(JComboBox.class::isInstance)
                            .map(JComboBox.class::cast).findFirst().orElseThrow();
                        require(roots.getItemCount() == 3 && editorRoot.equals(roots.getSelectedItem()),
                            "Expected active editor repo as default, got " + roots.getSelectedItem());
                        roots.setSelectedItem(expected);
                        require(expected.equals(roots.getSelectedItem()), "Cannot select second repo");
                        var primary = button(dialog, "Primary account");
                        require(primary != null, "Primary account unavailable");
                        note("Selected second repo with editor in first repo");
                        primary.doClick(0);
                    } catch (Throwable failure) {
                        dialog.dispose();
                        finish(failure);
                    }
                    return;
                }
            });
            var action = ActionManager.getInstance().getAction("CodexReview.OpenTerminal");
            require(action != null && action.getClass().getClassLoader() == loader, "Terminal action unavailable");
            var context = SimpleDataContext.builder().add(CommonDataKeys.PROJECT, project)
                .add(CommonDataKeys.VIRTUAL_FILE, file).build();
            chooser.start();
            try {
                action.actionPerformed(AnActionEvent.createEvent(action, context, null, "MainToolbar", ActionUiKind.TOOLBAR, null));
            } finally { chooser.stop(); }
        }

        void advance(Phase next) throws Exception {
            phase = next;
            due = System.nanoTime() + 400_000_000L;
            note(cases[review] + " " + phase);
        }

        void terminal() throws Exception {
            var window = TerminalToolWindowManager.getInstance(project).getToolWindow();
            if (window == null) return;
            var content = window.getContentManager().getSelectedContent();
            if (content == null) return;
            var widget = TerminalToolWindowManager.findWidgetByContent(content);
            if (widget == null || widget.getTtyConnector() == null || System.nanoTime() < due) return;
            var tty = widget.getTtyConnector();
            String screen = widget.getText().toString();
            Files.writeString(root.resolve("terminal.txt"), screen);
            var lower = screen.toLowerCase(java.util.Locale.ROOT);
            require(!lower.contains("failed to connect to remote app server") && !lower.contains("review/start failed"),
                "Terminal failure at " + phase + ", see terminal.txt");
            var snapshot = invoke(invoke(launcher, "activeModes"), "snapshot");
            boolean ready = screen.contains("Ask Codex") && Boolean.TRUE.equals(invoke(snapshot, "getCanSubmit"));
            if (ready) {
                if (thread == null) thread = (String)invoke(snapshot, "getThreadId");
                require(thread != null && thread.equals(invoke(snapshot, "getThreadId")), "Unexpected thread change");
            }
            switch (phase) {
                case READY -> {
                    if (!ready) return;
                    tty.write("/review");
                    advance(Phase.COMMAND);
                }
                case COMMAND -> {
                    if (!screen.contains("/review")) return;
                    tty.write("\r");
                    advance(Phase.PRESET);
                }
                case PRESET -> {
                    if (!lower.contains("uncommitted changes") || !lower.contains("base branch")) return;
                    tty.write(review == 0 ? "\u001b[B" : "\r");
                    advance(review == 0 ? Phase.SELECT : Phase.BASE);
                }
                case BASE -> {
                    if (!lower.contains("select a base branch")) return;
                    tty.write("main");
                    advance(Phase.SELECT);
                }
                case SELECT -> {
                    tty.write("\r");
                    advance(Phase.REVIEW);
                }
                case REVIEW -> {
                    if (!ready || !screen.contains("Fixture " + cases[review] + " complete")) return;
                    if (review + 1 < cases.length) {
                        review++;
                        advance(Phase.READY);
                    } else {
                        tty.write("Fixture followup");
                        advance(Phase.FOLLOWUP);
                    }
                }
                case FOLLOWUP -> {
                    if (!screen.contains("Fixture followup")) return;
                    tty.write("\r");
                    advance(Phase.DONE);
                }
                case DONE -> {
                    if (ready && screen.contains("Followup complete")) finish(null);
                }
            }
        }

        void finish(Throwable failure) {
            if (finished) return;
            finished = true;
            timer.stop();
            try {
                var trace = new StringWriter();
                if (failure != null) failure.printStackTrace(new PrintWriter(trace));
                var path = root.resolve(STAGE + ".result");
                var staging = root.resolve(STAGE + ".writing");
                Files.writeString(staging, failure == null ? "PASS\n" : "FAIL\n" + trace);
                Files.move(staging, path, StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception problem) { problem.printStackTrace(); }
            if (failure != null) {
                for (Window w : Window.getWindows()) if (w instanceof Dialog d && d.isShowing()) d.dispose();
            }
            ApplicationManager.getApplication().invokeLater(() ->
                ApplicationManager.getApplication().exit(true, true, false), ModalityState.nonModal());
        }

        void note(String text) throws Exception {
            Files.writeString(root.resolve("progress.txt"), text + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
    }

    static IdeaPluginDescriptor installed() {
        return PluginManagerCore.isLoaded(ID) ? PluginManagerCore.findPlugin(ID) : null;
    }

    static String version(IdeaPluginDescriptor d) { return d == null ? "none" : d.getVersion(); }

    static Object invoke(Object target, String method) throws Exception {
        if (target == null) return null;
        var call = target.getClass().getMethod(method);
        call.setAccessible(true);
        return call.invoke(target);
    }

    static Stream<Component> components(Component c) {
        return Stream.concat(Stream.of(c), c instanceof Container p
            ? Arrays.stream(p.getComponents()).flatMap(WindowsReleaseSmoke::components) : Stream.empty());
    }

    static JButton button(Component c, String... names) {
        return components(c).filter(JButton.class::isInstance).map(JButton.class::cast)
            .filter(b -> b.isShowing() && b.isEnabled() && Arrays.asList(names).contains(b.getText()))
            .findFirst().orElse(null);
    }

    static void click(JButton button) {
        ApplicationManager.getApplication().invokeLater(() -> button.doClick(0), ModalityState.current());
    }

    static void require(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
    }
}
