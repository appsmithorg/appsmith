import {
  STARTUP_CONNECT_TIMEOUT_MS,
  STARTUP_RETRY_MAX_DELAY_MS,
  StartupConnectError,
  cleanUpAfterSettled,
  connectStartupClients,
  connectWithRetry,
  destroyRedisClient,
  redactUrlCredentials,
  settleWithin,
  startupRetryDelayMs,
  trackRedisErrors,
  withStartupTimeout,
  type RedisErrorEvent,
  type StartupRedis,
} from "./startup.js";

function deferred<T = void>() {
  let resolve: (value: T) => void = () => {};
  let reject: (error: Error) => void = () => {};
  const promise = new Promise<T>((res, rej) => {
    resolve = res;
    reject = rej;
  });

  return { promise, resolve, reject };
}

// Lets queued promise callbacks run.
async function flushPromises() {
  for (let i = 0; i < 10; i++) await Promise.resolve();
}

describe("cleanUpAfterSettled", () => {
  it("runs the cleanup once the work resolves", async () => {
    const work = deferred();
    const cleanup = jest.fn();

    cleanUpAfterSettled(work.promise, cleanup);
    await flushPromises();
    expect(cleanup).not.toHaveBeenCalled();

    work.resolve();
    await flushPromises();
    expect(cleanup).toHaveBeenCalledTimes(1);
  });

  it("runs the cleanup once the work rejects, and ignores a failing cleanup", async () => {
    const work = deferred();
    const cleanup = jest.fn(() => {
      throw new Error("already closed");
    });

    cleanUpAfterSettled(work.promise, cleanup);
    work.reject(new Error("ENOTFOUND"));
    await flushPromises();

    expect(cleanup).toHaveBeenCalledTimes(1);
  });

  it("does nothing without work", () => {
    const cleanup = jest.fn();

    cleanUpAfterSettled(undefined, cleanup);

    expect(cleanup).not.toHaveBeenCalled();
  });
});

describe("withStartupTimeout", () => {
  it("labels a driver error with the connection that failed", async () => {
    const work = Promise.reject(
      new Error("getaddrinfo ENOTFOUND host.docker.internal"),
    );

    await expect(
      withStartupTimeout(work, "session Redis (APPSMITH_REDIS_URL)"),
    ).rejects.toThrow(
      new StartupConnectError(
        "session Redis (APPSMITH_REDIS_URL)",
        "getaddrinfo ENOTFOUND host.docker.internal",
      ),
    );
  });

  it("keeps an error that is already labelled", async () => {
    const inner = new StartupConnectError(
      "governance MongoDB (APPSMITH_DB_URL)",
      "getaddrinfo ENOTFOUND db-host",
    );

    await expect(
      withStartupTimeout(Promise.reject(inner), "governance store"),
    ).rejects.toBe(inner);
  });

  it("names the last client error when the connection times out", async () => {
    const never = new Promise<never>(() => {});

    await expect(
      withStartupTimeout(never, "session Redis (APPSMITH_REDIS_URL)", {
        lastError: () => "getaddrinfo ENOTFOUND redis-host",
        timeoutMs: 10,
      }),
    ).rejects.toThrow(
      "session Redis (APPSMITH_REDIS_URL): did not finish within 10 ms (last error: getaddrinfo ENOTFOUND redis-host)",
    );
  });

  it("removes a URL password from the driver error", async () => {
    const work = Promise.reject(
      new Error("cannot reach redis://admin:s3cret@redis-host:6379"),
    );

    const error = await withStartupTimeout(work, "session Redis").catch(
      (e: unknown) => e as Error,
    );

    expect(error.message).toBe(
      "session Redis: cannot reach redis://***@redis-host:6379",
    );
  });

  it("adds the last client error when the driver rejects with a generic message", async () => {
    const work = Promise.reject(
      new Error("All the root nodes are unavailable"),
    );

    await expect(
      withStartupTimeout(work, "session Redis (APPSMITH_REDIS_URL)", {
        lastError: () => "getaddrinfo ENOTFOUND cluster-seed",
      }),
    ).rejects.toThrow(
      "session Redis (APPSMITH_REDIS_URL): All the root nodes are unavailable (last error: getaddrinfo ENOTFOUND cluster-seed)",
    );
  });

  it("does not repeat a last error that matches the rejection", async () => {
    const work = Promise.reject(new Error("ECONNREFUSED"));

    await expect(
      withStartupTimeout(work, "session Redis", {
        lastError: () => "ECONNREFUSED",
      }),
    ).rejects.toThrow(new StartupConnectError("session Redis", "ECONNREFUSED"));
  });

  it("resolves with the result when the connection succeeds in time", async () => {
    await expect(
      withStartupTimeout(Promise.resolve("ok"), "session Redis"),
    ).resolves.toBe("ok");
  });
});

describe("redactUrlCredentials", () => {
  it.each([
    ["redis://user:pass@h:6379", "redis://***@h:6379"],
    ["rediss://:pass@h", "rediss://***@h"],
    [
      "mongodb+srv://u:p%40ss@cluster.example.net/db",
      "mongodb+srv://***@cluster.example.net/db",
    ],
    [
      "getaddrinfo ENOTFOUND host.docker.internal",
      "getaddrinfo ENOTFOUND host.docker.internal",
    ],
    ["redis://h:6379 has no credentials", "redis://h:6379 has no credentials"],
    // A raw "@" in the password is hidden in full.
    ["redis://u:p@ss@redis-host:6379", "redis://***@redis-host:6379"],
    // An "@" in a path or query does not hide the host.
    ["http://host/x?e=a@b.com", "http://host/x?e=a@b.com"],
  ])("turns %s into %s", (input, expected) => {
    expect(redactUrlCredentials(input)).toBe(expected);
  });
});

describe("startupRetryDelayMs", () => {
  it("doubles from 5 seconds and stops at 60 seconds", () => {
    expect([1, 2, 3, 4, 5, 6, 50].map(startupRetryDelayMs)).toEqual([
      5_000,
      10_000,
      20_000,
      40_000,
      60_000,
      60_000,
      STARTUP_RETRY_MAX_DELAY_MS,
    ]);
  });
});

describe("connectWithRetry", () => {
  it("retries a failed connection with backoff and returns once it connects", async () => {
    const lines: string[] = [];
    const waits: number[] = [];
    let calls = 0;

    const result = await connectWithRetry(
      async () => {
        calls++;

        if (calls < 3) {
          throw new StartupConnectError(
            "governance MongoDB (APPSMITH_DB_URL)",
            "getaddrinfo ENOTFOUND host.docker.internal",
          );
        }

        return "connected";
      },
      {
        log: (line) => lines.push(line),
        sleep: async (ms) => {
          waits.push(ms);
        },
      },
    );

    expect(result).toBe("connected");
    expect(calls).toBe(3);
    expect(waits).toEqual([5_000, 10_000]);
    expect(lines).toEqual([
      "Appsmith MCP could not connect: governance MongoDB (APPSMITH_DB_URL): getaddrinfo ENOTFOUND host.docker.internal. Retrying in 5 s (attempt 1).\n",
      "Appsmith MCP could not connect: governance MongoDB (APPSMITH_DB_URL): getaddrinfo ENOTFOUND host.docker.internal. Retrying in 10 s (attempt 2).\n",
      "Appsmith MCP connected after 3 attempts\n",
    ]);
  });

  it("does not retry an error that is not a connection failure", async () => {
    const defect = new TypeError("Invalid protocol");
    let calls = 0;

    await expect(
      connectWithRetry(
        async () => {
          calls++;
          throw defect;
        },
        { log: () => {}, sleep: async () => {} },
      ),
    ).rejects.toBe(defect);
    expect(calls).toBe(1);
  });

  it("stops retrying once shutdown starts", async () => {
    let stopping = false;
    let calls = 0;

    const result = await connectWithRetry(
      async () => {
        calls++;
        throw new StartupConnectError("session Redis", "ECONNREFUSED");
      },
      {
        log: () => {},
        sleep: async () => {
          stopping = true;
        },
        isStopping: () => stopping,
      },
    );

    expect(result).toBeUndefined();
    expect(calls).toBe(1);
  });
});

describe("settleWithin", () => {
  it("returns after the timeout when a cleanup task never finishes", async () => {
    let finished = false;

    await settleWithin(
      [
        async () => new Promise<void>(() => {}),
        () => {
          finished = true;
        },
      ],
      10,
    );

    expect(finished).toBe(true);
  });

  it("runs every task even when one throws", async () => {
    let ran = false;

    await expect(
      settleWithin(
        [
          () => {
            throw new Error("close failed");
          },
          () => {
            ran = true;
          },
        ],
        1_000,
      ),
    ).resolves.toBeUndefined();
    expect(ran).toBe(true);
  });
});

describe("destroyRedisClient", () => {
  it("destroys a client that supports destroy(), without waiting for close()", async () => {
    const client = {
      destroy: jest.fn(),
      close: jest.fn(async () => new Promise<void>(() => {})),
    };

    await destroyRedisClient(client);

    expect(client.destroy).toHaveBeenCalledTimes(1);
    expect(client.close).not.toHaveBeenCalled();
  });

  it("ignores a destroy() that throws on a client that never opened", async () => {
    const client = {
      destroy: () => {
        throw new Error("The client is closed");
      },
      close: async () => undefined,
    };

    await expect(destroyRedisClient(client)).resolves.toBeUndefined();
  });

  it("closes a client without destroy() and ignores a failed close()", async () => {
    const client = {
      close: jest.fn(async () => {
        throw new Error("already closed");
      }),
    };

    await expect(destroyRedisClient(client)).resolves.toBeUndefined();
    expect(client.close).toHaveBeenCalledTimes(1);
  });
});

describe("trackRedisErrors", () => {
  function fakeClient() {
    const listeners = new Map<string, (error: Error) => void>();

    return {
      on: (event: RedisErrorEvent, l: (error: Error) => void) => {
        listeners.set(event, l);
      },
      emit: (error: Error, event: RedisErrorEvent = "error") =>
        listeners.get(event)?.(error),
    };
  }

  it("remembers a Redis Cluster node-error, which carries the real cause", () => {
    const client = fakeClient();
    const tracker = trackRedisErrors(client, "session Redis", () => {});

    client.emit(new Error("getaddrinfo ENOTFOUND shard-2"), "node-error");

    expect(tracker.lastError()).toBe("getaddrinfo ENOTFOUND shard-2");
  });

  it("keeps startup errors quiet but remembers the last one", () => {
    const client = fakeClient();
    const lines: string[] = [];
    const tracker = trackRedisErrors(client, "session Redis", (line) =>
      lines.push(line),
    );

    client.emit(new Error("getaddrinfo ENOTFOUND first"));
    client.emit(new Error("getaddrinfo ENOTFOUND second"));

    expect(lines).toEqual([]);
    expect(tracker.lastError()).toBe("getaddrinfo ENOTFOUND second");
  });

  it("logs runtime errors once the client has connected", () => {
    const client = fakeClient();
    const lines: string[] = [];
    const tracker = trackRedisErrors(client, "session Redis", (line) =>
      lines.push(line),
    );

    tracker.markConnected();
    client.emit(new Error("Socket closed unexpectedly"));

    expect(lines).toEqual([
      "Appsmith MCP session Redis error: Socket closed unexpectedly\n",
    ]);
  });

  it("removes a URL password from remembered and logged errors", () => {
    const client = fakeClient();
    const lines: string[] = [];
    const tracker = trackRedisErrors(client, "session Redis", (line) =>
      lines.push(line),
    );

    client.emit(new Error("bad redis://u:hunter2@h"));
    expect(tracker.lastError()).toBe("bad redis://***@h");

    tracker.markConnected();
    client.emit(new Error("bad redis://u:hunter2@h"));
    expect(lines.join("")).not.toContain("hunter2");
  });
});

describe("connectStartupClients", () => {
  class FakeClient implements StartupRedis {
    destroyed = false;
    destroyCount = 0;
    constructor(private readonly connectResult: () => Promise<unknown>) {}
    connect = async () => this.connectResult();
    close = async () => undefined;
    destroy = () => {
      this.destroyed = true;
      this.destroyCount++;
    };
    on = () => this;
  }

  class FakeRelay {
    abandoned = false;
    constructor(
      readonly redis: FakeClient,
      private readonly connectResult: () => Promise<void> = async () =>
        undefined,
      private readonly last?: string,
    ) {}
    connect = async () => this.connectResult();
    abandon = async () => {
      this.abandoned = true;
    };
    lastError = () => this.last;
  }

  describe("with fake timers", () => {
    beforeEach(() => jest.useFakeTimers());
    afterEach(() => jest.useRealTimers());

    it("destroys the session Redis client again when its abandoned connect() finishes late", async () => {
      // Given: session Redis answers only after the startup timeout, as a late Redis Cluster discovery reply can.
      const late = deferred();
      const redis = new FakeClient(async () => late.promise);

      // When
      const attempt = connectStartupClients({
        governanceConfigured: false,
        createStore: () => undefined,
        createRedis: () => redis,
        createRelay: (client) => new FakeRelay(client),
        log: () => {},
      });
      const failed = expect(attempt).rejects.toThrow(
        "session Redis (APPSMITH_REDIS_URL): did not finish within 30 s",
      );

      await jest.advanceTimersByTimeAsync(STARTUP_CONNECT_TIMEOUT_MS);
      await failed;
      expect(redis.destroyCount).toBe(1);

      late.resolve();
      await flushPromises();

      // Then
      expect(redis.destroyCount).toBe(2);
    });

    it("names the relay subscriber's last error when the subscriber times out", async () => {
      const attempt = connectStartupClients({
        governanceConfigured: false,
        createStore: () => undefined,
        createRedis: () => new FakeClient(async () => undefined),
        createRelay: (client) =>
          new FakeRelay(
            client,
            async () => new Promise<void>(() => {}),
            "NOPERM this user has no permissions to run the 'subscribe' command",
          ),
        log: () => {},
      });
      const failed = expect(attempt).rejects.toThrow(
        "session relay subscriber (APPSMITH_REDIS_URL): did not finish within 30 s (last error: NOPERM this user has no permissions to run the 'subscribe' command)",
      );

      await jest.advanceTimersByTimeAsync(STARTUP_CONNECT_TIMEOUT_MS);
      await failed;
    });
  });

  class FakeStore {
    abandoned = false;
    constructor(private readonly connectResult: () => Promise<void>) {}
    connect = async () => this.connectResult();
    abandon = async () => {
      this.abandoned = true;
    };
  }

  it("recovers without a restart: a later attempt builds new clients and the failed ones are cleaned up", async () => {
    // Given: Redis does not resolve on the first attempt and is reachable on the second.
    const clients: FakeClient[] = [];
    const relays: FakeRelay[] = [];
    const lines: string[] = [];

    // When
    const result = await connectWithRetry(
      async () =>
        connectStartupClients({
          governanceConfigured: false,
          createStore: () => undefined,
          createRedis: () => {
            const client = new FakeClient(async () => {
              if (clients.length === 1) {
                throw new Error("getaddrinfo ENOTFOUND host.docker.internal");
              }
            });

            clients.push(client);

            return client;
          },
          createRelay: (redis) => {
            const relay = new FakeRelay(redis);

            relays.push(relay);

            return relay;
          },
          log: () => {},
        }),
      { log: (line) => lines.push(line), sleep: async () => {} },
    );

    // Then
    expect(clients).toHaveLength(2);
    expect(result?.redis).toBe(clients[1]);
    expect(result?.relay).toBe(relays[1]);
    expect(clients[0].destroyed).toBe(true);
    expect(relays[0].abandoned).toBe(true);
    expect(clients[1].destroyed).toBe(false);
    expect(lines).toEqual([
      "Appsmith MCP could not connect: session Redis (APPSMITH_REDIS_URL): getaddrinfo ENOTFOUND host.docker.internal. Retrying in 5 s (attempt 1).\n",
      "Appsmith MCP connected after 2 attempts\n",
    ]);
  });

  it("abandons the governance store and labels the error when its connection fails", async () => {
    const store = new FakeStore(async () => {
      throw new StartupConnectError(
        "governance MongoDB (APPSMITH_DB_URL)",
        "getaddrinfo ENOTFOUND db-host",
      );
    });
    const redis = new FakeClient(async () => undefined);

    await expect(
      connectStartupClients({
        governanceConfigured: true,
        createStore: () => store,
        createRedis: () => redis,
        createRelay: (client) => new FakeRelay(client),
        log: () => {},
      }),
    ).rejects.toThrow(
      "governance MongoDB (APPSMITH_DB_URL): getaddrinfo ENOTFOUND db-host",
    );
    expect(store.abandoned).toBe(true);
    expect(redis.destroyed).toBe(true);
  });

  it("refuses to start, without retrying, when governance was configured but no store is created", async () => {
    let attempts = 0;

    const error = await connectWithRetry(
      async () => {
        attempts++;

        return connectStartupClients({
          governanceConfigured: true,
          createStore: () => undefined,
          createRedis: () => new FakeClient(async () => undefined),
          createRelay: (client) => new FakeRelay(client),
          log: () => {},
        });
      },
      { log: () => {}, sleep: async () => {} },
    ).catch((e: unknown) => e as Error);

    expect(error).not.toBeInstanceOf(StartupConnectError);
    expect((error as Error).message).toBe(
      "governance was configured at startup but its store could not be created; refusing to start without it",
    );
    expect(attempts).toBe(1);
  });
});
