import { createServer, type Server, type ServerResponse } from "node:http";
import { MCP_BUILD_INFO } from "./buildInfo.js";

// MCP stays idle while APPSMITH_MCP_INTERNAL_SECRET is empty.
//
// The MCP process runs in every container, even while MCP Server is off in Admin Settings. The process cannot read
// that setting: it is stored per organization in MongoDB, which may be one of the connections that fails. But the
// backend keeps the secret in step with it. It creates the secret when MCP is turned on and clears it when MCP is
// turned off. Without the secret, the backend refuses every MCP call, so an MCP process without it cannot do any work.
//
// While idle, MCP opens no Redis or MongoDB connection:
// - /health answers 200, so an unused MCP does not mark the container unhealthy.
// - /mcp answers 503 and says why.
//
// MCP on with an empty secret also idles. That is the state the backend repairs at startup: it writes the secret
// and restarts the `mcp` supervisor program. The restart loads the secret, and MCP then connects and serves. If the
// backend cannot write the secret, MCP stays idle, and the backend log says why.

// Empty or whitespace-only counts as unset, like StringUtils.hasText on the backend.
export function isInternalSecretSet(value: string | undefined): boolean {
  return (value ?? "").trim().length > 0;
}

export const IDLE_STARTUP_LINE =
  "Appsmith MCP is idle: APPSMITH_MCP_INTERNAL_SECRET is empty. This is expected while MCP Server is off in " +
  "Admin Settings. MCP opens no Redis or MongoDB connection and answers /mcp with 503. If MCP Server is on, " +
  "check the backend log for why the secret is missing.\n";

export const IDLE_MCP_ERROR =
  "MCP is not set up on this server. If MCP Server is on in Admin Settings, check the Appsmith server log.";

export interface StartMcpOptions {
  log: (line: string) => void;
  // Listens with createIdleMcpHttpServer. Must open no connection and read no other setting.
  startIdle: () => void;
  // Everything else: governance, the APPSMITH_REDIS_URL check, the connection retry loop and the full MCP server.
  startActive: () => Promise<void>;
}

// The first step of MCP startup. It runs exactly one of startIdle and startActive. Idle is decided first, so an
// unused MCP opens no connection, and a Redis or MongoDB setting cannot make it exit and reach FATAL.
export async function startMcp(
  secret: string | undefined,
  { log, startActive, startIdle }: StartMcpOptions,
): Promise<void> {
  if (!isInternalSecretSet(secret)) {
    log(IDLE_STARTUP_LINE);
    startIdle();

    return;
  }

  await startActive();
}

// Caddy exposes /health publicly as /mcp/health. Ask clients and proxies not to cache or sniff the answer.
function writeJson(res: ServerResponse, status: number, body: unknown) {
  res.writeHead(status, {
    "Content-Type": "application/json",
    "Cache-Control": "no-store",
    "X-Content-Type-Options": "nosniff",
  });
  res.end(JSON.stringify(body));
}

export function createIdleMcpHttpServer(): Server {
  return createServer((req, res) => {
    const path = (req.url ?? "").split("?")[0];

    if (path === "/health") {
      writeJson(res, 200, { status: "idle", ...MCP_BUILD_INFO });

      return;
    }

    if (path === "/mcp") {
      writeJson(res, 503, { error: IDLE_MCP_ERROR });

      return;
    }

    writeJson(res, 404, { error: "not found" });
  });
}
