# Codex Full Diff

Codex Full Diff runs [Codex ACP](https://github.com/agentclientprotocol/codex-acp) in JetBrains IDEs and shows the complete file before and after each proposed text edit. Each approval applies to a single file. The launcher cancels an edit if it cannot build a complete preview.

Local file references show a project-relative path in the answer, or an absolute path for files outside the project. The corresponding IDE file links appear under **Files referenced in the answer**. The launcher includes the cited line in the ACP event. PyCharm 2025.3 opens the file from the list at file level.

## JetBrains plugin

Open **View → Tool Windows → Codex Full Diff** after installing the plugin. It uses JetBrains AI Assistant for the chat and prepares Node.js, the patched ACP adapter, and chat rollback automatically on first use. Sign in to Codex when prompted.

Use **Limits** under the message field to see your remaining short and weekly usage and their reset times. **Update ACP** checks npm for a newer adapter and activates it for new connections after the full-diff launcher accepts it. The plugin keeps the installed version available if the update fails.

The current build targets PyCharm `253.30387.*` with JetBrains AI Assistant enabled. To build the installable ZIP locally, pass both installation directories.

```sh
bash jetbrains-plugin/build.sh /path/to/pycharm /path/to/ml-llm
```

Open **Settings → Plugins → Install Plugin from Disk** and select `jetbrains-plugin/build/codex-full-diff-jetbrains.zip`.

## Install only the ACP launcher

Use Node.js 24 or newer. Run the Bash installer from the npm release.

```sh
npx --yes --package codex-full-diff@0.1.0 codex-full-diff-install
```

From a checkout, run `bash install.sh`. The installer copies the launcher and its locked dependencies into `~/.local/share/codex-full-diff` or the corresponding `XDG_DATA_HOME` directory. It adds `codex-full-diff` to `~/.jetbrains/acp.json` and preserves the other agent entries. Open a new JetBrains AI Chat and select `codex-full-diff`.

If `node` on your `PATH` is older, set `CODEX_FULL_DIFF_NODE` to the absolute path of a Node.js 24 or newer executable when running `bash install.sh`.

### Manual setup

To register the agent yourself, install the package and print the configuration.

```sh
npm install --global codex-full-diff@0.1.0
codex-full-diff --print-acp-config
```

Copy the `codex-full-diff` entry into `agent_servers` in `~/.jetbrains/acp.json`. If the file is absent, use the whole output. Start a new JetBrains AI Chat and select `codex-full-diff`.

The package uses Codex ACP 2.13.0 and Codex CLI 0.172.0. Use the usual Codex sign-in flow in the IDE.

## Sync PyCharm chat rollback

Pass `--history-dir` with the absolute path to the IDE's `aia-task-history` directory. On Linux, this is the default cache path for PyCharm 2025.3.

```sh
npx --yes --package codex-full-diff@0.1.0 codex-full-diff-install \
  --history-dir "$HOME/.cache/JetBrains/PyCharm2025.3/aia-task-history"
```

The same flag works with `bash install.sh` and `codex-full-diff --print-acp-config`. Start a new chat after updating the agent configuration. The launcher reads the local journal for the matching chat and applies the rollback to Codex before the next request. This covers messages sent through the configured launcher after enabling sync. The option uses the JetBrains AI Chat journal format found in PyCharm 2025.3.

## License

Apache-2.0. The launcher adapts [Agent Client Protocol's `codex-acp`](https://github.com/agentclientprotocol/codex-acp) at runtime. Codex Full Diff is a third-party project.
