package io.github.prapeller.codexfulldiff;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.intellij.util.concurrency.AppExecutorUtil;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

final class AccountLimits {
    private static final String AGENT = "codex-full-diff";
    private static final int TIMEOUT_SECONDS = 20;

    record Window(int minutes, int remainingPercent, Instant resetsAt) {}

    static List<Window> read(Path projectDir) throws IOException {
        var configPath = Path.of(System.getProperty("user.home"), ".jetbrains", "acp.json");
        if (!Files.isRegularFile(configPath)) {
            throw new IOException("Register codex-full-diff in JetBrains AI Chat first.");
        }
        var config = parseObject(Files.readString(configPath));
        var agent = object(object(config, "agent_servers"), AGENT);
        if (agent == null || !agent.has("command")) {
            throw new IOException("Register codex-full-diff in JetBrains AI Chat first.");
        }

        // Reuse the configured launcher's pinned Codex CLI and account environment.
        var command = new ArrayList<String>();
        command.add(agent.get("command").getAsString());
        if (agent.has("args")) {
            for (var argument : agent.getAsJsonArray("args")) {
                command.add(argument.getAsString());
            }
        }
        var env = new HashMap<String, String>();
        var environment = object(agent, "env");
        if (environment != null) {
            for (var entry : environment.entrySet()) {
                env.put(entry.getKey(), entry.getValue().getAsString());
            }
        }
        return read(projectDir, command, env);
    }

    static List<Window> readManaged(Path projectDir) throws IOException {
        var launch = ManagedAgentRuntime.getInstance().current();
        var command = new ArrayList<String>();
        command.add(launch.node().toString());
        command.addAll(launch.args());
        return read(projectDir, command, launch.environment());
    }

    private static List<Window> read(Path projectDir, List<String> launcher, Map<String, String> environment) throws IOException {
        var command = new ArrayList<>(launcher);
        command.addAll(List.of("cli", "app-server", "--listen", "stdio://"));
        var builder = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
        if (projectDir != null) {
            builder.directory(projectDir.toFile());
        }
        builder.environment().putAll(environment);

        var process = builder.start();
        var timeout = AppExecutorUtil.getAppScheduledExecutorService().schedule(
                () -> stop(process), TIMEOUT_SECONDS, TimeUnit.SECONDS);
        try (var input = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
             var output = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8))) {
            var client = new JsonObject();
            client.addProperty("name", "codex-full-diff-jetbrains");
            client.addProperty("title", "Codex Full Diff");
            client.addProperty("version", "0.1.0");
            var params = new JsonObject();
            params.add("clientInfo", client);
            send(output, "initialize", 1, params);
            response(input, 1);
            send(output, "initialized", null, null);
            send(output, "account/rateLimits/read", 2, null);
            var result = response(input, 2);
            var bucket = object(object(result, "rateLimitsByLimitId"), "codex");
            if (bucket == null) {
                bucket = object(result, "rateLimits");
            }
            var windows = new ArrayList<Window>(2);
            addWindow(windows, object(bucket, "primary"));
            addWindow(windows, object(bucket, "secondary"));
            return List.copyOf(windows);
        } catch (IllegalStateException | JsonParseException e) {
            throw new IOException("Codex returned an unreadable limits response.", e);
        } finally {
            timeout.cancel(false);
            stop(process);
        }
    }

    private static void send(BufferedWriter output, String method, Integer id, JsonObject params) throws IOException {
        var message = new JsonObject();
        message.addProperty("jsonrpc", "2.0");
        message.addProperty("method", method);
        if (id != null) {
            message.addProperty("id", id);
        }
        if (params != null) {
            message.add("params", params);
        }
        output.write(message.toString());
        output.newLine();
        output.flush();
    }

    private static JsonObject response(BufferedReader input, int id) throws IOException {
        for (String line; (line = input.readLine()) != null; ) {
            var message = parseObject(line);
            var responseId = message.get("id");
            if (responseId == null || !responseId.isJsonPrimitive() ||
                    !responseId.getAsJsonPrimitive().isNumber() || responseId.getAsInt() != id) {
                continue;
            }
            if (message.has("error")) {
                throw new IOException("Codex could not read account limits. Check your Codex sign-in.");
            }
            var result = object(message, "result");
            if (result != null) {
                return result;
            }
            break;
        }
        throw new IOException("The Codex app server stopped before sending a response.");
    }

    private static void addWindow(List<Window> windows, JsonObject source) {
        if (source == null || !hasValue(source, "windowDurationMins") || !hasValue(source, "usedPercent")) {
            return;
        }
        int minutes = source.get("windowDurationMins").getAsInt();
        double used = source.get("usedPercent").getAsDouble();
        if (minutes <= 0 || !Double.isFinite(used)) {
            return;
        }
        int remaining = (int) Math.round(Math.max(0, Math.min(100, 100 - used)));
        Instant reset = hasValue(source, "resetsAt") ? Instant.ofEpochSecond(source.get("resetsAt").getAsLong()) : null;
        windows.add(new Window(minutes, remaining, reset));
    }

    private static boolean hasValue(JsonObject source, String key) {
        return source.has(key) && !source.get(key).isJsonNull();
    }

    private static JsonObject parseObject(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    private static JsonObject object(JsonObject parent, String key) {
        JsonElement element = parent == null ? null : parent.get(key);
        return element != null && element.isJsonObject() ? element.getAsJsonObject() : null;
    }

    private static void stop(Process process) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
    }
}
