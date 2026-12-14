import supertest from "supertest";
import { MCP_BUILD_INFO } from "./buildInfo.js";
import {
  IDLE_MCP_ERROR,
  IDLE_STARTUP_LINE,
  MIN_IDLE_MS_BEFORE_WAKE,
  SECRET_OVERRIDDEN_LINE,
  SECRET_WAKE_LINE,
  SECRET_WATCH_INTERVAL_MS,
  createIdleMcpHttpServer,
  envFileHasInternalSecret,
  isInternalSecretSet,
  startMcp,
  watchForInternalSecret,
} from "./idle.js";

describe("isInternalSecretSet", () => {
  it.each([
    [undefined, false],
    ["", false],
    ["   ", false],
    ["a-secret", true],
  ])("treats %p as set: %p", (value, expected) => {
    expect(isInternalSecretSet(value)).toBe(expected);
  });
});

describe("startMcp", () => {
  function deps() {
    const lines: string[] = [];

    return {
      lines,
      options: {
        log: (line: string) => lines.push(line),
        startIdle: jest.fn(),
        startActive: jest.fn(async () => undefined),
      },
    };
  }

  it.each([[undefined], [""], ["   "]])(
    "idles with secret %p: logs one idle line and never starts the active path",
    async (secret) => {
      // Given
      const { lines, options } = deps();

      // When
      await startMcp(secret, options);

      // Then
      expect(options.startIdle).toHaveBeenCalledTimes(1);
      expect(options.startActive).not.toHaveBeenCalled();
      expect(lines).toEqual([IDLE_STARTUP_LINE]);
    },
  );

  it("starts the active path, and not idle, once the secret is set", async () => {
    const { lines, options } = deps();

    await startMcp("a-secret", options);

    expect(options.startActive).toHaveBeenCalledTimes(1);
    expect(options.startIdle).not.toHaveBeenCalled();
    expect(lines).toEqual([]);
  });

  it("keeps the active path fail-loud: a bad APPSMITH_REDIS_URL still rejects once the secret is set", async () => {
    const { options } = deps();
    const badUrl = new Error(
      "APPSMITH_REDIS_URL must be a redis://, rediss://, or redis-cluster:// URL for Appsmith MCP sessions",
    );

    options.startActive.mockRejectedValueOnce(badUrl);

    await expect(startMcp("a-secret", options)).rejects.toBe(badUrl);
  });
});

describe("createIdleMcpHttpServer", () => {
  const server = createIdleMcpHttpServer();

  it("answers /health with 200, so an idle MCP keeps the container healthy", async () => {
    const response = await supertest(server).get("/health");

    expect(response.status).toBe(200);
    expect(response.body).toEqual({ status: "idle", ...MCP_BUILD_INFO });
  });

  it("asks clients not to cache or sniff its answers", async () => {
    const response = await supertest(server).get("/health");

    expect(response.headers["cache-control"]).toBe("no-store");
    expect(response.headers["x-content-type-options"]).toBe("nosniff");
  });

  it("answers /mcp with 503 and says why", async () => {
    const response = await supertest(server)
      .post("/mcp")
      .set("Authorization", "Bearer mcp_example")
      .send({ jsonrpc: "2.0", id: 1, method: "initialize" });

    expect(response.status).toBe(503);
    expect(response.body).toEqual({ error: IDLE_MCP_ERROR });
  });

  it("answers any other path with 404", async () => {
    const response = await supertest(server).get("/other");

    expect(response.status).toBe(404);
  });
});

describe("envFileHasInternalSecret", () => {
  it.each([
    ["no assignment", "APPSMITH_REDIS_URL=redis://redis:6379\n", false],
    ["empty", "APPSMITH_MCP_INTERNAL_SECRET=\n", false],
    ["empty quotes", "APPSMITH_MCP_INTERNAL_SECRET=''\n", false],
    ["quoted whitespace", 'APPSMITH_MCP_INTERNAL_SECRET=" "\n', false],
    ["a value", "APPSMITH_MCP_INTERNAL_SECRET=abc_DEF-123\n", true],
    ["a single-quoted value", "APPSMITH_MCP_INTERNAL_SECRET='abc'\n", true],
    ["a value with CRLF", "APPSMITH_MCP_INTERNAL_SECRET=abc\r\n", true],
    [
      "only a trailing comment",
      "APPSMITH_MCP_INTERNAL_SECRET= # note\n",
      false,
    ],
    [
      "a value and a trailing comment",
      "APPSMITH_MCP_INTERNAL_SECRET=abc # note\n",
      true,
    ],
    [
      "a quoted value and a trailing comment",
      "APPSMITH_MCP_INTERNAL_SECRET='' # note\n",
      false,
    ],
    [
      "a later empty assignment",
      "APPSMITH_MCP_INTERNAL_SECRET=abc\nAPPSMITH_MCP_INTERNAL_SECRET=\n",
      false,
    ],
    [
      "a later value",
      "APPSMITH_MCP_INTERNAL_SECRET=\nAPPSMITH_MCP_INTERNAL_SECRET=abc\n",
      true,
    ],
    ["a commented-out value", "# APPSMITH_MCP_INTERNAL_SECRET=abc\n", false],
    // env-file.py refuses this line, so run-with-env.sh would not load it. No wake-up is the safe answer.
    ["an export prefix", "export APPSMITH_MCP_INTERNAL_SECRET=abc\n", false],
    [
      "another name ending the same",
      "X_APPSMITH_MCP_INTERNAL_SECRET=abc\n",
      false,
    ],
  ])("%s", (_case, content, expected) => {
    expect(envFileHasInternalSecret(content)).toBe(expected);
  });
});

describe("watchForInternalSecret", () => {
  const EMPTY = "APPSMITH_MCP_INTERNAL_SECRET=\n";
  const SET = "APPSMITH_MCP_INTERNAL_SECRET=the-secret-value\n";

  beforeEach(() => jest.useFakeTimers());
  afterEach(() => jest.useRealTimers());

  function watch(initial: string | NodeJS.ErrnoException) {
    let content = initial;
    const lines: string[] = [];
    const onSecretSet = jest.fn();
    const readFile = jest.fn(async () => {
      if (typeof content !== "string") throw content;

      return content;
    });
    const stop = watchForInternalSecret({
      path: "/stacks/docker.env",
      readFile,
      log: (line) => lines.push(line),
      onSecretSet,
    });

    return {
      lines,
      onSecretSet,
      readFile,
      stop,
      set: (next: string | NodeJS.ErrnoException) => {
        content = next;
      },
    };
  }

  function errnoError(code: string): NodeJS.ErrnoException {
    return Object.assign(new Error(`${code}: the-secret-value`), { code });
  }

  it("stops MCP once the secret appears in docker.env", async () => {
    // Given
    const watcher = watch(EMPTY);

    await jest.advanceTimersByTimeAsync(MIN_IDLE_MS_BEFORE_WAKE);
    expect(watcher.onSecretSet).not.toHaveBeenCalled();

    // When
    watcher.set(SET);
    await jest.advanceTimersByTimeAsync(SECRET_WATCH_INTERVAL_MS);

    // Then
    expect(watcher.onSecretSet).toHaveBeenCalledTimes(1);
    expect(watcher.lines).toEqual([SECRET_WAKE_LINE]);

    // And it reads no more.
    const reads = watcher.readFile.mock.calls.length;

    await jest.advanceTimersByTimeAsync(SECRET_WATCH_INTERVAL_MS * 3);
    expect(watcher.readFile).toHaveBeenCalledTimes(reads);
    expect(watcher.onSecretSet).toHaveBeenCalledTimes(1);
  });

  it("waits until MCP has run longer than supervisord's startsecs", async () => {
    // Given
    const watcher = watch(EMPTY);

    // When
    watcher.set(SET);
    await jest.advanceTimersByTimeAsync(SECRET_WATCH_INTERVAL_MS);

    // Then
    expect(watcher.onSecretSet).not.toHaveBeenCalled();
    // The poll at exactly MIN_IDLE_MS_BEFORE_WAKE wakes.
    await jest.advanceTimersByTimeAsync(
      MIN_IDLE_MS_BEFORE_WAKE - SECRET_WATCH_INTERVAL_MS,
    );
    expect(watcher.onSecretSet).toHaveBeenCalledTimes(1);
  });

  it("does not watch when docker.env already has a secret, so a restart cannot repeat", async () => {
    // Given
    const watcher = watch(SET);

    // When
    await jest.advanceTimersByTimeAsync(MIN_IDLE_MS_BEFORE_WAKE * 3);

    // Then
    expect(watcher.onSecretSet).not.toHaveBeenCalled();
    expect(watcher.lines).toEqual([SECRET_OVERRIDDEN_LINE]);
    expect(watcher.readFile).toHaveBeenCalledTimes(1);
  });

  it("treats a missing docker.env as no secret, without a log line", async () => {
    // Given
    const watcher = watch(errnoError("ENOENT"));

    await jest.advanceTimersByTimeAsync(MIN_IDLE_MS_BEFORE_WAKE);
    expect(watcher.lines).toEqual([]);

    // When
    watcher.set(SET);
    await jest.advanceTimersByTimeAsync(SECRET_WATCH_INTERVAL_MS);

    // Then
    expect(watcher.onSecretSet).toHaveBeenCalledTimes(1);
  });

  it("logs another read error once, with its code and never the error text", async () => {
    // Given
    const watcher = watch(errnoError("EACCES"));

    // When
    await jest.advanceTimersByTimeAsync(SECRET_WATCH_INTERVAL_MS * 4);

    // Then
    expect(watcher.lines).toHaveLength(1);
    expect(watcher.lines[0]).toContain("/stacks/docker.env (EACCES)");
    expect(watcher.lines[0]).not.toContain("the-secret-value");
    expect(watcher.onSecretSet).not.toHaveBeenCalled();
  });

  it("never logs the secret", async () => {
    const watcher = watch(EMPTY);

    watcher.set(SET);
    await jest.advanceTimersByTimeAsync(
      MIN_IDLE_MS_BEFORE_WAKE + SECRET_WATCH_INTERVAL_MS,
    );

    expect(watcher.lines.join("")).not.toContain("the-secret-value");
  });

  it("does nothing when stopped while the first read is pending", async () => {
    // Given
    let release: (content: string) => void = () => {};
    const lines: string[] = [];
    const onSecretSet = jest.fn();
    const stop = watchForInternalSecret({
      readFile: async () =>
        new Promise<string>((resolve) => (release = resolve)),
      log: (line) => lines.push(line),
      onSecretSet,
    });

    // When
    stop();
    release(SET);
    await jest.advanceTimersByTimeAsync(MIN_IDLE_MS_BEFORE_WAKE * 2);

    // Then
    expect(lines).toEqual([]);
    expect(onSecretSet).not.toHaveBeenCalled();
  });

  it("does not wake when stopped while a poll's read is pending", async () => {
    // Given
    const pending: Array<(content: string) => void> = [];
    const lines: string[] = [];
    const onSecretSet = jest.fn();
    const stop = watchForInternalSecret({
      readFile: async () =>
        new Promise<string>((resolve) => pending.push(resolve)),
      log: (line) => lines.push(line),
      onSecretSet,
    });

    pending.shift()?.(EMPTY);
    await jest.advanceTimersByTimeAsync(MIN_IDLE_MS_BEFORE_WAKE);
    expect(pending).toHaveLength(1);

    // When
    stop();
    pending.shift()?.(SET);
    await jest.advanceTimersByTimeAsync(SECRET_WATCH_INTERVAL_MS * 2);

    // Then
    expect(lines).toEqual([]);
    expect(onSecretSet).not.toHaveBeenCalled();
  });

  it("stops reading after the returned stop function runs", async () => {
    // Given
    const watcher = watch(EMPTY);

    await jest.advanceTimersByTimeAsync(SECRET_WATCH_INTERVAL_MS);
    const reads = watcher.readFile.mock.calls.length;

    // When
    watcher.stop();
    watcher.set(SET);
    await jest.advanceTimersByTimeAsync(MIN_IDLE_MS_BEFORE_WAKE * 2);

    // Then
    expect(watcher.readFile).toHaveBeenCalledTimes(reads);
    expect(watcher.onSecretSet).not.toHaveBeenCalled();
  });
});
