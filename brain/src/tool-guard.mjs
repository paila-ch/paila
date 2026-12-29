// Rules for the agy PreToolUse hook (tool-guard-hook.mjs) on PAILA's own phone.
//
// The Brain runs agy with --dangerously-skip-permissions, and run-brain.sh
// exports paila.env to every child, so one `cat paila.env` or `env` puts the
// tokens into the conversation. This catches such accidents. It is no security
// boundary: a shell command can be worded in endless ways. Using a secret
// without printing it is fine.
import fs from 'node:fs';
import path from 'node:path';

const SECRET_NAMES = [
  /^[\w-]*\.env(?:[.*].*)?$/, /^\.?credentials\.json$/, /^\.git-credentials$/, /^client_secret.*\.json$/,
  /^google-(?:account|oauth-client)\.json$/, /^(?:llm|telegram)\.json$/, /derbund.*session.*\.json$/,
  /oauth[-_]token/, /^oauth_creds.*\.json$/, /^id_[\w-]+$/, /\.(?:pem|jks|keystore)$/, /^environ$/,
];
const PUBLIC_NAMES = /\.env\.(?:example|sample|template)$|public\.pem$/;

/** Whether the path names a file that holds credentials. */
export function isSecretPath(file) {
  if (typeof file !== 'string' || !file) return false;
  const base = path.basename(file);
  return !PUBLIC_NAMES.test(base) && SECRET_NAMES.some((re) => re.test(base));
}

/** Index just past the `)` that closes a substitution whose body starts at `i`. */
function skipSubstitution(src, i) {
  let depth = 1;
  let quote = null;
  for (; i < src.length; i++) {
    const c = src[i];
    if (c === '\\' && quote !== "'") i++;
    else if (quote) { if (c === quote) quote = null; }
    else if (c === '"' || c === "'") quote = c;
    else if (c === '(') depth++;
    else if (c === ')' && --depth === 0) return i + 1;
  }
  return i;
}

/**
 * Split shell source into simple commands. Heredoc bodies and the insides of
 * `$(...)`, `<(...)` and backticks are dropped: their output is captured.
 * @returns {{words: string[], toFile: boolean, pipedTo: boolean}[]}
 */
export function parseCommands(src) {
  const commands = [];
  let words = [];
  let word = null;
  let toFile = false;
  let skipTarget = false;
  let heredocs = [];
  const endWord = () => {
    if (word !== null && !skipTarget) words.push(word);
    if (word !== null) skipTarget = false;
    word = null;
  };
  const endCommand = (pipedTo = false) => {
    endWord();
    if (words.length) commands.push({ words, toFile, pipedTo });
    words = [];
    toFile = false;
    skipTarget = false;
  };
  let i = 0;
  while (i < src.length) {
    const c = src[i];
    const rest = src.slice(i, i + 2);
    if (c === '\\') {
      if (src[i + 1] !== '\n') word = (word ?? '') + (src[i + 1] ?? '');
      i += 2;
    } else if (c === "'") {
      const end = src.indexOf("'", i + 1);
      const stop = end === -1 ? src.length : end;
      word = (word ?? '') + src.slice(i + 1, stop);
      i = stop + 1;
    } else if (c === '"') {
      word = word ?? '';
      for (i++; i < src.length && src[i] !== '"';) {
        if (src[i] === '\\') { word += src[i + 1] ?? ''; i += 2; }
        else if (src.startsWith('$(', i)) { i = skipSubstitution(src, i + 2); word += '$()'; }
        else word += src[i++];
      }
      i++;
    } else if (rest === '$(' || rest === '<(' || rest === '>(') {
      i = skipSubstitution(src, i + 2);
      word = (word ?? '') + '$()';
    } else if (c === '`') {
      const end = src.indexOf('`', i + 1);
      i = end === -1 ? src.length : end + 1;
      word = (word ?? '') + '$()';
    } else if (c === '#' && word === null) {
      while (i < src.length && src[i] !== '\n') i++;
    } else if (rest === '<<' && src[i + 2] !== '<') {
      endWord();
      const m = /^<<(-?)\s*(["']?)([\w.-]+)\2/.exec(src.slice(i, i + 80));
      if (m) heredocs.push({ dash: m[1] === '-', tag: m[3] });
      i += m ? m[0].length : 2;
    } else if (c === '>' || rest === '&>') {
      const fd = c === '>' && /^\d$/.test(word ?? '') ? word : '1';
      if (word === fd) word = null;
      endWord();
      i += rest === '&>' || rest === '>>' || rest === '>|' ? 2 : 1;
      if (rest === '&>' && src[i] === '>') i++;
      if (src[i] === '&') i++; // 2>&1 duplicates, it does not leave the transcript
      else if (fd === '1') toFile = !/^\s*\/dev\/(?:stdout|stderr|tty)\b/.test(src.slice(i, i + 20));
      skipTarget = true;
    } else if (c === '<') { // the input file counts as an argument
      endWord();
      i++;
    } else if (c === '\n') {
      endCommand();
      i++;
      for (const { dash, tag } of heredocs) {
        while (i < src.length) {
          const nl = src.indexOf('\n', i);
          const line = src.slice(i, nl === -1 ? src.length : nl);
          i = nl === -1 ? src.length : nl + 1;
          if ((dash ? line.replace(/^\t+/, '') : line) === tag) break;
        }
      }
      heredocs = [];
    } else if (rest === '&&' || rest === '||') {
      endCommand();
      i += 2;
    } else if (c === '|') {
      endCommand(true);
      i += rest === '|&' ? 2 : 1;
    } else if (c === ';' || c === '&' || c === '(' || c === ')') {
      endCommand();
      i++;
    } else if (/\s/.test(c)) {
      endWord();
      i++;
    } else {
      word = (word ?? '') + c;
      i++;
    }
  }
  endCommand();
  return commands;
}

const KEYWORDS = new Set(['do', 'then', 'else', 'if', 'while', 'until', 'elif', '{', '!', 'time']);
const WRAPPERS = new Set(['sudo', 'env', 'nohup', 'command', 'nice', 'timeout', 'stdbuf', 'ionice']);

/** Drop `do`, `VAR=x`, `sudo`, `timeout 20` and the like in front of a program. */
function unwrap(words) {
  let i = 0;
  let wrapped = false;
  for (; i < words.length; i++) {
    const w = words[i];
    if (WRAPPERS.has(path.basename(w))) wrapped = true;
    else if (!KEYWORDS.has(w) && !/^\w+=/.test(w) && !(wrapped && /^(?:-|\d+[smh]?$)/.test(w))) break;
  }
  return words.slice(i);
}

const PRINTERS = new Set(['cat', 'less', 'more', 'head', 'tail', 'bat', 'nl', 'tac', 'strings', 'xxd', 'od', 'hexdump', 'base64', 'cut', 'sort', 'jq']);
const FILTERS = new Set(['grep', 'egrep', 'fgrep', 'rg', 'sed', 'awk']);
const shortFlag = (args, letters) => args.some(a => new RegExp(`^-[A-Za-z]*[${letters}]`).test(a));

/** Whether this command's output keeps names or counts but no values. */
function hidesValues(words) {
  const [prog, ...args] = words;
  const name = path.basename(prog || '');
  if (['wc', 'md5sum', 'sha256sum', 'sha1sum'].includes(name)) return true;
  if (name === 'cut') return /(?:^| )-d ?= .*-f ?1(?: |$)/.test(`${args.join(' ')} `);
  if (['grep', 'egrep', 'fgrep', 'rg'].includes(name)) {
    if (shortFlag(args, 'cqlL') || args.some(a => /^--(?:count|quiet|files-with)/.test(a))) return true;
    // `grep -o '^KEY='` prints the name; `grep -o 'KEY=.*'` prints the value.
    return shortFlag(args, 'o') && args.some(a => /^\^[\w|^()[\]*+?\\-]+=?$/.test(a) || /^[\w^(][\w|^()[\]*+?\\-]*=$/.test(a));
  }
  if (name === 'sed') return shortFlag(args, 'i') || args.some(a => /=\.[*+]/.test(a) || /=\)\.[*+]/.test(a));
  if (name === 'awk') return args.some(a => /^-F=?=?$/.test(a)) && args.some(a => /print \$1\s*\}/.test(a));
  return false;
}

const REASONS = {
  'secret-read': 'This would print a file with PAILA credentials into the conversation. Use the value without showing it, or list only the names: grep -oE "^[A-Z_]+=" paila.env',
  'env-dump': 'This would print environment variables that hold PAILA credentials. Name the single harmless variable you need instead.',
};
const finding = (rule, detail) => ({ rule, reason: REASONS[rule], detail });
const SECRET_VAR = /TOKEN|SECRET|PASSWORD|API_KEY|_KEY$|_PIN$/;

/** Whether the command prints the whole environment, or one secret variable. */
function dumpsEnv(raw, words) {
  const name = path.basename(words[0] || '');
  const args = words.slice(1);
  if (name === 'printenv') return args.length === 0 || args.some((a) => SECRET_VAR.test(a));
  if (name === 'export' || name === 'declare') return args.length > 0 && args.every((a) => /^-[px]+$/.test(a));
  if (name === 'set') return args.length === 0;
  if (name === 'echo' || name === 'printf') {
    return args.some((a) => [...a.matchAll(/\$\{?(\w+)/g)].some((m) => SECRET_VAR.test(m[1])));
  }
  // `env` with nothing left to run prints everything.
  return words.length === 0 && raw.some((w) => path.basename(w) === 'env');
}

const READERS = new Set([...PRINTERS, ...FILTERS]);
const PASS_THROUGH = new Set(['tee', 'tr', 'xargs', 'uniq', 'column']);

/** Whether the value is masked, stored or consumed before the pipeline ends. */
function staysHidden(commands, from) {
  for (let k = from; k < commands.length; k++) {
    const stage = unwrap(commands[k].words);
    const name = path.basename(stage[0] || '');
    if (commands[k].toFile || hidesValues(stage)) return true;
    // A program that consumes the value (node, curl) does not echo it.
    if (k > from && !READERS.has(name) && !PASS_THROUGH.has(name)) return true;
    if (!commands[k].pipedTo) return false;
  }
  return false;
}

/** The first rule the shell source breaks, or null. */
export function checkShell(src, depth = 0) {
  const commands = parseCommands(src);
  for (let n = 0; n < commands.length; n++) {
    const raw = commands[n].words;
    const words = unwrap(raw);
    const name = path.basename(words[0] || '');
    const args = words.slice(1);
    if (depth < 3 && ['bash', 'sh', 'zsh'].includes(name)) {
      const c = args.findIndex((a) => /^-[a-z]*c$/.test(a));
      const hit = c !== -1 && args[c + 1] && !commands[n].toFile && checkShell(args[c + 1], depth + 1);
      if (hit) return hit;
    }
    if (dumpsEnv(raw, words)) {
      if (!staysHidden(commands, n)) return finding('env-dump', name || 'env');
      continue;
    }
    if (!READERS.has(name)) continue;
    // The first plain argument of grep/sed/awk/jq is a pattern, not a file.
    const plain = args.filter((a) => !a.startsWith('-'));
    const files = FILTERS.has(name) || name === 'jq' ? plain.slice(1) : plain;
    const secret = files.find(isSecretPath);
    if (secret && !staysHidden(commands, n)) return finding('secret-read', `${name} ${path.basename(secret)}`);
  }
  return null;
}

/** Check one agy PreToolUse payload: `{toolCall: {name, args}}`. */
export function checkToolCall(payload) {
  const { name, args } = payload?.toolCall ?? {};
  if (name === 'run_command' && typeof args?.CommandLine === 'string') return checkShell(args.CommandLine);
  if (name === 'read_file' && isSecretPath(args?.Path)) return finding('secret-read', `read_file ${path.basename(args.Path)}`);
  return null;
}

const HOOK_NAME = 'paila-tool-guard';
const isObj = (v) => Boolean(v) && typeof v === 'object' && !Array.isArray(v);
const shQuote = (s) => `'${String(s).replaceAll("'", "'\\''")}'`;

/**
 * Add the guard to agy's global hooks.json. Other hooks stay, and so does
 * `enabled: false` on ours. Throws on a file it cannot parse: it may hold the
 * user's own hooks.
 * @returns {boolean} whether the file changed
 */
export function registerToolGuard({ hooksPath, hookScript, nodeBin = process.execPath }) {
  if (!fs.existsSync(hookScript)) return false;
  const raw = fs.existsSync(hooksPath) ? fs.readFileSync(hooksPath, 'utf8').trim() : '';
  const doc = raw ? JSON.parse(raw) : {};
  if (!isObj(doc)) throw new Error('hooks.json is not a JSON object');
  const command = `${shQuote(nodeBin)} ${shQuote(hookScript)}`;
  const events = [{ matcher: '^(run_command|read_file)$', hooks: [{ type: 'command', command, timeout: 10 }] }];
  const current = isObj(doc[HOOK_NAME]) ? doc[HOOK_NAME] : {};
  if (JSON.stringify(current.PreToolUse) === JSON.stringify(events)) return false;
  doc[HOOK_NAME] = { ...current, PreToolUse: events };
  fs.mkdirSync(path.dirname(hooksPath), { recursive: true, mode: 0o700 });
  const tmp = `${hooksPath}.tmp.${process.pid}`;
  fs.writeFileSync(tmp, `${JSON.stringify(doc, null, 2)}\n`, { encoding: 'utf8', mode: 0o600 });
  fs.renameSync(tmp, hooksPath);
  return true;
}
