# Codex Full Diff

Codex Full Diff runs [Codex ACP](https://github.com/agentclientprotocol/codex-acp) in JetBrains AI Chat and shows the complete file before and after each proposed text edit. Each approval applies to a single file. The launcher cancels an edit if it cannot build a complete preview.

## Install

Use Node.js 24 or newer. Install the release and print the agent configuration.

```sh
npm install --global codex-full-diff@0.1.0
codex-full-diff --print-acp-config
```

Copy the `codex-full-diff` entry into `agent_servers` in `~/.jetbrains/acp.json`. If the file is absent, use the whole output. Start a new JetBrains AI Chat and select `codex-full-diff`.

The package uses Codex ACP 2.13.0 and Codex CLI 0.172.0. Use the usual Codex sign-in flow in the IDE.

## Sync PyCharm chat rollback

To let the launcher sync chat history when PyCharm rolls back a message, generate the configuration with the absolute path to the IDE's `aia-task-history` directory. For example, on Linux with PyCharm 2025.3:

```sh
codex-full-diff --print-acp-config \
  --history-dir "$HOME/.cache/JetBrains/PyCharm2025.3/aia-task-history"
```

Use the generated entry and start a new chat. The launcher reads the local journal for the matching chat and applies the rollback to Codex before the next request. This covers messages sent through the configured launcher after enabling sync. The option uses the JetBrains AI Chat journal format found in PyCharm 2025.3.

## License

Apache-2.0. The launcher adapts [Agent Client Protocol's `codex-acp`](https://github.com/agentclientprotocol/codex-acp) at runtime. Codex Full Diff is a third-party project.
