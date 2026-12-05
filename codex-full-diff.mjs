#!/usr/bin/env node
import { registerHooks } from 'node:module';
import { isAbsolute } from 'node:path';
import { fileURLToPath } from 'node:url';

const launcherPath = fileURLToPath(import.meta.url);
const args = process.argv.slice(2);
const historyDirIndex = args.indexOf('--history-dir');
let historyDir = null;

if (historyDirIndex !== -1) {
  historyDir = args[historyDirIndex + 1];
  if (!historyDir || !isAbsolute(historyDir)) {
    throw new Error('--history-dir requires an absolute path to the JetBrains aia-task-history directory');
  }
  args.splice(historyDirIndex, 2);
}

function replaceOnce(source, original, replacement) {
  const index = source.indexOf(original);
  if (index < 0 || source.indexOf(original, index + original.length) >= 0) {
    throw new Error('Installed codex-acp is incompatible with the full-diff adapter');
  }
  return source.slice(0, index) + replacement + source.slice(index + original.length);
}

const chatHistorySupport = String.raw`
import { readdir as listJetBrainsHistory, readFile as readJetBrainsFile } from "node:fs/promises";
import { join as jetBrainsPath } from "node:path";

const jetBrainsHistoryDir = ${JSON.stringify(historyDir)};
const jetBrainsAgentId = "acp.codex-full-diff";
const jetBrainsChats = new WeakMap();

async function findJetBrainsChat(sessionState) {
  const cached = jetBrainsChats.get(sessionState);
  if (cached !== undefined) return cached;

  const binding = jetBrainsAgentId + ":" + sessionState.sessionId;
  const files = await listJetBrainsHistory(jetBrainsHistoryDir).catch((error) => {
    if (error.code === "ENOENT") return [];
    throw error;
  });
  let chatId;
  for (const name of files) {
    if (!/^[\da-f-]{36}\.agentsession$/i.test(name)) continue;
    const text = await readJetBrainsFile(jetBrainsPath(jetBrainsHistoryDir, name), "utf8").catch((error) => {
      if (error.code === "ENOENT") return "";
      throw error;
    });
    if (!text.split(/\r?\n/).includes(binding)) continue;
    if (chatId !== undefined) throw new Error("More than one PyCharm chat refers to this Codex session");
    chatId = name.slice(0, -".agentsession".length);
  }
  if (chatId !== undefined) jetBrainsChats.set(sessionState, chatId);
  return chatId;
}

async function syncJetBrainsChatHistory(agent, sessionState, params, signal) {
  if (jetBrainsHistoryDir === null) return;
  const chatId = await findJetBrainsChat(sessionState);
  if (chatId === undefined) return;

  // Tag messages with the IDE event ID so a rollback can be recognized after a restart.
  const prefix = "jetbrains-full-diff/" + chatId + "/";
  const retained = new Set();
  let lastPrompt;
  const journal = await readJetBrainsFile(jetBrainsPath(jetBrainsHistoryDir, chatId + ".events"), "utf8");
  for (const line of journal.split(/\r?\n/)) {
    if (!line) continue;
    const event = JSON.parse(Buffer.from(line, "base64").toString("utf8"));
    if (event.type !== "com.intellij.ml.llm.chat.shared.ChatSessionUserPromptEvent" ||
        event.agentId?.id !== jetBrainsAgentId || !Number.isSafeInteger(event.id?.id)) continue;
    lastPrompt = { clientId: prefix + event.id.id, text: event.prompt };
    retained.add(lastPrompt.clientId);
  }
  const promptText = params.prompt.find((block) => block.type === "text")?.text ?? "";
  if (!lastPrompt || lastPrompt.text !== promptText) return;
  if (!sessionState.threadHasHistory && !sessionState.hasTurn) return lastPrompt.clientId;

  const client = agent.codexAcpClient;
  const codexClient = client.appServerClient;
  const threadId = params.sessionId;
  let beforeTurnId;
  let hasEarlierTurn = false;
  try {
    for await (const page of codexClient.threadTurnPages({
      threadId, limit: 50, sortDirection: "asc", itemsView: "summary"
    })) {
      for (const turn of page) {
        const ids = turn.items.filter((item) =>
          item.type === "userMessage" && item.clientId?.startsWith(prefix)
        ).map((item) => item.clientId);
        const hasRemovedPrompt = ids.some((id) => !retained.has(id));
        if ((beforeTurnId !== undefined || hasRemovedPrompt) && ids.some((id) => retained.has(id))) {
          throw new Error("PyCharm's rollback does not match a final segment of this Codex session");
        }
        if (hasRemovedPrompt && beforeTurnId === undefined) beforeTurnId = turn.id;
        if (beforeTurnId === undefined) hasEarlierTurn = true;
      }
    }
  } catch (error) {
    if (!isThreadNotMaterializedError(error)) throw error;
  }
  if (beforeTurnId === undefined) return lastPrompt.clientId;

  sessionState.rewinding = true;
  try {
    const result = await agent.runWithProcessCheck(() => rewindSession({ sessionId: threadId }, {
      codexClient,
      threadId,
      rewindable: sessionState.rewindable,
      isCodexTurnRunning: () => agent.isCodexTurnRunning(threadId),
      hasRunningSubagents: () => sessionState.subagents.hasOutstanding(),
      resolveCursorTurn: async () => ({ turnId: beforeTurnId }),
      assertSessionHeld: () => {
        signal?.throwIfAborted();
        if (agent.sessions.get(threadId) !== sessionState || agent.sessionIsClosing(threadId)) {
          throw sessionNotFoundRequestError(threadId);
        }
      },
      rewound: async () => { sessionState.hasTurn = hasEarlierTurn; }
    }), client);
    if (!result.rewound) {
      throw RequestError.invalidRequest(void 0, "Codex could not apply the PyCharm rollback: " + result.reason);
    }
    logger.log("Applied PyCharm chat rollback before the next prompt", { threadId, beforeTurnId });
  } catch (error) {
    logger.error("Could not apply the PyCharm chat rollback", error);
    throw error;
  } finally {
    await client.waitForSessionNotifications(threadId).catch(() => {});
    sessionState.rewinding = false;
  }
  return lastPrompt.clientId;
}
`;

function patchBridge(source) {
  source = replaceOnce(source, `    const sessionState = this.getSessionState(params.sessionId);
    const clearing = sessionState.promptSuggestions?.clear();`, `    const sessionState = this.getSessionState(params.sessionId);
    const jetBrainsPromptId = this.protocolVersion === 1 && insertion === void 0
      ? await syncJetBrainsChatHistory(this, sessionState, params, signal)
      : void 0;
    const clearing = sessionState.promptSuggestions?.clear();`);
  source = replaceOnce(source,
    "isInsertedUserMessage(event, params.sessionId, insertion?.clientUserMessageId ?? null)",
    "isInsertedUserMessage(event, params.sessionId, insertion?.clientUserMessageId ?? jetBrainsPromptId ?? null)");
  source = replaceOnce(source, `          insertion?.clientUserMessageId,
          activePrompt.interactionSignal`, `          insertion?.clientUserMessageId ?? jetBrainsPromptId,
          activePrompt.interactionSignal`);

  source = replaceOnce(source, `  return patch.hunks.map((hunk) => {
    const { oldText, newText } = hunkTexts(hunk.lines);
    return { type: "diff", oldText, newText, path: targetPath, _meta: { kind: "update" } };
  });`, String.raw`  if (!path.isAbsolute(change.path) || !patch.hunks.length) {
    throw new Error("A full preview needs a local file and a text patch");
  }
  const stat = fs.statSync(change.path);
  if (!stat.isFile() || stat.size > DIFF_PATCH_MAX_BYTES) {
    throw new Error("The file is unavailable for a full preview");
  }
  const oldText = new TextDecoder("utf-8", { fatal: true, ignoreBOM: true }).decode(fs.readFileSync(change.path));
  if (!fitsDiffLimit(oldText) || oldText.includes("\0")) {
    throw new Error("The original file cannot be shown in full");
  }
  const lines = oldText.match(/[^\n]*\n|[^\n]+$/g) ?? [];
  const updated = [];
  let cursor = 0;
  for (const hunk of patch.hunks) {
    const start = hunk.oldStart - 1;
    const end = start + hunk.oldLines;
    const fragment = hunkTexts(hunk.lines);
    if (!Number.isSafeInteger(start) || start < cursor || end > lines.length ||
        lines.slice(start, end).join("") !== fragment.oldText) {
      throw new Error("The patch does not match the current file");
    }
    updated.push(lines.slice(cursor, start).join(""), fragment.newText);
    cursor = end;
  }
  updated.push(lines.slice(cursor).join(""));
  const newText = updated.join("");
  if (!fitsDiffLimit(newText)) {
    throw new Error("The updated file cannot be shown in full");
  }
  return [{ type: "diff", oldText, newText, path: targetPath, _meta: { kind: "update" } }];`);

  source = replaceOnce(source, `  async handleFileChange(params) {
    const decisions = fileChangeDecisionOptions();
    try {`, `  async handleFileChange(params) {
    const decisions = fileChangeDecisionOptions().filter(({ option }) => option.kind !== "allow_always");
    try {
      const item = this.permissionContext.fileChange(params.threadId, params.itemId);
      if (item?.changes.length !== 1) {
        logger.log("File approval requires exactly one file per apply_patch call");
        return { decision: "cancel" };
      }
      const preview = createPatchContent(item.changes[0], this.renderer.capabilities.diffPatchFormat);
      if (preview.length !== 1) {
        logger.log("Cancelled file approval because a complete diff is unavailable");
        return { decision: "cancel" };
      }`);

  source = replaceOnce(source, `        toolCall: this.renderer.renderPermissionToolCall(FileChangeReporter.permission(
          params,
          this.permissionContext.fileChange(params.threadId, params.itemId)
        )),`, `        toolCall: this.renderer.renderPermissionToolCall({
          ...FileChangeReporter.permission(params, item),
          result: preview
        }),`);
  return source + "\n" + chatHistorySupport;
}

if (args.length === 1 && args[0] === '--print-acp-config') {
  const agent = {
    command: process.execPath,
    args: [launcherPath, ...(historyDir === null ? [] : ['--history-dir', historyDir])],
  };
  process.stdout.write(JSON.stringify({ agent_servers: { 'codex-full-diff': agent } }, null, 2) + '\n');
} else {
  const bridgeUrl = import.meta.resolve('@agentclientprotocol/codex-acp');
  process.argv.splice(1, process.argv.length - 1, fileURLToPath(bridgeUrl), ...args);

  registerHooks({
    load(url, context, nextLoad) {
      const loaded = nextLoad(url, context);
      if (url !== bridgeUrl) return loaded;
      return { ...loaded, source: patchBridge(Buffer.from(loaded.source).toString('utf8')) };
    },
  });

  await import(bridgeUrl);
}
