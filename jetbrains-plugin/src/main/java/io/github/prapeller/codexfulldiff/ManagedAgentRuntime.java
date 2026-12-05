package io.github.prapeller.codexfulldiff;

import com.google.gson.JsonParser;
import com.intellij.ml.llm.agents.acp.config.AcpAgentStartConfig;
import com.intellij.ml.llm.agents.acp.config.LocalAcpAgentConfig;
import com.intellij.ml.llm.agents.acp.registry.AcpAgentRegistry;
import com.intellij.ml.llm.agents.acp.registry.AcpCustomAgentId;
import com.intellij.ml.llm.agents.acp.registry.AcpRuntimeManager;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.PathManager;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.util.io.FileUtil;
import kotlin.coroutines.Continuation;
import kotlin.coroutines.EmptyCoroutineContext;
import kotlinx.coroutines.BuildersKt;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

@Service
public final class ManagedAgentRuntime implements Disposable {
    static final String AGENT_ID = "codex-full-diff-managed";
    static final String MODE_ID = "acp." + AGENT_ID;
    private static final String ACP_PACKAGE = "@agentclientprotocol/codex-acp";
    private static final String NODE_VERSION = "24.13.0";
    private static final Pattern VERSION = Pattern.compile("[0-9]+\\.[0-9]+\\.[0-9]+");
    private static final Pattern INSTALLATION = Pattern.compile("acp-[0-9]+");
    private static final List<String> RESOURCES = List.of("codex-full-diff.mjs", "package.json", "npm-shrinkwrap.json");
    private final AcpCustomAgentId agentId = new AcpCustomAgentId(AGENT_ID);
    private final ReentrantLock installation = new ReentrantLock();
    private AcpAgentRegistry registry;

    record Launch(Path node, Path launcher, String version) {
        List<String> args() {
            return List.of(launcher.toString(), "--history-dir",
                    PathManager.getSystemDir().resolve("aia-task-history").toString());
        }

        Map<String, String> environment() {
            return Map.of("CODEX_FULL_DIFF_AGENT_ID", MODE_ID);
        }
    }

    private record Node(Path executable, Path npm) {}

    static ManagedAgentRuntime getInstance() {
        return ApplicationManager.getApplication().getService(ManagedAgentRuntime.class);
    }

    synchronized void register() {
        if (registry != null) {
            return;
        }
        var acp = ApplicationManager.getApplication().getService(AcpAgentRegistry.class);
        acp.registerLocalAgent(agentId, new LocalAcpAgentConfig() {
            @Override
            public String getName() {
                return "Codex Full Diff";
            }

            @Override
            public boolean getUseIdeaMcp() {
                return false;
            }

            @Override
            public boolean getUseCustomMcp() {
                return false;
            }

            @Override
            public Object resolveAgentStartConfig(Continuation<? super AcpAgentStartConfig> continuation) {
                try {
                    var launch = current();
                    return new AcpAgentStartConfig(launch.node().toString(), launch.args(), List.of(), launch.environment(), null);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        });
        registry = acp;
    }

    @Override
    public synchronized void dispose() {
        if (registry != null) {
            registry.unregisterLocalAgent(agentId);
            registry = null;
        }
    }

    Launch prepare(boolean update, ProgressIndicator indicator) throws IOException, InterruptedException {
        while (!installation.tryLock(200, TimeUnit.MILLISECONDS)) {
            indicator.checkCanceled();
        }
        try {
            return prepareLocked(update, indicator);
        } finally {
            installation.unlock();
        }
    }

    private Launch prepareLocked(boolean update, ProgressIndicator indicator) throws IOException, InterruptedException {
        var root = root();
        Files.createDirectories(root);
        try (var channel = FileChannel.open(root.resolve("install.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var lock = channel.lock()) {
            indicator.checkCanceled();
            var node = ensureNode(indicator);
            var installed = activeDirectory();
            if (installed != null && !update) {
                return launch(node, installed);
            }

            var candidate = Files.createTempDirectory(root, "acp-");
            boolean activated = false;
            try {
                indicator.setText("Preparing Codex ACP");
                copyResources(candidate);
                var target = update ? latestVersion(node, candidate, indicator) : null;
                if (installed != null && target != null && readVersion(installed).equals(target)) {
                    return launch(node, installed);
                }

                var npmArgs = target == null ? List.of("ci") : List.of("install", "--no-save", ACP_PACKAGE + "@" + target);
                runNpm(node, candidate, indicator, npmArgs, Duration.ofMinutes(5));
                var launch = launch(node, candidate);
                var version = run(candidate, indicator, Duration.ofSeconds(30),
                        List.of(launch.node().toString(), launch.launcher().toString(), "--version"));
                if (!version.equals(ACP_PACKAGE + " " + launch.version()) ||
                        (target != null && !target.equals(launch.version()))) {
                    throw new IOException("The installed Codex ACP reported an unexpected version.");
                }
                var cli = run(candidate, indicator, Duration.ofSeconds(30),
                        List.of(launch.node().toString(), launch.launcher().toString(), "cli", "-V"));
                if (!cli.startsWith("codex-cli ")) {
                    throw new IOException("The Codex CLI did not report its version.");
                }
                var marker = candidate.resolve("active.tmp");
                Files.writeString(marker, candidate.getFileName().toString());
                Files.move(marker, root.resolve("active"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                activated = true;
                return launch;
            } finally {
                if (!activated) {
                    FileUtil.delete(candidate.toFile());
                }
            }
        }
    }

    Launch current() throws IOException {
        var installed = activeDirectory();
        var node = managedNode();
        if (installed == null || node == null) {
            throw new IOException("Open Codex Full Diff to install its ACP adapter.");
        }
        return launch(node, installed);
    }

    private static Path root() {
        return PathManager.getSystemDir().resolve("codex-full-diff").resolve("runtime-v1");
    }

    private static Path activeDirectory() throws IOException {
        var marker = root().resolve("active");
        if (!Files.isRegularFile(marker)) {
            return null;
        }
        var name = Files.readString(marker).strip();
        if (!INSTALLATION.matcher(name).matches()) {
            return null;
        }
        var folder = root().resolve(name);
        return Files.isRegularFile(folder.resolve("codex-full-diff.mjs")) && Files.isRegularFile(packageFile(folder))
                ? folder : null;
    }

    private static Launch launch(Node node, Path folder) throws IOException {
        return new Launch(node.executable(), folder.resolve("codex-full-diff.mjs"), readVersion(folder));
    }

    private static Path packageFile(Path folder) {
        return folder.resolve("node_modules").resolve(ACP_PACKAGE).resolve("package.json");
    }

    private static String readVersion(Path folder) throws IOException {
        return checkedVersion(JsonParser.parseString(Files.readString(packageFile(folder)))
                .getAsJsonObject().get("version").getAsString());
    }

    private static String checkedVersion(String value) throws IOException {
        if (!VERSION.matcher(value).matches()) {
            throw new IOException("Codex ACP did not report a stable release version.");
        }
        return value;
    }

    private static void copyResources(Path folder) throws IOException {
        for (var name : RESOURCES) {
            try (var resource = ManagedAgentRuntime.class.getResourceAsStream("/codex-runtime/" + name)) {
                if (resource == null) {
                    throw new IOException("The plugin is missing " + name + ".");
                }
                Files.copy(resource, folder.resolve(name));
            }
        }
    }

    private static AcpRuntimeManager runtimeManager() {
        return ApplicationManager.getApplication().getService(AcpRuntimeManager.class);
    }

    private static Node managedNode() {
        var managed = runtimeManager().getManagedRuntimeWithEnv(AcpRuntimeManager.RuntimeType.NODE);
        if (managed == null || !NODE_VERSION.equals(managed.getRuntimeInfo().getVersion())) {
            return null;
        }
        var dir = managed.getRuntimeDir();
        for (var layout : List.of(
                new Node(dir.resolve("bin/node"), dir.resolve("lib/node_modules/npm/bin/npm-cli.js")),
                new Node(dir.resolve("node.exe"), dir.resolve("node_modules/npm/bin/npm-cli.js")),
                new Node(dir.resolve("bin/node.exe"), dir.resolve("node_modules/npm/bin/npm-cli.js")))) {
            if (Files.isRegularFile(layout.executable()) && Files.isRegularFile(layout.npm())) {
                return layout;
            }
        }
        return null;
    }

    private static Node ensureNode(ProgressIndicator indicator) throws IOException, InterruptedException {
        var node = managedNode();
        if (node != null) {
            return node;
        }
        indicator.setText("Installing the Codex Node.js runtime");
        BuildersKt.runBlocking(EmptyCoroutineContext.INSTANCE, (scope, continuation) ->
                runtimeManager().downloadNode(NODE_VERSION, indicator, continuation));
        node = managedNode();
        if (node == null) {
            throw new IOException("JetBrains did not provide the managed Node.js runtime.");
        }
        return node;
    }

    private static String latestVersion(Node node, Path cwd, ProgressIndicator indicator) throws IOException, InterruptedException {
        var json = runNpm(node, cwd, indicator, List.of("view", ACP_PACKAGE + "@latest", "version", "--json", "--prefer-online"),
                Duration.ofSeconds(45));
        return checkedVersion(JsonParser.parseString(json).getAsString());
    }

    private static String runNpm(Node node, Path cwd, ProgressIndicator indicator, List<String> arguments, Duration timeout)
            throws IOException, InterruptedException {
        var command = new ArrayList<>(List.of(node.executable().toString(), node.npm().toString(),
                "--ignore-scripts", "--no-audit", "--no-fund", "--global=false", "--include=optional",
                "--registry=https://registry.npmjs.org/"));
        command.addAll(arguments);
        return run(cwd, indicator, timeout, command);
    }

    private static String run(Path cwd, ProgressIndicator indicator, Duration timeout, List<String> command)
            throws IOException, InterruptedException {
        var output = cwd.resolve("install.log");
        var errors = cwd.resolve("install-errors.log");
        var builder = new ProcessBuilder(command).directory(cwd.toFile())
                .redirectError(errors.toFile()).redirectOutput(output.toFile());
        builder.environment().remove("NODE_OPTIONS");
        indicator.checkCanceled();
        var process = builder.start();
        try {
            process.getOutputStream().close();
            long deadline = System.nanoTime() + timeout.toNanos();
            while (!process.waitFor(200, TimeUnit.MILLISECONDS)) {
                indicator.checkCanceled();
                if (System.nanoTime() >= deadline) {
                    throw new IOException("Timed out while preparing Codex ACP.");
                }
            }
            if (process.exitValue() != 0) {
                throw new IOException("Codex ACP preparation failed. " + Files.readString(errors).strip().lines()
                        .findFirst().orElse("Exit code " + process.exitValue()));
            }
            return Files.readString(output).strip();
        } finally {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            Files.deleteIfExists(output);
            Files.deleteIfExists(errors);
        }
    }
}
