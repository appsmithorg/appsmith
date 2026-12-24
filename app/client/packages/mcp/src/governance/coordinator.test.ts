import {
  DEFAULT_CHANGE_RETENTION_MS,
  DEFAULT_LOCK_TTL_MS,
  DestructiveConfirmationError,
  GovernanceLockError,
  GovernanceRevisionConflictError,
  McpGovernanceCoordinator,
} from "./coordinator.js";
import type {
  McpChangeRecord,
  McpGovernanceStore,
  PreparedConfirmation,
} from "./store.js";

class MemoryGovernanceStore implements McpGovernanceStore {
  readonly calls: string[] = [];
  readonly changes: McpChangeRecord[] = [];
  readonly confirmations = new Map<string, PreparedConfirmation>();
  lockId: string | undefined = "lock-1";

  async acquireLock(
    entityKey: string,
    ttlMs: number,
  ): Promise<string | undefined> {
    this.calls.push(`acquire:${entityKey}:${ttlMs}`);

    return this.lockId;
  }

  async releaseLock(entityKey: string, lockId: string): Promise<void> {
    this.calls.push(`release:${entityKey}:${lockId}`);
  }

  async createConfirmation(
    confirmation: PreparedConfirmation,
    ttlMs: number,
  ): Promise<void> {
    this.calls.push(`create-confirmation:${ttlMs}`);
    this.confirmations.set(confirmation.id, confirmation);
  }

  async consumeConfirmation(
    id: string,
  ): Promise<PreparedConfirmation | undefined> {
    this.calls.push(`consume-confirmation:${id}`);
    const confirmation = this.confirmations.get(id);

    this.confirmations.delete(id);

    return confirmation;
  }

  async peekConfirmation(
    id: string,
  ): Promise<PreparedConfirmation | undefined> {
    this.calls.push(`peek-confirmation:${id}`);

    return this.confirmations.get(id);
  }

  async saveChange(change: McpChangeRecord): Promise<void> {
    this.calls.push(`save-change:${change.id}`);
    this.changes.push(change);
  }

  async getChange(): Promise<McpChangeRecord | undefined> {
    return undefined;
  }

  async listChanges(): Promise<McpChangeRecord[]> {
    return this.changes;
  }

  async getAnyChange(): Promise<McpChangeRecord | undefined> {
    return undefined;
  }

  async listAllChanges(): Promise<McpChangeRecord[]> {
    return this.changes;
  }
}

const binding = {
  actorId: "user-1",
  entityKey: "application:app-1",
  operation: "delete",
  revision: "revision-1",
  digest: "digest-1",
};

function coordinator(store: MemoryGovernanceStore): McpGovernanceCoordinator {
  return new McpGovernanceCoordinator(store, {
    lockTtlMs: 1_000,
    confirmationTtlMs: 2_000,
    changeRetentionMs: 60_000,
    now: () => new Date("2026-07-12T00:00:00.000Z"),
    createId: jest
      .fn()
      .mockReturnValueOnce("change-1")
      .mockReturnValueOnce("confirm-1"),
  });
}

describe("McpGovernanceCoordinator.execute", () => {
  it("locks, mutates, records the completed change, then releases the lock", async () => {
    const store = new MemoryGovernanceStore();
    const result = await coordinator(store).execute({
      actorId: "user-1",
      organizationId: "org-1",
      entityKey: "application:app-1",
      operation: "update",
      expectedRevision: "revision-1",
      currentRevision: "revision-1",
      mutate: async () => {
        expect(store.calls).toEqual(["acquire:application:app-1:1000"]);

        return {
          value: { updated: true },
          revisionAfter: "revision-2",
          rollback: { previousName: "Old" },
          summary: { name: "New" },
        };
      },
    });

    expect(result).toEqual({ value: { updated: true }, changeId: "change-1" });
    expect(store.changes).toEqual([
      {
        id: "change-1",
        actorId: "user-1",
        organizationId: "org-1",
        entityKey: "application:app-1",
        operation: "update",
        revisionBefore: "revision-1",
        revisionAfter: "revision-2",
        createdAt: new Date("2026-07-12T00:00:00.000Z"),
        expiresAt: new Date("2026-07-12T00:01:00.000Z"),
        rollback: { previousName: "Old" },
        summary: { name: "New" },
      },
    ]);
    expect(store.calls).toEqual([
      "acquire:application:app-1:1000",
      "save-change:change-1",
      "release:application:app-1:lock-1",
    ]);
  });

  it("stamps expiresAt on every change so the store's TTL index can reclaim it", async () => {
    const store = new MemoryGovernanceStore();
    const createdAt = new Date("2026-07-12T00:00:00.000Z");
    // Deliberately constructed WITHOUT changeRetentionMs, so this pins the shipped default rather than a
    // test-only value. Mongo's TTL silently skips documents missing expiresAt, so an unstamped record would
    // live forever — and each one carries a full rollback blob.
    const subject = new McpGovernanceCoordinator(store, {
      lockTtlMs: 1_000,
      now: () => createdAt,
      createId: () => "change-ttl",
    });

    await subject.execute({
      actorId: "user-1",
      organizationId: "org-1",
      entityKey: "application:app-1",
      operation: "update",
      expectedRevision: "revision-1",
      currentRevision: "revision-1",
      mutate: async () => ({ value: {}, revisionAfter: "revision-2" }),
    });

    expect(store.changes).toHaveLength(1);

    const saved = store.changes[0];

    expect(saved.expiresAt).toBeInstanceOf(Date);
    expect(saved.expiresAt!.getTime()).toBe(
      createdAt.getTime() + DEFAULT_CHANGE_RETENTION_MS,
    );
    expect(saved.expiresAt!.getTime()).toBeGreaterThan(
      saved.createdAt.getTime(),
    );
  });

  it("holds the lock longer than the slowest governed mutation", () => {
    // The lock is held across mutate(); create_branch is the slowest governed path (a 30s refs re-read, then a
    // 120s create-ref, in app.ts). A shorter lock expires underneath a running mutation and lets a second agent in.
    expect(DEFAULT_LOCK_TTL_MS).toBeGreaterThan(150 * 1000);
  });

  it("rejects a missing lock without invoking the mutation", async () => {
    const store = new MemoryGovernanceStore();

    store.lockId = undefined;
    const mutate = jest.fn();

    await expect(
      coordinator(store).execute({
        actorId: "user-1",
        organizationId: "org-1",
        entityKey: "application:app-1",
        operation: "update",
        expectedRevision: "revision-1",
        currentRevision: "revision-1",
        mutate,
      }),
    ).rejects.toBeInstanceOf(GovernanceLockError);

    expect(mutate).not.toHaveBeenCalled();
    expect(store.calls).toEqual(["acquire:application:app-1:1000"]);
  });

  it("rejects a stale revision and releases the acquired lock", async () => {
    const store = new MemoryGovernanceStore();
    const mutate = jest.fn();

    await expect(
      coordinator(store).execute({
        actorId: "user-1",
        organizationId: "org-1",
        entityKey: "application:app-1",
        operation: "update",
        expectedRevision: "revision-1",
        currentRevision: "revision-2",
        mutate,
      }),
    ).rejects.toBeInstanceOf(GovernanceRevisionConflictError);

    expect(mutate).not.toHaveBeenCalled();
    expect(store.changes).toEqual([]);
    expect(store.calls).toEqual([
      "acquire:application:app-1:1000",
      "release:application:app-1:lock-1",
    ]);
  });

  it("releases the lock when the mutation fails", async () => {
    const store = new MemoryGovernanceStore();

    await expect(
      coordinator(store).execute({
        actorId: "user-1",
        organizationId: "org-1",
        entityKey: "application:app-1",
        operation: "update",
        expectedRevision: "revision-1",
        currentRevision: "revision-1",
        mutate: async () => {
          throw new Error("mutation failed");
        },
      }),
    ).rejects.toThrow("mutation failed");

    expect(store.changes).toEqual([]);
    expect(store.calls).toEqual([
      "acquire:application:app-1:1000",
      "release:application:app-1:lock-1",
    ]);
  });
});

describe("destructive confirmations", () => {
  it("prepares and consumes a confirmation bound to its destructive operation", async () => {
    const store = new MemoryGovernanceStore();
    const service = coordinator(store);

    const confirmation = await service.prepareDestructiveConfirmation(binding);
    const consumed = await service.consumeDestructiveConfirmation({
      confirmationId: confirmation.id,
      ...binding,
    });

    expect(confirmation).toEqual({
      id: "change-1",
      ...binding,
      expiresAt: new Date("2026-07-12T00:00:02.000Z"),
    });
    expect(consumed).toEqual(confirmation);
    expect(store.calls).toEqual([
      "create-confirmation:2000",
      "consume-confirmation:change-1",
    ]);
  });

  it("rejects mismatches and prevents replay after consumption", async () => {
    const store = new MemoryGovernanceStore();
    const service = coordinator(store);
    const confirmation = await service.prepareDestructiveConfirmation(binding);

    await expect(
      service.consumeDestructiveConfirmation({
        confirmationId: confirmation.id,
        ...binding,
        digest: "different-digest",
      }),
    ).rejects.toBeInstanceOf(DestructiveConfirmationError);

    await expect(
      service.consumeDestructiveConfirmation({
        confirmationId: confirmation.id,
        ...binding,
      }),
    ).rejects.toBeInstanceOf(DestructiveConfirmationError);
  });

  it("confirmationBelongsTo: true only for the preparing actor, via a NON-consuming peek [security F1]", async () => {
    const store = new MemoryGovernanceStore();
    const service = coordinator(store);
    const confirmation = await service.prepareDestructiveConfirmation(binding);

    // Never issued: false, without consuming anything.
    expect(await service.confirmationBelongsTo("forged-id", "user-1")).toBe(
      false,
    );
    // Prepared by a different actor: false.
    expect(
      await service.confirmationBelongsTo(confirmation.id, "someone-else"),
    ).toBe(false);
    // The owner: true — and the peek left the one-time token intact and consumable.
    expect(
      await service.confirmationBelongsTo(confirmation.id, binding.actorId),
    ).toBe(true);
    expect(store.confirmations.has(confirmation.id)).toBe(true);
    await expect(
      service.consumeDestructiveConfirmation({
        confirmationId: confirmation.id,
        ...binding,
      }),
    ).resolves.toEqual(confirmation);
  });

  it("readDestructiveConfirmation: returns the stored context to the owner only, without consuming", async () => {
    const store = new MemoryGovernanceStore();
    const service = coordinator(store);
    const context = { branch: "mcp/fix-1", message: "Fix orders" };
    const confirmation = await service.prepareDestructiveConfirmation({
      ...binding,
      context,
    });

    expect(confirmation.context).toEqual(context);
    expect(
      await service.readDestructiveConfirmation("forged-id", binding.actorId),
    ).toBeUndefined();
    expect(
      await service.readDestructiveConfirmation(
        confirmation.id,
        "someone-else",
      ),
    ).toBeUndefined();

    const read = await service.readDestructiveConfirmation(
      confirmation.id,
      binding.actorId,
    );

    expect(read?.context).toEqual(context);
    expect(read?.expiresAt).toBeInstanceOf(Date);
    // Non-consuming: the token is still there for the confirm step.
    expect(store.confirmations.has(confirmation.id)).toBe(true);
  });

  it("discardDestructiveConfirmation: only the owner can drop a token, and it is then gone", async () => {
    const store = new MemoryGovernanceStore();
    const service = coordinator(store);
    const confirmation = await service.prepareDestructiveConfirmation(binding);

    await service.discardDestructiveConfirmation(
      confirmation.id,
      "someone-else",
    );
    expect(store.confirmations.has(confirmation.id)).toBe(true);

    await service.discardDestructiveConfirmation(
      confirmation.id,
      binding.actorId,
    );
    expect(store.confirmations.has(confirmation.id)).toBe(false);
    // Unknown ids are a no-op.
    await expect(
      service.discardDestructiveConfirmation("forged-id", binding.actorId),
    ).resolves.toBeUndefined();
  });
});

describe("the life of a prepared confirmation", () => {
  const binding = {
    actorId: "user@appsmith.com",
    entityKey: "application:app1",
    operation: "publish",
    revision: "r1",
    digest: "d1",
  };

  it("is 15 minutes when nothing is set", async () => {
    const now = new Date("2026-07-12T00:00:00.000Z");
    const coordinator = new McpGovernanceCoordinator(
      new MemoryGovernanceStore(),
      { now: () => now },
    );
    const confirmation =
      await coordinator.prepareDestructiveConfirmation(binding);

    expect(confirmation.expiresAt.getTime() - now.getTime()).toBe(15 * 60_000);
    expect(coordinator.confirmationLifetimeMs).toBe(15 * 60_000);
  });

  it("follows the configured value", async () => {
    const now = new Date("2026-07-12T00:00:00.000Z");
    const coordinator = new McpGovernanceCoordinator(
      new MemoryGovernanceStore(),
      { now: () => now, confirmationTtlMs: 120_000 },
    );
    const confirmation =
      await coordinator.prepareDestructiveConfirmation(binding);

    expect(confirmation.expiresAt.getTime() - now.getTime()).toBe(120_000);
  });

  it("gives no list of pending confirmations when the store keeps none", async () => {
    const coordinator = new McpGovernanceCoordinator(
      new MemoryGovernanceStore(),
    );

    expect(
      await coordinator.listPendingConfirmations(
        "user@appsmith.com",
        "org1",
        10,
      ),
    ).toBeUndefined();
  });

  it("filters pending confirmations by organization before it applies the limit", async () => {
    const at = (minutes: number) => new Date(Date.now() + minutes * 60_000);
    const entry = (id: string, organizationId: string, minutes: number) => ({
      id,
      actorId: "user@appsmith.com",
      organizationId,
      entityKey: "page:a:p",
      operation: "delete_page",
      revision: "r",
      digest: "d",
      expiresAt: at(minutes),
    });
    const listed = [
      entry("b1", "org-b", 1),
      entry("b2", "org-b", 2),
      entry("b3", "org-b", 3),
      entry("a1", "org-a", 4),
      entry("old", "org-a", -1),
    ];
    const store = Object.assign(new MemoryGovernanceStore(), {
      listConfirmations: async () => listed,
    });
    const coordinator = new McpGovernanceCoordinator(store);

    expect(
      (
        await coordinator.listPendingConfirmations(
          "user@appsmith.com",
          "org-a",
          2,
        )
      )?.map((confirmation) => confirmation.id),
    ).toEqual(["a1"]);
    expect(
      (
        await coordinator.listPendingConfirmations(
          "user@appsmith.com",
          "org-b",
          2,
        )
      )?.map((confirmation) => confirmation.id),
    ).toEqual(["b1", "b2"]);
  });
});
