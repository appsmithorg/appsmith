import type { MongoClient } from "mongodb";
import {
  createGovernanceStoreFromEnv,
  createRedisClientFromUrl,
  MongoRedisGovernanceStore,
  type PreparedConfirmation,
} from "./store.js";
import { StartupConnectError } from "../startup.js";

describe("MongoRedisGovernanceStore confirmation reads", () => {
  // The Mongo side is never touched by the confirmation reads; the constructor only resolves the collection.
  const mongo = {
    db: () => ({ collection: () => ({}) }),
  } as unknown as MongoClient;
  const stored: PreparedConfirmation = {
    id: "conf-1",
    actorId: "user-1",
    entityKey: "application:app1",
    operation: "commit",
    revision: "rev-1",
    digest: "digest-1",
    expiresAt: new Date("2026-09-24T12:00:00.000Z"),
    context: { branch: "mcp/fix-1", message: "Fix orders" },
  };

  function storeWith(value: string | null) {
    const redis = {
      connect: async () => undefined,
      close: async () => undefined,
      set: async () => "OK",
      get: async () => value,
      eval: async () => value,
    };

    return new MongoRedisGovernanceStore(mongo, redis as never);
  }

  it("revives expiresAt as a Date and carries the context through the JSON round trip", async () => {
    const store = storeWith(JSON.stringify(stored));

    for (const read of [
      await store.peekConfirmation("conf-1"),
      await store.consumeConfirmation("conf-1"),
    ]) {
      expect(read?.expiresAt).toBeInstanceOf(Date);
      expect(read?.expiresAt.getTime()).toBe(stored.expiresAt.getTime());
      expect(read?.context).toEqual(stored.context);
      expect(read?.actorId).toBe("user-1");
    }
  });

  it("reads a missing or malformed confirmation as absent", async () => {
    expect(await storeWith(null).peekConfirmation("conf-1")).toBeUndefined();
    expect(await storeWith("{oops").peekConfirmation("conf-1")).toBeUndefined();
    expect(
      await storeWith(JSON.stringify({ id: 1 })).peekConfirmation("conf-1"),
    ).toBeUndefined();
  });
});

describe("MongoRedisGovernanceStore list of pending confirmations", () => {
  const mongo = {
    db: () => ({ collection: () => ({}) }),
  } as unknown as MongoClient;
  const confirmation = (
    id: string,
    actorId: string,
    minutes: number,
  ): PreparedConfirmation => ({
    id,
    actorId,
    organizationId: "org1",
    entityKey: "page:app1:p1",
    operation: "delete_page",
    revision: "rev-1",
    digest: "digest-1",
    expiresAt: new Date(Date.UTC(2026, 8, 24, 12, minutes)),
  });

  // A Redis fake that runs the index scripts by what they call: sadd with a cap, smembers, srem.
  function fakeRedis(options: {
    failIndexAdd?: boolean;
    failRemove?: boolean;
  }) {
    const values = new Map<string, string>();
    const sets = new Map<string, Set<string>>();
    const redis = {
      values,
      sets,
      connect: async () => undefined,
      close: async () => undefined,
      set: async (key: string, value: string) => {
        values.set(key, value);

        return "OK";
      },
      get: async (key: string) => values.get(key) ?? null,
      eval: async (
        script: string,
        input: { keys: string[]; arguments: string[] },
      ) => {
        const [key] = input.keys;
        const set = sets.get(key) ?? new Set<string>();

        if (script.includes("sadd")) {
          if (options.failIndexAdd) throw new Error("redis is down");

          if (set.size >= Number(input.arguments[2])) set.clear();

          set.add(input.arguments[0]);
          sets.set(key, set);

          return 1;
        }

        if (script.includes("smembers")) return [...set];

        if (script.includes("srem")) {
          if (options.failRemove) throw new Error("redis is down");

          return set.delete(input.arguments[0]) ? 1 : 0;
        }

        throw new Error(`unexpected script: ${script}`);
      },
    };

    return {
      redis,
      store: new MongoRedisGovernanceStore(mongo, redis as never),
    };
  }

  it("lists what one actor prepared, soonest to expire first, under a hashed key", async () => {
    const { redis, store } = fakeRedis({});

    await store.createConfirmation(confirmation("late", "user-1", 9), 60_000);
    await store.createConfirmation(confirmation("soon", "user-1", 3), 60_000);
    await store.createConfirmation(confirmation("other", "user-2", 1), 60_000);

    expect(
      (await store.listConfirmations("user-1", 50)).map((entry) => entry.id),
    ).toEqual(["soon", "late"]);
    expect([...redis.sets.keys()].join(" ")).not.toContain("user-1");
    expect(redis.sets.size).toBe(2);
  });

  it("saves the confirmation when the index cannot be written", async () => {
    const { store } = fakeRedis({ failIndexAdd: true });

    await store.createConfirmation(confirmation("c1", "user-1", 5), 60_000);

    expect((await store.peekConfirmation("c1"))?.id).toBe("c1");
    expect(await store.listConfirmations("user-1", 50)).toEqual([]);
  });

  it("drops an id whose confirmation is gone, and answers when the removal fails", async () => {
    const { redis, store } = fakeRedis({});

    await store.createConfirmation(confirmation("gone", "user-1", 5), 60_000);
    await store.createConfirmation(confirmation("kept", "user-1", 6), 60_000);
    redis.values.delete("appsmith:mcp:confirm:gone");

    expect(
      (await store.listConfirmations("user-1", 50)).map((entry) => entry.id),
    ).toEqual(["kept"]);
    expect([...redis.sets.values()][0]).toEqual(new Set(["kept"]));

    const failing = fakeRedis({ failRemove: true });

    await failing.store.createConfirmation(
      confirmation("gone", "user-1", 5),
      60_000,
    );
    failing.redis.values.delete("appsmith:mcp:confirm:gone");

    expect(await failing.store.listConfirmations("user-1", 50)).toEqual([]);
  });

  it("does not list a record another actor wrote into the index", async () => {
    const { redis, store } = fakeRedis({});

    await store.createConfirmation(confirmation("mine", "user-1", 5), 60_000);
    await store.createConfirmation(confirmation("theirs", "user-2", 5), 60_000);

    // Put the other actor's id into this actor's index.
    for (const set of redis.sets.values()) set.add("theirs");

    expect(
      (await store.listConfirmations("user-1", 50)).map((entry) => entry.id),
    ).toEqual(["mine"]);
  });

  it("keeps the index at 500 ids, and takes one id out on request", async () => {
    const { redis, store } = fakeRedis({});

    for (let i = 0; i < 501; i += 1) {
      await store.createConfirmation(
        confirmation(`c${i}`, "user-1", 5),
        60_000,
      );
    }

    expect([...redis.sets.values()][0].size).toBe(1);

    await store.unlistConfirmation("user-1", "c500");

    expect(await store.listConfirmations("user-1", 50)).toEqual([]);
    expect((await store.peekConfirmation("c500"))?.id).toBe("c500");
  });
});

describe("MongoRedisGovernanceStore JS definitions", () => {
  // Records the calls each collection receives; mcp_changes and mcp_js_definitions are told apart by name.
  function storeWithCollections() {
    const calls: { collection: string; method: string; args: unknown[] }[] = [];
    const collection = (name: string) => ({
      createIndex: async (...args: unknown[]) => {
        calls.push({ collection: name, method: "createIndex", args });
      },
      updateOne: async (...args: unknown[]) => {
        calls.push({ collection: name, method: "updateOne", args });
      },
      find: (...args: unknown[]) => {
        calls.push({ collection: name, method: "find", args });

        return { toArray: async () => [] };
      },
    });
    const mongo = {
      connect: async () => undefined,
      db: () => ({ collection }),
    } as unknown as MongoClient;
    const redis = { connect: async () => undefined };

    return {
      calls,
      store: new MongoRedisGovernanceStore(mongo, redis as never),
    };
  }

  it("creates a unique index on organization and body hash", async () => {
    const { calls, store } = storeWithCollections();

    await store.connect();

    expect(calls).toContainEqual({
      collection: "mcp_js_definitions",
      method: "createIndex",
      args: [{ organizationId: 1, codeHash: 1 }, { unique: true }],
    });
    // No TTL on definitions: a JS object can stay unchanged for years.
    expect(
      calls.some(
        (c) =>
          c.collection === "mcp_js_definitions" &&
          JSON.stringify(c.args).includes("expireAfterSeconds"),
      ),
    ).toBe(false);
  });

  it("inserts a record once, keeping the first, and looks records up within one organization", async () => {
    const { calls, store } = storeWithCollections();
    const record = {
      organizationId: "org1",
      codeHash: "h1",
      definition: "{}",
      createdAt: new Date(0),
    };

    await store.saveJsDefinition(record);
    await store.findJsDefinitions("org1", ["h1", "h2"]);
    expect(await store.findJsDefinitions("org1", [])).toEqual([]);

    expect(calls).toEqual([
      {
        collection: "mcp_js_definitions",
        method: "updateOne",
        args: [
          { organizationId: "org1", codeHash: "h1" },
          { $setOnInsert: record },
          { upsert: true },
        ],
      },
      {
        collection: "mcp_js_definitions",
        method: "find",
        args: [
          { organizationId: "org1", codeHash: { $in: ["h1", "h2"] } },
          { projection: { _id: 0 } },
        ],
      },
    ]);
  });
});

interface RedisClusterTestOptions {
  rootNodes: Array<{ url?: string }>;
  defaults?: {
    username?: string;
    password?: string;
    socket?: { tls?: boolean };
  };
}

function clusterOptions(redisUrl: string): RedisClusterTestOptions {
  const client = createRedisClientFromUrl(redisUrl) as unknown as {
    _options: RedisClusterTestOptions;
  };

  return client._options;
}

describe("createRedisClientFromUrl", () => {
  it("propagates ACL credentials and TLS to every cluster node", () => {
    expect(
      clusterOptions(
        "redis-cluster://appsmith:p%40ssword@clustercfg.example.cache.amazonaws.com:6379",
      ),
    ).toMatchObject({
      rootNodes: [
        {
          url: "rediss://clustercfg.example.cache.amazonaws.com:6379",
        },
      ],
      defaults: {
        username: "appsmith",
        password: "p@ssword",
        socket: { tls: true },
      },
    });
  });

  it("secures password-only cluster URLs without forcing an empty ACL username", () => {
    expect(
      clusterOptions(
        "redis-cluster://:secret@clustercfg.example.cache.amazonaws.com:6379",
      ),
    ).toMatchObject({
      rootNodes: [
        {
          url: "rediss://clustercfg.example.cache.amazonaws.com:6379",
        },
      ],
      defaults: {
        password: "secret",
        socket: { tls: true },
      },
    });
  });

  it("rejects cluster credentials that cannot be safely parsed", () => {
    expect(
      createRedisClientFromUrl(
        "redis-cluster://appsmith:%ZZ@clustercfg.example.cache.amazonaws.com:6379",
      ),
    ).toBeUndefined();
  });
});

// Unit coverage for the env-driven governance-store factory. MongoClient/redis clients do not open a connection at
// construction time, so these assertions never touch the network — they only exercise the URL-scheme fail-safe.
describe("createGovernanceStoreFromEnv", () => {
  const ENV_KEYS = [
    "APPSMITH_MONGODB_URI",
    "APPSMITH_DB_URL",
    "APPSMITH_REDIS_URL",
  ] as const;
  const saved: Record<string, string | undefined> = {};

  beforeEach(() => {
    for (const key of ENV_KEYS) {
      saved[key] = process.env[key];
      delete process.env[key];
    }
  });

  afterEach(() => {
    for (const key of ENV_KEYS) {
      if (saved[key] === undefined) delete process.env[key];
      else process.env[key] = saved[key];
    }
  });

  it("returns undefined when the mongo/redis env vars are absent", () => {
    expect(createGovernanceStoreFromEnv()).toBeUndefined();
  });

  it("names the env var, not the user name, when the MongoDB URL does not parse", () => {
    process.env.APPSMITH_DB_URL = "mongodb://jane/doe:pw@db-host/appsmith";
    process.env.APPSMITH_REDIS_URL = "redis://redis-host:6379";

    expect(() => createGovernanceStoreFromEnv()).toThrow(
      "APPSMITH_DB_URL (or APPSMITH_MONGODB_URI when that is empty) is not a valid MongoDB URL. " +
        "Check that the user name and password are URL-encoded.",
    );
    expect(() => createGovernanceStoreFromEnv()).not.toThrow(/jane/);
  });

  it("skips governance (does not throw) when the DB URL is not a Mongo URL", () => {
    // APPSMITH_DB_URL points at Postgres on some deployments; handing that to MongoClient would throw at startup.
    process.env.APPSMITH_DB_URL =
      "postgresql://user:pass@localhost:5432/appsmith";
    process.env.APPSMITH_REDIS_URL = "redis://127.0.0.1:6379";

    expect(() => createGovernanceStoreFromEnv()).not.toThrow();
    expect(createGovernanceStoreFromEnv()).toBeUndefined();
  });

  it("prefers APPSMITH_DB_URL over APPSMITH_MONGODB_URI when both are set", () => {
    // A leftover docker.env Mongo URI must not override the product DB URL (Java/RTS order).
    process.env.APPSMITH_DB_URL =
      "postgresql://user:pass@localhost:5432/appsmith";
    process.env.APPSMITH_MONGODB_URI = "mongodb://127.0.0.1:27017/appsmith";
    process.env.APPSMITH_REDIS_URL = "redis://127.0.0.1:6379";

    expect(createGovernanceStoreFromEnv()).toBeUndefined();
  });

  it("builds a store when the DB URL is a MongoDB URL", () => {
    process.env.APPSMITH_MONGODB_URI = "mongodb://127.0.0.1:27017/appsmith";
    process.env.APPSMITH_REDIS_URL = "redis://127.0.0.1:6379";

    expect(createGovernanceStoreFromEnv()).toBeDefined();
  });

  it("accepts a mongodb+srv URL", () => {
    process.env.APPSMITH_MONGODB_URI =
      "mongodb+srv://user:pass@cluster.example.net/appsmith";
    process.env.APPSMITH_REDIS_URL = "redis://127.0.0.1:6379";

    expect(createGovernanceStoreFromEnv()).toBeDefined();
  });

  it("builds a store for a redis-cluster URL instead of throwing Invalid protocol", () => {
    // Cloud / ElastiCache cluster mode uses redis-cluster://, which Java RedisConfig rewrites. node-redis
    // createClient rejects that scheme with TypeError("Invalid protocol") and used to crash MCP startup.
    process.env.APPSMITH_MONGODB_URI = "mongodb://127.0.0.1:27017/appsmith";
    process.env.APPSMITH_REDIS_URL =
      "redis-cluster://:secret@clustercfg.example.cache.amazonaws.com:6379";

    expect(() => createGovernanceStoreFromEnv()).not.toThrow();
    expect(createGovernanceStoreFromEnv()).toBeDefined();
  });

  it("builds a store for a rediss URL", () => {
    process.env.APPSMITH_MONGODB_URI = "mongodb://127.0.0.1:27017/appsmith";
    process.env.APPSMITH_REDIS_URL = "rediss://:secret@127.0.0.1:6379";

    expect(createGovernanceStoreFromEnv()).toBeDefined();
  });

  it("skips governance (does not throw) when the Redis URL scheme is unsupported", () => {
    process.env.APPSMITH_MONGODB_URI = "mongodb://127.0.0.1:27017/appsmith";
    process.env.APPSMITH_REDIS_URL = "http://127.0.0.1:6379";

    expect(() => createGovernanceStoreFromEnv()).not.toThrow();
    expect(createGovernanceStoreFromEnv()).toBeUndefined();
  });
});

describe("MongoRedisGovernanceStore connect", () => {
  function storeWith(
    mongoConnect: () => Promise<unknown>,
    redisConnect: () => Promise<unknown> = async () => undefined,
  ) {
    const mongo = {
      db: () => ({ collection: () => ({ createIndex: async () => "ok" }) }),
      connect: mongoConnect,
      close: jest.fn(async () => undefined),
    };
    const redis = {
      connect: redisConnect,
      close: jest.fn(async () => undefined),
      destroy: jest.fn(),
      set: async () => "OK",
      get: async () => null,
      eval: async () => null,
    };
    const store = new MongoRedisGovernanceStore(
      mongo as unknown as MongoClient,
      redis as unknown as ConstructorParameters<
        typeof MongoRedisGovernanceStore
      >[1],
    );

    return { mongo, redis, store };
  }

  it("names Redis and its env var when the governance Redis connection fails", async () => {
    const { store } = storeWith(
      async () => undefined,
      async () => {
        throw new Error("WRONGPASS invalid username-password pair");
      },
    );

    await expect(store.connect()).rejects.toThrow(
      new StartupConnectError(
        "governance Redis (APPSMITH_REDIS_URL)",
        "WRONGPASS invalid username-password pair",
      ),
    );
  });

  it("abandon() closes MongoDB and destroys Redis without waiting for it to answer", async () => {
    const { mongo, redis, store } = storeWith(async () => undefined);

    await store.abandon();

    expect(mongo.close).toHaveBeenCalledTimes(1);
    expect(redis.destroy).toHaveBeenCalledTimes(1);
    expect(redis.close).not.toHaveBeenCalled();
  });

  it("closes MongoDB again when an abandoned connect() finishes late", async () => {
    // Given: governance Redis fails while a mongodb+srv DNS lookup is still pending.
    let finishMongo: () => void = () => {};
    const { mongo, store } = storeWith(
      async () =>
        new Promise<void>((resolve) => {
          finishMongo = resolve;
        }),
      async () => {
        throw new Error("ECONNREFUSED");
      },
    );

    await expect(store.connect()).rejects.toThrow("ECONNREFUSED");

    // When
    await store.abandon();
    expect(mongo.close).toHaveBeenCalledTimes(1);
    finishMongo();

    for (let i = 0; i < 10; i++) await Promise.resolve();

    // Then
    expect(mongo.close).toHaveBeenCalledTimes(2);
  });

  it("names MongoDB and its env var when the MongoDB host does not resolve", async () => {
    const { store } = storeWith(async () => {
      throw new Error("getaddrinfo ENOTFOUND host.docker.internal");
    });

    await expect(store.connect()).rejects.toThrow(
      new StartupConnectError(
        "governance MongoDB (APPSMITH_DB_URL, or APPSMITH_MONGODB_URI when that is empty)",
        "getaddrinfo ENOTFOUND host.docker.internal",
      ),
    );
  });

  it("connects when MongoDB and Redis are reachable", async () => {
    await expect(
      storeWith(async () => undefined).store.connect(),
    ).resolves.toBe(undefined);
  });
});
