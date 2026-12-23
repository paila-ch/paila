#!/usr/bin/env node
import { PailaMcpClient } from './mcp-client.mjs';

const USAGE = `PAILA Bridge CLI
Usage:
  node bridge-client/src/cli.mjs health
  node bridge-client/src/cli.mjs tools
  node bridge-client/src/cli.mjs call <toolName> [jsonArgs] [--source trusted|untrusted] [--approval-id <id>] [--approval-token <tok>]
      (without --source trusted, the bridge treats the call as untrusted and Tier 1 tools need approval)
  node bridge-client/src/cli.mjs approvals
  node bridge-client/src/cli.mjs approve <approvalId>
  node bridge-client/src/cli.mjs deny <approvalId>

Env:
  PAILA_BRIDGE_URL     (default http://127.0.0.1:8765)
  PAILA_BRIDGE_TOKEN   (Bearer token for /mcp)
  PAILA_OWNER_TOKEN    (Owner token for /approvals/decide)`;

const BOOLEAN_FLAGS = new Set(['help']);

function parseFlags(args) {
  const positional = [];
  const flags = {};
  for (let i = 0; i < args.length; i++) {
    const a = args[i];
    if (a.startsWith('--')) {
      const eqIdx = a.indexOf('=');
      if (eqIdx > 2) {
        flags[a.slice(2, eqIdx)] = a.slice(eqIdx + 1);
        continue;
      }
      const key = a.slice(2);
      if (BOOLEAN_FLAGS.has(key)) {
        flags[key] = true;
        continue;
      }
      const val = args[i + 1];
      if (val === undefined || val.startsWith('--')) {
        flags[key] = true;
      } else {
        flags[key] = val;
        i++;
      }
    } else {
      positional.push(a);
    }
  }
  return { positional, flags };
}

async function main() {
  const { positional, flags } = parseFlags(process.argv.slice(2));
  const cmd = positional[0];
  if (!cmd || cmd === 'help' || flags.help) {
    console.log(USAGE);
    process.exit(0);
  }

  const client = new PailaMcpClient({
    baseUrl: process.env.PAILA_BRIDGE_URL || 'http://127.0.0.1:8765',
    bridgeToken: process.env.PAILA_BRIDGE_TOKEN || '',
    ownerToken: process.env.PAILA_OWNER_TOKEN || '',
  });

  switch (cmd) {
    case 'health':
      console.log(JSON.stringify(await client.health(), null, 2));
      break;
    case 'tools':
      console.log(JSON.stringify(await client.listTools(), null, 2));
      break;
    case 'call': {
      const toolName = positional[1];
      if (!toolName) {
        console.error('Missing toolName');
        process.exit(2);
      }
      const rawArgs = positional[2] ? JSON.parse(positional[2]) : {};
      if (!rawArgs || typeof rawArgs !== 'object' || Array.isArray(rawArgs)) {
        throw new Error('jsonArgs must be a JSON object');
      }
      const meta = {};
      if (flags.source) meta.source = String(flags.source);
      if (flags['approval-id']) meta.approvalId = String(flags['approval-id']);
      if (flags['approval-token']) meta.approvalToken = String(flags['approval-token']);
      const res = await client.callTool(toolName, rawArgs, meta);
      console.log(JSON.stringify(res, null, 2));
      process.exitCode = res.ok ? 0 : 1;
      break;
    }
    case 'approvals':
      console.log(JSON.stringify(await client.listApprovals(), null, 2));
      break;
    case 'approve':
    case 'deny': {
      const id = positional[1];
      if (!id) {
        console.error('Missing approvalId');
        process.exit(2);
      }
      const res = await client.decideApproval(id, cmd === 'approve');
      console.log(JSON.stringify(res, null, 2));
      break;
    }
    default:
      console.error(`Unknown command: ${cmd}\n${USAGE}`);
      process.exit(2);
  }
}

main().catch((err) => {
  console.error(`[paila-bridge-cli] ${err.message}`);
  process.exit(1);
});
