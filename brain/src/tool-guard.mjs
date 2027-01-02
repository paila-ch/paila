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
  /^paila-recovery.*\.(?:key|txt)$/,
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
 * `$(...)`, `<(...)` and backticks leave the words, since their output is
 * captured; `captured` keeps their source for commands that print it again.
 * @returns {{words: string[], inputs: string[], captured: string[], toFile: boolean, pipedTo: boolean}[]}
 */
export function parseCommands(src) {
  const commands = [];
  let words = [];
  let inputs = [];
  let captured = [];
  let word = null;
  let toFile = false;
  let target = 'word';
  let heredocs = [];
  const substitute = (start) => {
    const end = skipSubstitution(src, start);
    captured.push(src.slice(start, end - 1));
    word = (word ?? '') + '$()';
    return end;
  };
  const endWord = () => {
    if (word !== null) {
      if (target === 'input') inputs.push(word);
      else if (target === 'word') words.push(word);
      target = 'word';
    }
    word = null;
  };
  const endCommand = (pipedTo = false) => {
    endWord();
    if (words.length) commands.push({ words, inputs, captured, toFile, pipedTo });
    words = [];
    inputs = [];
    captured = [];
    toFile = false;
    target = 'word';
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
        else if (src.startsWith('$(', i)) i = substitute(i + 2);
        else word += src[i++];
      }
      i++;
    } else if (rest === '$(' || rest === '<(' || rest === '>(') {
      i = substitute(i + 2);
    } else if (c === '`') {
      const end = src.indexOf('`', i + 1);
      captured.push(src.slice(i + 1, end === -1 ? src.length : end));
      i = end === -1 ? src.length : end + 1;
      word = (word ?? '') + '$()';
    } else if (c === '#' && word === null) {
      while (i < src.length && src[i] !== '\n') i++;
    } else if (rest === '<<' && src[i + 2] === '<') {
      endWord();
      i += 3;
      target = 'skip';
    } else if (rest === '<<') {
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
      target = 'skip';
    } else if (c === '<') {
      if (/^\d$/.test(word ?? '')) word = null;
      endWord();
      i++;
      if (src[i] === '&') { i++; target = 'skip'; }
      else { if (src[i] === '>') i++; target = 'input'; }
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

const KEYWORDS = new Set(['do', 'then', 'else', 'if', 'while', 'until', 'elif', '{', '!']);
const WRAPPERS = new Set(['time', 'xargs', 'sudo', 'env', 'nohup', 'command', 'nice', 'timeout', 'stdbuf', 'ionice']);
const WRAPPER_VALUE_FLAGS = {
  sudo: new Set(['-u', '-g', '-C', '-h', '-p', '-U', '--user', '--group', '--chdir']),
  env: new Set(['-u', '-C', '--unset', '--chdir']),
  timeout: new Set(['-k', '-s', '--kill-after', '--signal']),
  nice: new Set(['-n', '--adjustment']),
  stdbuf: new Set(['-i', '-o', '-e', '--input', '--output', '--error']),
  xargs: new Set(['-I', '-n', '-P', '-L', '-d', '-s', '-a', '-E']),
  ionice: new Set(['-c', '-n', '--class', '--classdata']),
};

/** Drop `do`, `VAR=x`, `sudo`, `timeout 20` and the like in front of a program. */
function unwrap(words) {
  let i = 0;
  let wrapper = null;
  for (; i < words.length; i++) {
    const w = words[i];
    const base = path.basename(w);
    if (base === 'command' && words[i + 1] && /^-[A-Za-z]*[vV]/.test(words[i + 1])) break;
    if (WRAPPERS.has(base)) wrapper = base;
    else if (WRAPPER_VALUE_FLAGS[wrapper]?.has(w)) i++;
    else if (!KEYWORDS.has(w) && !/^\w+=/.test(w) && !(wrapper && /^(?:-|\d+(?:\.\d+)?[smhd]?$)/.test(w))) break;
  }
  return words.slice(i);
}

const PRINTERS = new Set(['cat', 'less', 'more', 'head', 'tail', 'bat', 'nl', 'tac', 'strings', 'xxd', 'od', 'hexdump', 'base64', 'cut', 'sort', 'jq', 'diff']);
const FILTERS = new Set(['grep', 'egrep', 'fgrep', 'rg', 'sed', 'awk']);
const FILTER_VALUE_FLAGS = {
  grep: new Set(['-e', '-f', '-m', '-A', '-B', '-C', '--regexp', '--file', '--max-count', '--after-context', '--before-context', '--context', '--include', '--exclude', '--exclude-dir']),
  rg: new Set(['-e', '-f', '-m', '-A', '-B', '-C', '-g', '-t', '-T', '--regexp', '--file', '--max-count', '--after-context', '--before-context', '--context', '--glob', '--type', '--type-not']),
  sed: new Set(['-e', '-f', '--expression', '--file']),
  awk: new Set(['-f', '-F', '-v', '--file', '--field-separator', '--assign']),
  jq: new Set(['-f', '--from-file', '--indent']),
};
const FILTER_SHORT_VAL = { grep: /[efmABC]/, rg: /[efmABCgtT]/, sed: /[ef]/, awk: /[fFv]/, jq: /[f]/ };
const LONG_PATTERN = /^--(regexp|expression|file|from-file)(?:=(.*))?$/;

/**
 * Whether one of the short flags `letters` is set. Letters in `valued` take a
 * value, so `-eTOKEN` is a pattern and not a bundle of flags.
 */
function shortFlag(args, letters, valued = null) {
  for (let j = 0; j < args.length && args[j] !== '--'; j++) {
    const bundle = /^-([A-Za-z]+)/.exec(args[j])?.[1] ?? '';
    const at = valued ? bundle.search(valued) : -1;
    if ([...(at === -1 ? bundle : bundle.slice(0, at))].some((ch) => letters.includes(ch))) return true;
    if ((at !== -1 && at === args[j].length - 2) || /^--(?:regexp|expression|file)$/.test(args[j])) j++;
  }
  return false;
}

/** Split a reader's arguments into its patterns ('' for one kept in a file) and its input files. */
function splitArgs(name, args) {
  if (!FILTERS.has(name) && name !== 'jq') {
    const dash = args.indexOf('--');
    const flags = dash === -1 ? args : args.slice(0, dash);
    return { patterns: [], files: [...flags.filter((a) => !a.startsWith('-')), ...(dash === -1 ? [] : args.slice(dash + 1))] };
  }
  const key = name === 'egrep' || name === 'fgrep' ? 'grep' : name;
  const files = [];
  const patterns = [];
  for (let j = 0; j < args.length; j++) {
    const a = args[j];
    if (a === '--') { files.push(...args.slice(j + 1)); break; }
    if (!a.startsWith('-') || a === '-') { files.push(a); continue; }
    const long = LONG_PATTERN.exec(a);
    if (long) {
      const value = long[2] ?? args[++j] ?? '';
      patterns.push(long[1].endsWith('file') ? '' : value);
    } else if (key === 'jq' && /^--(?:arg|argjson|slurpfile|rawfile)$/.test(a)) j += 2;
    else if (FILTER_VALUE_FLAGS[key].has(a) && a.startsWith('--')) j++;
    else if (a[1] !== '-') {
      const at = a.slice(1).search(FILTER_SHORT_VAL[key]);
      if (at === -1) continue;
      const value = a.slice(at + 2) || (args[++j] ?? '');
      if (a[at + 1] === 'e') patterns.push(value);
      else if (a[at + 1] === 'f') patterns.push('');
    }
  }
  if (!patterns.length && files.length) patterns.push(files.shift());
  return { patterns, files };
}

/** Whether a sed script cuts the value off and does not put it back with `&` or `\2`. */
function sedMasks(script) {
  const m = /(?:^|[\s;\d$,/])s([^\s\\\w])(?:(?!\1).)*=\\?\)?\.[*+](?:(?!\1).)*\1((?:(?!\1).)*)\1/.exec(script);
  return Boolean(m) && !/&|\\[02-9]/.test(m[2]);
}

/** Whether this command's output keeps names or counts but no values. */
function hidesValues(words) {
  const [prog, ...args] = words;
  const name = path.basename(prog || '');
  if (['wc', 'md5sum', 'sha256sum', 'sha1sum'].includes(name)) return true;
  if (name === 'cut') {
    const joined = ` ${args.join(' ')} `;
    return / -d ?= /.test(joined) && / -f ?1 /.test(joined);
  }
  if (['grep', 'egrep', 'fgrep', 'rg'].includes(name)) {
    if (shortFlag(args, 'cqlL', FILTER_SHORT_VAL.grep) || args.some(a => /^--(?:count|quiet|files-with)/.test(a))) return true;
    // `grep -o '^KEY='` prints the name; `grep -o 'KEY=.*'` prints the value.
    const { patterns } = splitArgs(name, args);
    return shortFlag(args, 'o', FILTER_SHORT_VAL.grep) && patterns.length > 0 && patterns.every(a => /^\^[\w|^()[\]*+?\\-]+=?$/.test(a) || /^[\w^(][\w|^()[\]*+?\\-]*=$/.test(a));
  }
  if (name === 'sed') {
    return shortFlag(args, 'i', FILTER_SHORT_VAL.sed) || args.some(a => /^--in-place(?:=|$)/.test(a))
      || splitArgs(name, args).patterns.some(sedMasks);
  }
  if (name === 'awk') {
    return args.some((a, idx) => a === '-F=' || (a === '-F' && args[idx + 1] === '='))
      && args.some(a => /print \$1\s*;?\s*\}/.test(a) && !/\$[02-9]|\$NF/.test(a));
  }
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
  if (name === 'printenv') {
    return args.every((a) => a === '-0' || a === '--null') || args.some((a) => SECRET_VAR.test(a));
  }
  if (name === 'export' || name === 'declare') {
    return args.every((a) => /^-[px]+$/.test(a))
      || (name === 'declare' && shortFlag(args, 'p') && args.some((a) => SECRET_VAR.test(a)));
  }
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
    // A program that consumes the value (node, curl) does not echo it; a bare `xargs` (no name left) does.
    if (k > from && name && !READERS.has(name) && !PASS_THROUGH.has(name)) return true;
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
      const hit = c !== -1 && args[c + 1] && !staysHidden(commands, n) && checkShell(args[c + 1], depth + 1);
      if (hit) return hit;
    }
    // Printing a captured value shows it after all.
    if (depth < 3 && ['echo', 'printf'].includes(name) && !staysHidden(commands, n)) {
      const hit = commands[n].captured.map((c) => checkShell(c, depth + 1)).find(Boolean);
      if (hit) return hit;
    }
    if (dumpsEnv(raw, words)) {
      if (!staysHidden(commands, n)) return finding('env-dump', name || 'env');
      continue;
    }
    const isReader = READERS.has(name);
    if (!isReader && !PASS_THROUGH.has(name)) continue;
    const files = isReader ? [...splitArgs(name, args).files, ...commands[n].inputs] : commands[n].inputs;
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

function guardEvents(hookScript, nodeBin) {
  const command = `${shQuote(nodeBin)} ${shQuote(hookScript)}`;
  return [{ matcher: '^(run_command|read_file)$', hooks: [{ type: 'command', command, timeout: 10 }] }];
}

/** Whether agy's hooks.json runs exactly our guard and nobody switched it off. */
export function isToolGuardActive({ hooksPath, hookScript, nodeBin = process.execPath }) {
  try {
    const entry = JSON.parse(fs.readFileSync(hooksPath, 'utf8'))?.[HOOK_NAME];
    return isObj(entry) && entry.enabled !== false
      && JSON.stringify(entry.PreToolUse) === JSON.stringify(guardEvents(hookScript, nodeBin));
  } catch {
    return false;
  }
}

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
  const events = guardEvents(hookScript, nodeBin);
  const current = isObj(doc[HOOK_NAME]) ? doc[HOOK_NAME] : {};
  if (JSON.stringify(current.PreToolUse) === JSON.stringify(events)) return false;
  doc[HOOK_NAME] = { ...current, PreToolUse: events };
  fs.mkdirSync(path.dirname(hooksPath), { recursive: true, mode: 0o700 });
  const tmp = `${hooksPath}.tmp.${process.pid}`;
  try {
    fs.writeFileSync(tmp, `${JSON.stringify(doc, null, 2)}\n`, { encoding: 'utf8', mode: 0o600 });
    fs.renameSync(tmp, hooksPath);
  } catch (err) {
    try { fs.unlinkSync(tmp); } catch { /* ignore */ }
    throw err;
  }
  return true;
}
