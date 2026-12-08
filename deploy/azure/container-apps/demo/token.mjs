// Makes an MCP access token for the demo user, so a Claude session (or any
// MCP client) can run the demo through the venue's /mcp endpoint.
// Run through mcp-token.sh, which reads the settings below from Azure.
//
// The token acts as the demo user, but MCP offers it only the two tools in
// TOOLS: screened_note (o/screened-note, whose Azure keys are the demo user's
// secrets) and recent_notes (o/recent-notes, a fixed read of the table).
// demo.sh registers both. A rerun rotates the bearer: the old one stops
// working. Revoke it with v/ops/mcp/delete-token.
//
// Environment:
//   VENUE_URL    the venue, through Front Door
//   DEMO_SEED    hex Ed25519 seed of the demo user (kept in Key Vault)
//   TOKEN_NAME   token name (default claude-demo)
//   TOKEN_DAYS   days until it expires (default 30)

import { Venue, Ed25519Auth, hexToPrivateKey, fetchWithError } from '@covia/covia-sdk';

const env = (name, fallback) => {
  const v = process.env[name] || fallback;
  if (!v) throw new Error(`${name} is not set`);
  return v;
};

const TOOLS = [
  {
    operation: 'o/screened-note',
    name: 'screened_note',
    description: 'Screen a text with Azure AI Content Safety Prompt Shields, summarise it with Azure OpenAI unless an attack was found (then the summary is BLOCKED and the model never sees the text), and store text, verdict and summary in Azure PostgreSQL. Input: {text}.',
  },
  {
    operation: 'o/recent-notes',
    name: 'recent_notes',
    description: 'The ten latest screened notes stored in Azure PostgreSQL: id, time, text and summary (or BLOCKED).',
  },
];
const name = env('TOKEN_NAME', 'claude-demo');
const expires = Date.now() + Number(env('TOKEN_DAYS', '30')) * 86_400_000;

const venue = await Venue.connect(env('VENUE_URL'), new Ed25519Auth(hexToPrivateKey(env('DEMO_SEED'))));
const run = (op, input) => venue.operations.run(op, input);
// The venue returns a bearer once, in the answer to /api/v1/run; a job record
// read later holds it hidden. SDK 1.30's run() reads the job record
// (covia-sdk#150), so this
// calls the route itself.
const runWaiting = async (operation, input) => {
  const headers = { 'Content-Type': 'application/json' };
  await venue.auth.apply(headers, venue.venueId);
  return fetchWithError(new URL('/api/v1/run', env('VENUE_URL')).toString(), {
    method: 'POST', headers, body: JSON.stringify({ operation, input }),
  });
};

const existing = await run('v/ops/mcp/list-tokens', {});
const known = (existing.tokens ?? []).some((t) => (t.name ?? t) === name);
const token = known
  ? await runWaiting('v/ops/mcp/update-token', { name, tools: TOOLS, caps: 'unrestricted', expires, rotate: true })
  : await runWaiting('v/ops/mcp/create-token', { name, tools: TOOLS, caps: 'unrestricted', expires });

if (!token.token?.startsWith('cvtok_')) throw new Error(`The venue returned no bearer for "${name}"`);
console.log(`Token "${name}" for ${venue.venueId}, expires ${new Date(expires).toISOString().slice(0, 10)}`);
console.log(`Tools: ${TOOLS.map((t) => t.name).join(', ')}\n`);
console.log('Add it to Claude Code:\n');
console.log(`claude mcp add --transport http covia-azure ${new URL('/mcp', env('VENUE_URL'))} \\`);
console.log(`  --header "Authorization: Bearer ${token.token}"\n`);
console.log('Then ask Claude, for example: "Use covia-azure to screen and summarise this note: ..."');
