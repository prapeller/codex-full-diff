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
const jetBrainsAgentId = process.env.CODEX_FULL_DIFF_AGENT_ID || "acp.codex-full-diff";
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

const fileReferencesSupport = String.raw`
import { statSync as statReferenceFile } from "node:fs";
import {
  isAbsolute as isReferencePathAbsolute,
  relative as relativeReferencePath,
  resolve as resolveReferencePath,
  sep as referencePathSeparator
} from "node:path";
import { fileURLToPath as referenceFileURLToPath } from "node:url";

const jetBrainsMarkdownLink = /(?<![!\\])\[(?:\\.|[^\]\\\r\n])+\]\((?:<((?:\\.|[^>\\\r\n])+)>|((?:\\.|[^\s()\\])+))\)/;
const jetBrainsMarkdownLinkAt = new RegExp(jetBrainsMarkdownLink.source, "y");

function readJetBrainsMarkdownLink(text, index) {
  jetBrainsMarkdownLinkAt.lastIndex = index;
  const match = jetBrainsMarkdownLinkAt.exec(text);
  if (match) return match;

  // A local link can straddle deltas. Only hold back the current line.
  const remaining = text.slice(index, index + MAX_CITATION_LENGTH);
  if (remaining.length < text.length - index || /[\r\n]/.test(remaining)) return null;
  const bracket = remaining.indexOf("]");
  if (bracket < 0 || bracket === remaining.length - 1) return "partial";
  return remaining[bracket + 1] === "(" && !remaining.includes(")", bracket + 2) ? "partial" : null;
}

function jetBrainsFileLocation(destination, cwd) {
  const target = destination.replace(/\\([\\()<>])/g, "$1");
  const suffix = /(?::(\d+)(?::\d+)?|#L(\d+)(?:-L\d+)?)$/.exec(target);
  const line = Number(suffix?.[1] ?? suffix?.[2]);
  const file = suffix ? target.slice(0, suffix.index) : target;
  if (!file || /^(?:#|\/\/|\\\\)/.test(file)) return null;

  try {
    let absolutePath;
    if (file.startsWith("file:")) {
      const uri = new URL(file);
      if (uri.hostname && uri.hostname !== "localhost") return null;
      absolutePath = referenceFileURLToPath(uri);
    } else {
      if (!isReferencePathAbsolute(file) && /^[A-Za-z][\w+.-]*:/.test(file)) return null;
      absolutePath = resolveReferencePath(cwd, decodeURIComponent(file));
    }
    if (!statReferenceFile(absolutePath, { throwIfNoEntry: false })?.isFile()) return null;
    const location = { path: absolutePath };
    if (Number.isInteger(line) && line > 0 && line <= 4294967295) location.line = line;
    return location;
  } catch {
    // Unavailable files and malformed destinations do not interrupt the chat.
    return null;
  }
}

function jetBrainsPathLabel(location, projectRoot) {
  const relative = relativeReferencePath(projectRoot, location.path);
  const inProject = relative && relative !== ".." &&
    !relative.startsWith(".." + referencePathSeparator) && !isReferencePathAbsolute(relative);
  const path = inProject ? relative.split(referencePathSeparator).join("/") : location.path;
  const label = location.line === undefined ? path : path + ":" + location.line;
  const ticks = label.match(/\x60+/g) ?? [];
  if (ticks.length === 0) return "\x60" + label + "\x60";
  const fence = "\x60".repeat(1 + Math.max(...ticks.map((run) => run.length)));
  return fence + " " + label + " " + fence;
}

function renderJetBrainsAnswer(text, cwd, projectRoot) {
  const stream = new FileCitationStream();
  stream.jetBrainsProjectRoot = projectRoot;
  return stream.push(text, cwd) + stream.flush();
}

function jetBrainsFileReferenceUpdate(item, cwd) {
  const links = renderFileCitations(item.text, cwd)
    .replace(/(?<!\x60)(\x60+)(?!\x60)[\s\S]*?(?<!\x60)\1(?!\x60)/g, "");
  const locations = new Map();
  for (const [, angleTarget, bareTarget] of links.matchAll(new RegExp(jetBrainsMarkdownLink.source, "g"))) {
    const location = jetBrainsFileLocation(angleTarget ?? bareTarget, cwd);
    if (location && locations.get(location.path)?.line === undefined) {
      locations.set(location.path, location);
    }
  }

  if (locations.size === 0) return null;
  return {
    sessionUpdate: "tool_call",
    toolCallId: "file-references-" + item.id,
    title: "Files referenced in the answer",
    kind: "read",
    status: "completed",
    locations: [...locations.values()]
  };
}
`;

function patchBridge(source) {
  source = replaceOnce(source, `      const before = index > 0 ? text[index - 1] : this.previous;`, `      const before = index > 0 ? text[index - 1] : this.previous;
      if (this.jetBrainsProjectRoot !== void 0 && this.codeRun === 0 &&
          char === "[" && before !== "!" && before !== "\\\\") {
        const match = readJetBrainsMarkdownLink(text, index);
        if (match === "partial") break;
        if (match !== null) {
          const location = jetBrainsFileLocation(match[1] ?? match[2], cwd);
          output2 += location ? jetBrainsPathLabel(location, this.jetBrainsProjectRoot) : match[0];
          index += match[0].length;
          continue;
        }
      }`);
  source = replaceOnce(source, `        output2 += markdownFileLink(citation.path, cwd);`, `        const location = this.jetBrainsProjectRoot === void 0 ? null : jetBrainsFileLocation(citation.path, cwd);
        output2 += location ? jetBrainsPathLabel(location, this.jetBrainsProjectRoot) : markdownFileLink(citation.path, cwd);`);
  source = replaceOnce(source, `      citations = new FileCitationStream();
      streams.agentMessageCitations.set(event.itemId, citations);`, `      citations = new FileCitationStream();
      if (this.session.protocolVersion === 1) citations.jetBrainsProjectRoot = this.sessionState.cwd;
      streams.agentMessageCitations.set(event.itemId, citations);`);
  source = replaceOnce(source, `    const text = citations ? citations.flush() : renderFileCitations(item.text, this.workingDirectory(threadId));`, `    const renderText = this.session.protocolVersion === 1 ? renderJetBrainsAnswer : renderFileCitations;
    const text = citations ? citations.flush() : renderText(item.text, this.workingDirectory(threadId), this.sessionState.cwd);`);
  source = replaceOnce(source, `          content: { type: "text", text: renderFileCitations(item.text, sessionState.cwd) },`, `          content: { type: "text", text: (this.protocolVersion === 1 ? renderJetBrainsAnswer : renderFileCitations)(item.text, sessionState.cwd, sessionState.cwd) },`);
  source = replaceOnce(source, `    if (updateEvent) {
      await this.publishUpdate(updateEvent, this.subagents.notificationSessionId(notification));
    }
    if (finishTerminal) {`, `    if (updateEvent) {
      await this.publishUpdate(updateEvent, this.subagents.notificationSessionId(notification));
    }
    if (this.session.protocolVersion === 1 && notification.method === "item/completed" &&
        notification.params.item.type === "agentMessage") {
      const references = jetBrainsFileReferenceUpdate(notification.params.item, this.workingDirectory(threadId));
      if (references) await this.publishUpdate(references, this.subagents.notificationSessionId(notification));
    }
    if (finishTerminal) {`);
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
  return source + "\n" + chatHistorySupport + fileReferencesSupport;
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
