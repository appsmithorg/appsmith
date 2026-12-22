import { createHash, randomUUID } from "node:crypto";
import { MongoClient, type Collection } from "mongodb";
import { createClient, createCluster } from "redis";
import type { RelayRedis } from "../session/relay.js";
import type { SessionRedis } from "../session/store.js";
import {
  MONGO_STARTUP_TIMEOUT_MS,
  cleanUpAfterSettled,
  destroyRedisClient,
  trackRedisErrors,
  withStartupTimeout,
  type RedisErrorEvent,
  type RedisErrorTracker,
} from "../startup.js";

export interface McpChangeRecord {
  id: string;
  actorId: string;
  // The caller's Appsmith organization (tenant). Every read is scoped to it so that on a multi-org (EE)
  // deployment one tenant's admin can never see another tenant's change history — actorId (email/username) is only
  // unique PER organization (Migration067_UpdateUserEmailIndex), so neither the admin nor the actor reads are safe
  // without this scope. Optional only so records written before this field existed deserialize; such records carry
  // no org and are therefore invisible to every org-scoped read (fail-closed).
  organizationId?: string;
  entityKey: string;
  operation: string;
  revisionBefore: string;
  revisionAfter: string;
  createdAt: Date;
  expiresAt?: Date;
  rollback: Record<string, unknown>;
  summary: Record<string, unknown>;
}

export interface PreparedConfirmation {
  id: string;
  actorId: string;
  entityKey: string;
  operation: string;
  revision: string;
  digest: string;
  expiresAt: Date;
  // The preparer's organization. Used only to list a caller's pending confirmations: an actor id is unique per
  // organization, so a confirmation with no organization is never listed.
  organizationId?: string;
  // Facts the confirm step needs that the digest alone cannot carry back (e.g. the exact commit message and
  // branch the digest binds, and a display name for the prompt). Persisted WITH the one-time confirmation so
  // any replica can serve the confirm — never process memory. See DestructiveConfirmationBinding.context.
  context?: Record<string, unknown>;
}

// The definition behind a readable JS-object body (see rememberJsDefinition in builder/jsObject.ts). A readable body
// carries no marker, so the definition an agent edits is kept here, keyed by the SHA-256 of the exact body text.
// `definition` is the JSON text of the definition.
export interface McpJsDefinitionRecord {
  organizationId: string;
  codeHash: string;
  definition: string;
  createdAt: Date;
}

export interface McpGovernanceStore {
  acquireLock(entityKey: string, ttlMs: number): Promise<string | undefined>;
  releaseLock(entityKey: string, lockId: string): Promise<void>;
  createConfirmation(
    confirmation: PreparedConfirmation,
    ttlMs: number,
  ): Promise<void>;
  consumeConfirmation(id: string): Promise<PreparedConfirmation | undefined>;
  // NON-consuming read of a prepared confirmation [SECURITY F1]: lets the elicitation layer verify a confirmation
  // exists and belongs to the calling actor BEFORE prompting the human, without spending the one-time token.
  peekConfirmation(id: string): Promise<PreparedConfirmation | undefined>;
  // The unexpired, unconsumed confirmations this actor prepared, at most `limit`. Optional: a store without it
  // gives no list of pending approvals. The caller filters by organization.
  listConfirmations?(
    actorId: string,
    limit: number,
  ): Promise<PreparedConfirmation[]>;
  // Takes one confirmation out of the actor's list. The confirmation itself is not changed. Optional, as the list.
  unlistConfirmation?(actorId: string, id: string): Promise<void>;
  saveChange(change: McpChangeRecord): Promise<void>;
  // Every read is scoped to the caller's organization (tenant). getChange/listChanges are additionally actor-scoped
  // (a normal user sees only their own records); getAnyChange/listAllChanges are the admin cross-actor reads, gated
  // on isSuperUser at the tool layer. All four take organizationId because isSuperUser is a PER-ORG signal in EE
  // (MANAGE_ORGANIZATION on the caller's own org) and email/actorId is only per-org unique, so without the org
  // predicate one tenant's admin — or a colliding email — would read another tenant's history.
  getChange(
    id: string,
    actorId: string,
    organizationId: string,
  ): Promise<McpChangeRecord | undefined>;
  listChanges(
    actorId: string,
    organizationId: string,
    limit: number,
  ): Promise<McpChangeRecord[]>;
  getAnyChange(
    id: string,
    organizationId: string,
  ): Promise<McpChangeRecord | undefined>;
  listAllChanges(
    organizationId: string,
    limit: number,
  ): Promise<McpChangeRecord[]>;
  // Optional: a store without them makes the server keep writing JS objects in the original one-line layout, whose
  // marker carries the definition inside the body. Both are scoped to the caller's organization.
  saveJsDefinition?(record: McpJsDefinitionRecord): Promise<void>;
  findJsDefinitions?(
    organizationId: string,
    codeHashes: readonly string[],
  ): Promise<McpJsDefinitionRecord[]>;
}

const LOCK_PREFIX = "appsmith:mcp:lock:";
const CONFIRM_PREFIX = "appsmith:mcp:confirm:";
// One Redis set per actor with the ids of the confirmations the actor prepared. It is an index only: a listed id
// counts only while its confirmation key still exists. The key holds a hash of the actor id, not the id itself.
const CONFIRM_ACTOR_PREFIX = "appsmith:mcp:confirm-actor:";
// The index is a convenience, so it is bounded: at the cap it starts again from the new id. An id that leaves the
// index this way stays confirmable, and is only not listed.
const INDEX_MAX_IDS = 500;
const INDEX_ADD_SCRIPT =
  "if redis.call('scard', KEYS[1]) >= tonumber(ARGV[3]) then redis.call('del', KEYS[1]) end; redis.call('sadd', KEYS[1], ARGV[1]); redis.call('pexpire', KEYS[1], ARGV[2]); return 1";
const INDEX_MEMBERS_SCRIPT = "return redis.call('smembers', KEYS[1])";
const INDEX_REMOVE_SCRIPT = "return redis.call('srem', KEYS[1], ARGV[1])";

function confirmationIndexKey(actorId: string): string {
  return `${CONFIRM_ACTOR_PREFIX}${createHash("sha256").update(actorId, "utf8").digest("hex")}`;
}

const RELEASE_LOCK_SCRIPT =
  "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end";
const CONSUME_CONFIRMATION_SCRIPT =
  "local value = redis.call('get', KEYS[1]); if value then redis.call('del', KEYS[1]); end; return value";

// node-redis standalone vs cluster clients share this surface (connect/close/set/get/eval). Keep the store
// typed to the methods it actually calls so a redis-cluster:// URL can use createCluster without widening to any.
interface GovernanceRedis {
  connect(): Promise<unknown>;
  close(): Promise<unknown>;
  // Drops the socket and queued commands at once. Optional so test fakes need not provide it.
  destroy?(): void;
  set(
    key: string,
    value: string,
    options: { NX: true; PX: number },
  ): Promise<unknown>;
  get(key: string): Promise<string | null>;
  eval(
    script: string,
    options: { keys: string[]; arguments: string[] },
  ): Promise<unknown>;
}

// node-redis emits `error` for runtime socket failures (and reconnects on its own); with no listener the event
// throws and takes the process down, which under supervisord's retry budget can leave MCP in FATAL.
interface RedisEvents {
  on(event: RedisErrorEvent, listener: (error: Error) => void): unknown;
}

// Everything this package ever calls on a node-redis client (standalone or cluster): the governance subset above
// plus the session-store and relay subsets. One honest cast in createRedisClientFromUrl instead of one per consumer.
export type RedisConnection = GovernanceRedis &
  SessionRedis &
  RelayRedis &
  RedisEvents;

// JSON turns expiresAt into an ISO string; the confirm step compares it as a Date (readDestructiveConfirmation),
// so every read out of Redis revives it. A malformed stored value reads as missing (fail-closed).
function reviveConfirmation(value: string): PreparedConfirmation | undefined {
  let parsed: PreparedConfirmation;

  try {
    parsed = JSON.parse(value) as PreparedConfirmation;
  } catch {
    return undefined;
  }

  if (typeof parsed?.id !== "string" || typeof parsed.actorId !== "string") {
    return undefined;
  }

  const expiresAt = new Date(parsed.expiresAt);

  // An unparsable expiry would compare as "never expired" (NaN <= now is false); read it as missing instead.
  if (Number.isNaN(expiresAt.getTime())) return undefined;

  return { ...parsed, expiresAt };
}

// MCP owns these collections and keys. It never writes Appsmith product documents directly; it only records
// governance metadata around authorized REST mutations made by the MCP service.
export class MongoRedisGovernanceStore implements McpGovernanceStore {
  private readonly changes: Collection<McpChangeRecord>;
  private readonly jsDefinitions: Collection<McpJsDefinitionRecord>;
  // The connect() calls of the current startup attempt. See abandon().
  private mongoConnecting: Promise<unknown> | undefined;
  private redisConnecting: Promise<unknown> | undefined;

  constructor(
    private readonly mongo: MongoClient,
    private readonly redis: GovernanceRedis,
    // Defaults to undefined so mongo.db() honours the database named in the connection URI. Hardcoding
    // "appsmith" matches the bundled container but silently diverges on an external/Atlas deployment whose URI
    // names a different database — governance records would land in a stray db outside the operator's backups.
    databaseName?: string,
    // Supplies the last Redis error for the startup timeout message, and starts runtime error logging once
    // connected. Optional so tests can build a store from plain fakes.
    private readonly redisErrors?: RedisErrorTracker,
  ) {
    this.changes = mongo
      .db(databaseName)
      .collection<McpChangeRecord>("mcp_changes");
    this.jsDefinitions = mongo
      .db(databaseName)
      .collection<McpJsDefinitionRecord>("mcp_js_definitions");
  }

  // Rejects with a StartupConnectError that names MongoDB or Redis and the env var behind it, so an operator can
  // tell which URL to fix.
  async connect(): Promise<void> {
    this.mongoConnecting = this.mongo.connect();
    this.redisConnecting = this.redis.connect();
    await Promise.all([
      withStartupTimeout(
        this.mongoConnecting,
        "governance MongoDB (APPSMITH_DB_URL, or APPSMITH_MONGODB_URI when that is empty)",
        { timeoutMs: MONGO_STARTUP_TIMEOUT_MS },
      ),
      withStartupTimeout(
        this.redisConnecting,
        "governance Redis (APPSMITH_REDIS_URL)",
        { lastError: () => this.redisErrors?.lastError() },
      ),
    ]);
    this.redisErrors?.markConnected();
    // Org-prefixed so every read's organizationId predicate is index-covered. The actor-scoped read
    // (listChanges) uses the first; the admin cross-actor read (listAllChanges: org predicate only, sort by
    // createdAt desc) uses the second.
    await this.changes.createIndex({
      organizationId: 1,
      actorId: 1,
      createdAt: -1,
    });
    await this.changes.createIndex({ organizationId: 1, createdAt: -1 });
    // Point lookup for getChange/getAnyChange. Without it those reads can only use the organizationId prefix
    // and then filter, scanning the org's entire change history to find one id.
    await this.changes.createIndex({ organizationId: 1, id: 1 });
    // Reclaims records whose stamped expiresAt has passed (see DEFAULT_CHANGE_RETENTION_MS in coordinator.ts).
    // The coordinator MUST stamp expiresAt — Mongo's TTL silently skips documents that lack the field.
    await this.changes.createIndex({ expiresAt: 1 }, { expireAfterSeconds: 0 });
    // One record per organization and body. Records never expire: a JS object can stay unchanged for years, and
    // without its record it reads back as editor-authored.
    await this.jsDefinitions.createIndex(
      { organizationId: 1, codeHash: 1 },
      { unique: true },
    );
  }

  async close(): Promise<void> {
    await Promise.allSettled([this.mongo.close(), this.redis.close()]);
  }

  // Cleanup after a failed startup attempt. Unlike close(), it does not wait for Redis to answer queued commands,
  // which a server that accepts the connection but never replies would make wait forever.
  // A connect() that is still pending can finish later, for example when a mongodb+srv DNS lookup answers late. It
  // would then open sockets that nothing owns, so each client is closed again once its connect() settles.
  async abandon(): Promise<void> {
    cleanUpAfterSettled(this.mongoConnecting, async () => this.mongo.close());
    cleanUpAfterSettled(this.redisConnecting, async () =>
      destroyRedisClient(this.redis),
    );
    await Promise.allSettled([
      this.mongo.close(),
      destroyRedisClient(this.redis),
    ]);
  }

  async acquireLock(
    entityKey: string,
    ttlMs: number,
  ): Promise<string | undefined> {
    const lockId = randomUUID();
    const acquired = await this.redis.set(
      `${LOCK_PREFIX}${entityKey}`,
      lockId,
      {
        NX: true,
        PX: ttlMs,
      },
    );

    return acquired === "OK" ? lockId : undefined;
  }

  async releaseLock(entityKey: string, lockId: string): Promise<void> {
    await this.redis.eval(RELEASE_LOCK_SCRIPT, {
      keys: [`${LOCK_PREFIX}${entityKey}`],
      arguments: [lockId],
    });
  }

  async createConfirmation(
    confirmation: PreparedConfirmation,
    ttlMs: number,
  ): Promise<void> {
    const saved = await this.redis.set(
      `${CONFIRM_PREFIX}${confirmation.id}`,
      JSON.stringify(confirmation),
      { NX: true, PX: ttlMs },
    );

    if (saved !== "OK") {
      throw new Error("confirmation identifier collision");
    }

    // The index is a convenience for listing. A failure here must not fail the prepare: the confirmation itself
    // is saved and works without it.
    try {
      await this.redis.eval(INDEX_ADD_SCRIPT, {
        keys: [confirmationIndexKey(confirmation.actorId)],
        arguments: [confirmation.id, String(ttlMs), String(INDEX_MAX_IDS)],
      });
    } catch {
      // Not listed; still confirmable.
    }
  }

  async listConfirmations(
    actorId: string,
    limit: number,
  ): Promise<PreparedConfirmation[]> {
    const indexKey = confirmationIndexKey(actorId);
    const ids = await this.redis.eval(INDEX_MEMBERS_SCRIPT, {
      keys: [indexKey],
      arguments: [],
    });
    const found: PreparedConfirmation[] = [];

    for (const id of Array.isArray(ids) ? ids : []) {
      if (typeof id !== "string") continue;

      const confirmation = await this.peekConfirmation(id);

      if (confirmation === undefined) {
        // Consumed or expired: drop it from the index. A failed removal only leaves a stale id for the next list.
        await this.redis
          .eval(INDEX_REMOVE_SCRIPT, { keys: [indexKey], arguments: [id] })
          .catch(() => undefined);
        continue;
      }

      // The index key is a hash, so check the actor on the record itself.
      if (confirmation.actorId === actorId) found.push(confirmation);
    }

    // The caller filters further (by organization), so the limit applies to the sorted list, not to the scan.
    // The index holds at most INDEX_MAX_IDS ids, which bounds the scan.
    return found
      .sort((a, b) => a.expiresAt.getTime() - b.expiresAt.getTime())
      .slice(0, Math.max(limit, INDEX_MAX_IDS));
  }

  async unlistConfirmation(actorId: string, id: string): Promise<void> {
    await this.redis.eval(INDEX_REMOVE_SCRIPT, {
      keys: [confirmationIndexKey(actorId)],
      arguments: [id],
    });
  }

  async consumeConfirmation(
    id: string,
  ): Promise<PreparedConfirmation | undefined> {
    const value = await this.redis.eval(CONSUME_CONFIRMATION_SCRIPT, {
      keys: [`${CONFIRM_PREFIX}${id}`],
      arguments: [],
    });

    if (typeof value !== "string") return undefined;

    return reviveConfirmation(value);
  }

  async peekConfirmation(
    id: string,
  ): Promise<PreparedConfirmation | undefined> {
    // consumeConfirmation minus the delete: a plain GET, so the one-time token survives the read.
    const value = await this.redis.get(`${CONFIRM_PREFIX}${id}`);

    if (typeof value !== "string") return undefined;

    return reviveConfirmation(value);
  }

  async saveChange(change: McpChangeRecord): Promise<void> {
    await this.changes.insertOne(change);
  }

  async saveJsDefinition(record: McpJsDefinitionRecord): Promise<void> {
    // The same body always comes from the same definition, so an existing record is kept as it is.
    await this.jsDefinitions.updateOne(
      { organizationId: record.organizationId, codeHash: record.codeHash },
      { $setOnInsert: record },
      { upsert: true },
    );
  }

  async findJsDefinitions(
    organizationId: string,
    codeHashes: readonly string[],
  ): Promise<McpJsDefinitionRecord[]> {
    if (codeHashes.length === 0) return [];

    return this.jsDefinitions
      .find(
        { organizationId, codeHash: { $in: [...codeHashes] } },
        { projection: { _id: 0 } },
      )
      .toArray();
  }

  async getChange(
    id: string,
    actorId: string,
    organizationId: string,
  ): Promise<McpChangeRecord | undefined> {
    return (
      (await this.changes.findOne({ id, actorId, organizationId })) ?? undefined
    );
  }

  async listChanges(
    actorId: string,
    organizationId: string,
    limit: number,
  ): Promise<McpChangeRecord[]> {
    return this.changes
      .find({ actorId, organizationId })
      .sort({ createdAt: -1 })
      .limit(limit)
      .toArray();
  }

  async getAnyChange(
    id: string,
    organizationId: string,
  ): Promise<McpChangeRecord | undefined> {
    // Cross-actor but STILL org-scoped: an admin's isSuperUser is only per-org in EE, so the org predicate is what
    // keeps one tenant's admin from reading another tenant's record.
    return (await this.changes.findOne({ id, organizationId })) ?? undefined;
  }

  async listAllChanges(
    organizationId: string,
    limit: number,
  ): Promise<McpChangeRecord[]> {
    // No actorId filter (cross-actor admin audit) but scoped to the caller's organization — records from other
    // tenants, and pre-scope records that carry no organizationId, never match.
    return this.changes
      .find({ organizationId })
      .sort({ createdAt: -1 })
      .limit(limit)
      .toArray();
  }
}

// Governance needs a MongoDB connection. On `release`, APPSMITH_DB_URL is the Mongo URL, but on deployments where it
// points at Postgres (or the value is otherwise not a Mongo URL) handing it to `new MongoClient` would throw at
// startup. Treat the URL as Mongo only when its scheme is mongodb:/mongodb+srv:; otherwise skip governance (the same
// fail-safe as when the env vars are absent) so the server still starts with governed tools simply unavailable.
function isMongoUrl(url: string): boolean {
  return /^mongodb(\+srv)?:\/\//i.test(url.trim());
}

function redisScheme(url: string): string | undefined {
  return url
    .trim()
    .match(/^([a-z][a-z0-9+.-]*):\/\//i)?.[1]
    ?.toLowerCase();
}

// Java RedisConfig accepts redis / rediss / redis-cluster. node-redis createClient only accepts redis:// and
// rediss:// and throws TypeError("Invalid protocol") on redis-cluster://, which used to crash MCP at startup
// (Caddy then 502s /mcp). Adapt the cluster scheme for node-redis, securing credentialed URLs below, and skip
// governance for any other scheme.
export function createRedisClientFromUrl(
  redisUrl: string,
): RedisConnection | undefined {
  const trimmed = redisUrl.trim();
  const scheme = redisScheme(trimmed);

  if (scheme === "redis" || scheme === "rediss") {
    return createClient({ url: trimmed }) as RedisConnection;
  }

  if (scheme === "redis-cluster") {
    let clusterUrl: URL;
    let username: string;
    let password: string;

    try {
      clusterUrl = new URL(trimmed);
      username = decodeURIComponent(clusterUrl.username);
      password = decodeURIComponent(clusterUrl.password);
    } catch {
      return undefined;
    }

    const hasCredentials = username.length > 0 || password.length > 0;

    if (!hasCredentials) {
      return createCluster({
        rootNodes: [
          { url: trimmed.replace(/^redis-cluster:\/\//i, "redis://") },
        ],
      }) as RedisConnection;
    }

    // Credentials in a root-node URL apply only to topology discovery. Put them in defaults so every discovered
    // node authenticates, and require TLS for both the root and discovered nodes so credentials are never sent in
    // cleartext.
    clusterUrl.protocol = "rediss:";
    clusterUrl.username = "";
    clusterUrl.password = "";

    return createCluster({
      rootNodes: [{ url: clusterUrl.toString() }],
      defaults: {
        ...(username ? { username } : {}),
        ...(password ? { password } : {}),
        socket: { tls: true },
      },
    }) as RedisConnection;
  }

  return undefined;
}

export function createGovernanceStoreFromEnv():
  | MongoRedisGovernanceStore
  | undefined {
  // Same precedence as Java (`appsmith.db.url=${APPSMITH_DB_URL:${APPSMITH_MONGODB_URI}}`) and RTS:
  // product DB URL first, legacy Mongo URI only as fallback. Preferring MONGODB_URI used to ignore a
  // real APPSMITH_DB_URL and still connect to a leftover localhost Mongo URI from docker.env.
  const mongoUrl =
    process.env.APPSMITH_DB_URL || process.env.APPSMITH_MONGODB_URI;
  const redisUrl = process.env.APPSMITH_REDIS_URL;

  if (!mongoUrl || !redisUrl) return undefined;

  if (!isMongoUrl(mongoUrl)) {
    process.stderr.write(
      "Appsmith MCP governance disabled: the configured database URL is not a MongoDB URL " +
        "(expected mongodb:// or mongodb+srv://). Governed tools will be unavailable.\n",
    );

    return undefined;
  }

  const redis = createRedisClientFromUrl(redisUrl);

  if (!redis) {
    process.stderr.write(
      "Appsmith MCP governance disabled: the configured Redis URL is not a redis://, rediss://, or redis-cluster:// URL. " +
        "Governed tools will be unavailable.\n",
    );

    return undefined;
  }

  let mongo: MongoClient;

  try {
    mongo = new MongoClient(mongoUrl);
  } catch {
    // The driver's parse message can include the user name, for example "Username contains unescaped characters
    // <name>". Name the env var instead. Throwing exits the process at startup, as before.
    throw new Error(
      "APPSMITH_DB_URL (or APPSMITH_MONGODB_URI when that is empty) is not a valid MongoDB URL. " +
        "Check that the user name and password are URL-encoded.",
    );
  }

  return new MongoRedisGovernanceStore(
    mongo,
    redis,
    // databaseName: left to the URI on purpose. See the constructor.
    undefined,
    trackRedisErrors(redis, "governance Redis", (line) =>
      process.stderr.write(line),
    ),
  );
}
