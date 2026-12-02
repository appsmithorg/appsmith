// Startup connections for the MCP process: labelled errors, a bounded wait per attempt, and retry with backoff.
//
// Why retry here instead of exiting: supervisord counts a start as successful once the process has run for
// `startsecs` (5 seconds in mcp.conf). A connection that fails only after its timeout (up to 30 seconds) therefore
// never uses up `startretries`, so exiting turns into a restart every 30 seconds, forever. Retrying in the process
// logs one line per attempt, backs off, and starts serving as soon as the backend is reachable.
//
// What is retried: any failure of a connection wrapped in withStartupTimeout. That includes an unresolvable or
// unreachable host, and also a wrong password, a TLS error and a Redis ACL that forbids SUBSCRIBE. Every attempt
// logs the reason. Some causes heal without touching MCP, such as DNS, the network, or an ACL fixed on the Redis
// server. Others, such as a wrong password in APPSMITH_REDIS_URL, need the env var fixed and the container restarted,
// because MCP reads its env only once.
//
// What exits: a missing or unsupported APPSMITH_REDIS_URL, which main() checks before the first attempt, and any
// error thrown outside withStartupTimeout, such as a malformed MongoDB URL. The process then exits within
// `startsecs`, and supervisord stops it after `startretries`.

// How long one startup connection may take before the attempt counts as failed.
export const STARTUP_CONNECT_TIMEOUT_MS = 30_000;

// The MongoDB driver gives up on server selection after 30 seconds by default and then reports the real cause, such
// as "getaddrinfo ENOTFOUND some-host". Wait a little longer than that so its message wins over a bare timeout.
export const MONGO_STARTUP_TIMEOUT_MS = STARTUP_CONNECT_TIMEOUT_MS + 5_000;

// The whole governance store setup: the MongoDB and Redis connections (at most MONGO_STARTUP_TIMEOUT_MS, as they run
// in parallel), then index creation. Only an index setup that hangs after both connections succeed reaches it.
export const GOVERNANCE_STARTUP_TIMEOUT_MS = 2 * STARTUP_CONNECT_TIMEOUT_MS;

// Wait before the second attempt. Each later wait doubles, up to STARTUP_RETRY_MAX_DELAY_MS.
export const STARTUP_RETRY_INITIAL_DELAY_MS = 5_000;

export const STARTUP_RETRY_MAX_DELAY_MS = 60_000;

// A startup connection that failed. The message names the connection and the env var that configures it, because
// the underlying driver error (for example "getaddrinfo ENOTFOUND some-host") names neither.
export class StartupConnectError extends Error {
  constructor(target: string, detail: string) {
    super(`${target}: ${detail}`);
    this.name = "StartupConnectError";
  }
}

// Replaces the user and password in any URL inside `text` with "***". The drivers' messages do not include
// credentials today, but a log line must not depend on that.
// The match runs to the last "@" before the path, query or fragment. A password that contains a raw "@" is then
// hidden in full, and an "@" in a path or query does not hide the host.
export function redactUrlCredentials(text: string): string {
  return text.replace(/([a-z][a-z0-9+.-]*:\/\/)[^\s/?#]*@/gi, "$1***@");
}

// Seconds for log lines, so a timeout and a retry wait read in the same unit. Short test timeouts stay in ms.
function formatDuration(ms: number): string {
  return ms >= 1000 && ms % 1000 === 0 ? `${ms / 1000} s` : `${ms} ms`;
}

function messageOf(error: unknown): string {
  return redactUrlCredentials(
    error instanceof Error ? error.message : String(error),
  );
}

export interface StartupTimeoutOptions {
  // Supplies the most recent client error. node-redis retries an unreachable server forever, so its connect() never
  // rejects and the reason is only visible through its `error` events. A Redis Cluster connect() rejects with a
  // generic "all the root nodes are unavailable", while the real cause, such as a DNS error, arrives as an event.
  lastError?: () => string | undefined;
  timeoutMs?: number;
}

// Waits for `work` for at most `timeoutMs` (default STARTUP_CONNECT_TIMEOUT_MS). On failure, rejects with a
// StartupConnectError labelled with `target`.
export async function withStartupTimeout<T>(
  work: Promise<T>,
  target: string,
  {
    lastError = () => undefined,
    timeoutMs = STARTUP_CONNECT_TIMEOUT_MS,
  }: StartupTimeoutOptions = {},
): Promise<T> {
  let timer: NodeJS.Timeout | undefined;
  const timeout = new Promise<never>((_, reject) => {
    timer = setTimeout(() => {
      const last = lastError();

      reject(
        new StartupConnectError(
          target,
          `did not finish within ${formatDuration(timeoutMs)}` +
            (last ? ` (last error: ${redactUrlCredentials(last)})` : ""),
        ),
      );
    }, timeoutMs);
  });
  const labelled = work.catch((error: unknown) => {
    if (error instanceof StartupConnectError) throw error;

    const message = messageOf(error);
    const last = lastError();
    const cause =
      last && last !== message
        ? ` (last error: ${redactUrlCredentials(last)})`
        : "";

    throw new StartupConnectError(target, message + cause);
  });

  return Promise.race([labelled, timeout]).finally(() => clearTimeout(timer));
}

// The wait after failed attempt `attempt` (1-based): 5 s, 10 s, 20 s, 40 s, then 60 s each time. The cap keeps
// recovery within about a minute of the backend coming back, at one log line per minute while it is down.
export function startupRetryDelayMs(attempt: number): number {
  const exponent = Math.max(0, attempt - 1);

  return Math.min(
    STARTUP_RETRY_INITIAL_DELAY_MS * 2 ** Math.min(exponent, 30),
    STARTUP_RETRY_MAX_DELAY_MS,
  );
}

export interface StartupRetryOptions {
  log: (line: string) => void;
  sleep?: (ms: number) => Promise<void>;
  // True once shutdown has started. The loop then stops and resolves undefined.
  isStopping?: () => boolean;
}

const defaultSleep = async (ms: number) =>
  new Promise<void>((resolve) => setTimeout(resolve, ms));

// Runs `connectOnce` until it succeeds. Each attempt must close whatever it opened before it throws.
// Only a StartupConnectError is retried; withStartupTimeout turns every connection failure into one. Any other
// error propagates and the process exits.
export async function connectWithRetry<T>(
  connectOnce: () => Promise<T>,
  { isStopping = () => false, log, sleep = defaultSleep }: StartupRetryOptions,
): Promise<T | undefined> {
  for (let attempt = 1; ; attempt++) {
    if (isStopping()) return undefined;

    try {
      const result = await connectOnce();

      if (attempt > 1) {
        log(`Appsmith MCP connected after ${attempt} attempts\n`);
      }

      return result;
    } catch (error) {
      if (!(error instanceof StartupConnectError)) throw error;

      const delayMs = startupRetryDelayMs(attempt);

      log(
        `Appsmith MCP could not connect: ${error.message}. ` +
          `Retrying in ${formatDuration(delayMs)} (attempt ${attempt}).\n`,
      );
      await sleep(delayMs);
    }
  }
}

// How long a failed attempt may spend closing its clients before the next attempt starts anyway.
export const STARTUP_CLEANUP_TIMEOUT_MS = 5_000;

// Runs every cleanup task and resolves when all settle or after `timeoutMs`, whichever is first. A cleanup that
// never finishes must not stop the retry loop: it would leave MCP running, never listening, and logging nothing.
export async function settleWithin(
  tasks: Array<() => unknown>,
  timeoutMs: number = STARTUP_CLEANUP_TIMEOUT_MS,
): Promise<void> {
  let timer: NodeJS.Timeout | undefined;
  const all = Promise.allSettled(
    tasks.map(async (task) => Promise.resolve().then(task)),
  );
  const timeout = new Promise<void>((resolve) => {
    timer = setTimeout(resolve, timeoutMs);
  });

  await Promise.race([all, timeout]).finally(() => clearTimeout(timer));
}

// Stops a node-redis client from a failed startup attempt, and never rejects.
// Uses destroy(), not close(): close() waits for queued commands, and a server that accepts the connection but never
// answers leaves the handshake queued forever. destroy() drops the socket and the queue at once and stops
// reconnecting. It throws on a client that never opened, which is fine here. Clients without destroy(), such as test
// fakes, are closed instead.
export async function destroyRedisClient(client: {
  close(): Promise<unknown>;
  destroy?(): void;
}): Promise<void> {
  try {
    if (client.destroy) {
      client.destroy();
    } else {
      await client.close();
    }
  } catch {
    // Already closed or never opened.
  }
}

// node-redis emits `error` for every failed connect and reconnect. With no listener, the event throws and exits
// the process. A Redis Cluster client also emits `node-error` when one node, such as a shard it discovered, cannot
// connect. Before the client first connects, keep only the latest error for the startup message instead of
// logging each internal retry (several per second). After that, log runtime errors as before.
export interface RedisErrorTracker {
  lastError(): string | undefined;
  markConnected(): void;
}

export type RedisErrorEvent = "error" | "node-error";

export function trackRedisErrors(
  client: {
    on(event: RedisErrorEvent, listener: (error: Error) => void): unknown;
  },
  label: string,
  log: (line: string) => void,
): RedisErrorTracker {
  let connected = false;
  let last: string | undefined;
  const record = (error: Error) => {
    last = redactUrlCredentials(error.message);

    if (connected) log(`Appsmith MCP ${label} error: ${last}\n`);
  };

  client.on("error", record);
  client.on("node-error", record);

  return {
    lastError: () => last,
    markConnected: () => {
      connected = true;
    },
  };
}

// The clients one startup attempt opens. Structural types, so tests can pass fakes.
export interface StartupStore {
  connect(): Promise<void>;
  abandon(): Promise<void>;
}

export interface StartupRedis {
  connect(): Promise<unknown>;
  close(): Promise<unknown>;
  destroy?(): void;
  on(event: RedisErrorEvent, listener: (error: Error) => void): unknown;
}

export interface StartupRelay {
  connect(): Promise<void>;
  abandon(): Promise<void>;
  // The subscriber's most recent connection error, for the timeout message.
  lastError?(): string | undefined;
}

// Runs `cleanup` again once an abandoned `work` settles, without waiting for it. A driver can finish connecting
// after the attempt gave up, for example when a slow DNS lookup or a Redis Cluster discovery reply arrives late.
// The first cleanup then ran before any socket existed, and the late connection would stay open.
export function cleanUpAfterSettled(
  work: Promise<unknown> | undefined,
  cleanup: () => unknown,
): void {
  if (!work) return;

  void work
    .catch(() => undefined)
    .then(cleanup)
    .catch(() => undefined);
}

export interface StartupClientFactories<
  S extends StartupStore,
  R extends StartupRedis,
  L extends StartupRelay,
> {
  // True when main() found governance configured. The store must then exist on every attempt.
  governanceConfigured: boolean;
  createStore: () => S | undefined;
  createRedis: () => R;
  createRelay: (redis: R) => L;
  log: (line: string) => void;
}

export interface StartupClients<S, R, L> {
  store: S | undefined;
  redis: R;
  relay: L;
}

// One startup attempt. Builds fresh clients every time, because a node-redis client cannot connect() again after a
// failed attempt, and closes everything it opened before it throws.
export async function connectStartupClients<
  S extends StartupStore,
  R extends StartupRedis,
  L extends StartupRelay,
>({
  createRedis,
  createRelay,
  createStore,
  governanceConfigured,
  log,
}: StartupClientFactories<S, R, L>): Promise<StartupClients<S, R, L>> {
  const store = governanceConfigured ? createStore() : undefined;

  // Fail closed: never serve without governance once it was configured. A plain Error is not retried, so the
  // process exits.
  if (governanceConfigured && !store) {
    throw new Error(
      "governance was configured at startup but its store could not be created; refusing to start without it",
    );
  }

  const redis = createRedis();
  // node-redis reconnects on its own after a runtime socket error, so log and keep serving (requests fail
  // individually while it is down). Without a listener the error would exit the process.
  const redisErrors = trackRedisErrors(redis, "session Redis", log);
  const relay = createRelay(redis);
  let redisConnecting: Promise<unknown> | undefined;

  try {
    // node-redis retries an unreachable server forever, so every connect is bounded. Otherwise the process could
    // wait here indefinitely without ever listening.
    if (store) {
      await withStartupTimeout(
        store.connect(),
        "governance store index setup (APPSMITH_DB_URL, or APPSMITH_MONGODB_URI when that is empty)",
        { timeoutMs: GOVERNANCE_STARTUP_TIMEOUT_MS },
      );
    }

    redisConnecting = redis.connect();
    await withStartupTimeout(
      redisConnecting,
      "session Redis (APPSMITH_REDIS_URL)",
      { lastError: redisErrors.lastError },
    );
    redisErrors.markConnected();
    // Open the relay's subscriber connection AND subscribe the pod channel NOW (RedisSessionRelay.connect). An
    // unreachable Redis or an ACL that forbids SUBSCRIBE is then found before the HTTP server exists. Otherwise the
    // pod would answer 503 forever while Kubernetes, whose probes watch the backend, keeps it in rotation.
    await withStartupTimeout(
      relay.connect(),
      "session relay subscriber (APPSMITH_REDIS_URL)",
      { lastError: () => relay.lastError?.() },
    );

    return { store, redis, relay };
  } catch (error) {
    // The Redis clients are destroyed, not closed. See destroyRedisClient. settleWithin also caps the whole cleanup,
    // so a MongoDB close() that hangs cannot stop the next attempt.
    await settleWithin([
      async () => store?.abandon(),
      async () => relay.abandon(),
      async () => destroyRedisClient(redis),
    ]);
    cleanUpAfterSettled(redisConnecting, async () => destroyRedisClient(redis));
    throw error;
  }
}
