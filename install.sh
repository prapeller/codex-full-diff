#!/usr/bin/env bash
set -euo pipefail

launcher_args=(--print-acp-config)
if (( $# != 0 )); then
  if (( $# != 2 )) || [[ $1 != --history-dir || $2 != /* || ! -d $2 ]]; then
    printf 'Usage: %s [--history-dir /absolute/path/to/aia-task-history]\n' "$0" >&2
    exit 2
  fi
  launcher_args+=(--history-dir "$2")
fi

node_command="${CODEX_FULL_DIFF_NODE:-node}"
if ! node_bin="$("$node_command" -e 'if (+process.versions.node.split(".")[0] < 24) process.exit(1); console.log(process.execPath)')"; then
  printf 'Codex Full Diff needs Node.js 24 or newer. Set CODEX_FULL_DIFF_NODE to its executable if needed.\n' >&2
  exit 1
fi
export PATH="${node_bin%/*}:$PATH"
command -v npm >/dev/null || { printf 'npm is required.\n' >&2; exit 1; }

installer="$("$node_bin" -p 'require("node:fs").realpathSync(process.argv[1])' -- "${BASH_SOURCE[0]}")"
source_dir="${installer%/*}"
install_root="${CODEX_FULL_DIFF_INSTALL_ROOT:-${XDG_DATA_HOME:-$HOME/.local/share}/codex-full-diff}"
config_path="${CODEX_FULL_DIFF_ACP_CONFIG:-$HOME/.jetbrains/acp.json}"
release_key="$("$node_bin" --input-type=module - "$source_dir" <<'NODE'
import { createHash } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';

const source = process.argv[2];
const hash = createHash('sha256');
for (const file of ['package.json', 'npm-shrinkwrap.json', 'codex-full-diff.mjs']) {
  const contents = readFileSync(join(source, file));
  hash.update(String(contents.length) + ':').update(contents);
}
console.log(hash.digest('hex').slice(0, 20));
NODE
)"
install_dir="$install_root/$release_key"
launcher="$install_dir/codex-full-diff.mjs"

if [[ ! -f $launcher ]]; then
  mkdir -p -- "$install_root"
  stage="$(mktemp -d "$install_root/.install.XXXXXXXX")"
  trap 'rm -rf -- "$stage"' EXIT
  cp -- "$source_dir/package.json" "$source_dir/npm-shrinkwrap.json" "$source_dir/codex-full-diff.mjs" "$stage/"
  (cd -- "$stage" && npm ci --ignore-scripts --no-audit --no-fund)
  "$node_bin" "$stage/codex-full-diff.mjs" --version >/dev/null
  "$node_bin" --input-type=module -e '
    import { renameSync } from "node:fs";
    try {
      renameSync(process.argv[1], process.argv[2]);
    } catch (error) {
      if (error.code !== "EEXIST" && error.code !== "ENOTEMPTY") throw error;
    }
  ' -- "$stage" "$install_dir"
fi

"$node_bin" "$launcher" --version >/dev/null
generated="$("$node_bin" "$launcher" "${launcher_args[@]}")"

"$node_bin" --input-type=module - "$config_path" "$generated" <<'NODE'
import { randomUUID } from 'node:crypto';
import { closeSync, existsSync, mkdirSync, openSync, readFileSync, realpathSync, renameSync, rmSync, writeFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';

const [requestedPath, generated] = process.argv.slice(2);
const target = existsSync(requestedPath) ? realpathSync(requestedPath) : resolve(requestedPath);
const configDir = dirname(target);
mkdirSync(configDir, { recursive: true });

const lock = join(configDir, '.codex-full-diff-install.lock');
const descriptor = openSync(lock, 'wx', 0o600);
const temporary = join(configDir, '.codex-full-diff-' + randomUUID() + '.tmp');
try {
  const original = existsSync(target) ? readFileSync(target, 'utf8') : null;
  const config = original === null ? {} : JSON.parse(original);
  const isObject = (value) => value !== null && typeof value === 'object' && !Array.isArray(value);
  if (!isObject(config) || (config.agent_servers !== undefined && !isObject(config.agent_servers))) {
    throw new Error('Expected an ACP configuration object in ' + target);
  }
  config.agent_servers ??= {};
  const name = 'codex-full-diff';
  const previous = config.agent_servers[name];
  if (previous !== undefined && !isObject(previous)) {
    throw new Error('Expected an agent object for ' + name + ' in ' + target);
  }
  const next = JSON.parse(generated).agent_servers[name];
  if (!next.args.includes('--history-dir')) {
    const previousArgs = Array.isArray(previous?.args) ? previous.args : [];
    const index = previousArgs.indexOf('--history-dir');
    if (index >= 0 && typeof previousArgs[index + 1] === 'string') {
      next.args.push('--history-dir', previousArgs[index + 1]);
    }
  }
  config.agent_servers[name] = { ...previous, ...next };
  const updated = JSON.stringify(config, null, 2) + '\n';
  if (updated !== original) {
    writeFileSync(temporary, updated, { mode: 0o600, flag: 'wx' });
    const current = existsSync(target) ? readFileSync(target, 'utf8') : null;
    if (current !== original) throw new Error('ACP configuration changed during installation. Run the installer again.');
    renameSync(temporary, target);
  }
  console.log('Registered codex-full-diff in ' + target);
} finally {
  closeSync(descriptor);
  rmSync(temporary, { force: true });
  rmSync(lock, { force: true });
}
NODE

printf 'Open a new PyCharm AI Chat and select codex-full-diff.\n'
