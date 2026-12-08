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
//
// Turning MCP on in a multi-org EE instance restarts nothing. watchForInternalSecret below covers that case.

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
  // Listens with createIdleMcpHttpServer and starts watchForInternalSecret. Must open no connection and read no
  // other setting.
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

// Wake-up from idle without a restart from outside.
//
// On a multi-org EE instance, turning MCP on writes the secret to docker.env but restarts nothing. So, while idle,
// MCP reads docker.env every few seconds. When the secret appears there, MCP stops. supervisord then restarts it
// (autorestart=true), and run-with-env.sh loads docker.env again, with the secret.
//
// MCP wakes only when docker.env changes from no secret to a secret while this process runs. If docker.env already
// has a secret when MCP goes idle, something loaded after docker.env empties it, such as the container environment
// through pre-define.json. A restart would not help, so MCP does not watch. This also means a wake-up restarts MCP
// at most once for each change to docker.env.
// Must match ENV_PATH in deploy/docker/fs/opt/appsmith/run-with-env.sh, which loads the file on each restart.
export const DOCKER_ENV_PATH = "/appsmith-stacks/configuration/docker.env";
export const SECRET_WATCH_INTERVAL_MS = 5_000;
// Longer than startsecs=5 in mcp.conf, so supervisord counts the run as a successful start and restarts MCP.
export const MIN_IDLE_MS_BEFORE_WAKE = 10_000;

const SECRET_NAME = "APPSMITH_MCP_INTERNAL_SECRET";

export const SECRET_WAKE_LINE =
  "Appsmith MCP: APPSMITH_MCP_INTERNAL_SECRET is now set in docker.env. MCP stops so that supervisord restarts " +
  "it with the secret.\n";

export const SECRET_OVERRIDDEN_LINE =
  "Appsmith MCP: docker.env has APPSMITH_MCP_INTERNAL_SECRET, but this process started without it. Something " +
  "loaded after docker.env sets it empty, such as the container environment. MCP stays idle and does not watch " +
  "docker.env.\n";

// Says only whether docker.env assigns a non-empty secret. It never returns or logs the value. It follows env-file.py
// closely enough for an emptiness check:
// - The last assignment wins.
// - A quoted value is the text between its quotes. The backend may quote the value.
// - An unquoted value ends at the first space or tab, so "NAME= # note" is empty.
// A line env-file.py refuses can still read as set here. That costs one restart, after which MCP logs
// SECRET_OVERRIDDEN_LINE and stops watching.
export function envFileHasInternalSecret(content: string): boolean {
  let raw: string | undefined;

  for (const line of content.split(/\r?\n/)) {
    if (line.startsWith(`${SECRET_NAME}=`)) {
      raw = line.slice(SECRET_NAME.length + 1);
    }
  }

  if (raw === undefined) return false;

  const quote = raw[0];
  let value: string;

  if (quote === "'" || quote === '"') {
    const end = raw.indexOf(quote, 1);

    value = end === -1 ? "" : raw.slice(1, end);
  } else {
    value = raw.split(/[ \t]/)[0];
  }

  return isInternalSecretSet(value);
}

export interface SecretWatchOptions {
  path?: string;
  readFile: (path: string) => Promise<string>;
  log: (line: string) => void;
  // Called once, when the secret appears. It must stop the process.
  onSecretSet: () => void;
  intervalMs?: number;
  minIdleMs?: number;
  now?: () => number;
}

// Starts reading docker.env as described above. Returns a function that stops the watch.
export function watchForInternalSecret({
  intervalMs = SECRET_WATCH_INTERVAL_MS,
  log,
  minIdleMs = MIN_IDLE_MS_BEFORE_WAKE,
  now = Date.now,
  onSecretSet,
  path = DOCKER_ENV_PATH,
  readFile,
}: SecretWatchOptions): () => void {
  const startedAt = now();
  let stopped = false;
  let timer: NodeJS.Timeout | undefined;
  let readErrorLogged = false;

  // A missing file counts as no secret: for example, the secret comes from the container environment only. Any other
  // read error is logged once, with its code only, and also counts as no secret.
  async function hasSecret(): Promise<boolean> {
    try {
      return envFileHasInternalSecret(await readFile(path));
    } catch (error) {
      const code = (error as NodeJS.ErrnoException | undefined)?.code;

      if (code !== "ENOENT" && !readErrorLogged) {
        readErrorLogged = true;
        log(
          `Appsmith MCP could not read ${path} (${code ?? "unknown error"}). After MCP Server is turned on, ` +
            "restart the container so that MCP loads APPSMITH_MCP_INTERNAL_SECRET.\n",
        );
      }

      return false;
    }
  }

  function scheduleCheck() {
    if (stopped) return;

    timer = setTimeout(() => void check(), intervalMs);
    timer.unref();
  }

  async function check() {
    const found = await hasSecret();

    if (stopped) return;

    if (found && now() - startedAt >= minIdleMs) {
      stopped = true;
      log(SECRET_WAKE_LINE);
      onSecretSet();

      return;
    }

    scheduleCheck();
  }

  void (async () => {
    const atStart = await hasSecret();

    if (stopped) return;

    if (atStart) {
      stopped = true;
      log(SECRET_OVERRIDDEN_LINE);

      return;
    }

    scheduleCheck();
  })();

  return () => {
    stopped = true;
    clearTimeout(timer);
  };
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
