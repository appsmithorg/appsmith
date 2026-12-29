import supertest from "supertest";
import { createMcpHttpServer, type AppsmithApi } from "./app.js";
import { fingerprintDsl } from "./builder/semantic.js";
import {
  extensionLayoutWriteRefusal as defaultRefusal,
  type LayoutWriteRefusalInput,
} from "./ce/extensions/tools.js";
import { McpGovernanceCoordinator } from "./governance/coordinator.js";
import type {
  McpChangeRecord,
  McpGovernanceStore,
  PreparedConfirmation,
} from "./governance/store.js";

// The seam that lets an edition refuse a layout write to a page that its own tools handle. app.ts reads it through
// ee/extensions/tools.ts, so that module is replaced here. Each test sets what the seam answers.
const mockRefusal = jest.fn<
  Promise<string | undefined>,
  [LayoutWriteRefusalInput]
>();

jest.mock("./ee/extensions/tools", () => ({
  ...jest.requireActual("./ee/extensions/tools"),
  extensionLayoutWriteRefusal: async (input: LayoutWriteRefusalInput) =>
    mockRefusal(input),
}));

const API_BASE_URL = "https://appsmith.example";
const MESSAGE =
  "This page is handled by other tools. Use those tools to change it.";
const REFUSAL = { error: MESSAGE, code: "layout_write_refused" };
// The answer when the seam fails, or answers something that is not a message.
const GENERAL_REFUSAL = {
  error: "This tool cannot change the layout of this page.",
  code: "layout_write_refused",
};

class MemoryGovernanceStore implements McpGovernanceStore {
  readonly changes: McpChangeRecord[] = [];
  readonly confirmations = new Map<string, PreparedConfirmation>();
  private readonly locked = new Set<string>();

  async acquireLock(entityKey: string): Promise<string | undefined> {
    if (this.locked.has(entityKey)) return undefined;

    this.locked.add(entityKey);

    return `lock:${entityKey}`;
  }
  async releaseLock(entityKey: string): Promise<void> {
    this.locked.delete(entityKey);
  }
  async createConfirmation(c: PreparedConfirmation): Promise<void> {
    this.confirmations.set(c.id, c);
  }
  async consumeConfirmation(
    id: string,
  ): Promise<PreparedConfirmation | undefined> {
    const c = this.confirmations.get(id);

    this.confirmations.delete(id);

    return c;
  }
  async peekConfirmation(
    id: string,
  ): Promise<PreparedConfirmation | undefined> {
    return this.confirmations.get(id);
  }
  async saveChange(change: McpChangeRecord): Promise<void> {
    this.changes.push(change);
  }
  async getChange(
    id: string,
    actorId: string,
    organizationId: string,
  ): Promise<McpChangeRecord | undefined> {
    return this.changes.find(
      (c) =>
        c.id === id &&
        c.actorId === actorId &&
        c.organizationId === organizationId,
    );
  }
  async listChanges(): Promise<McpChangeRecord[]> {
    return this.changes;
  }
  async getAnyChange(id: string): Promise<McpChangeRecord | undefined> {
    return this.changes.find((c) => c.id === id);
  }
  async listAllChanges(): Promise<McpChangeRecord[]> {
    return this.changes;
  }
}

// A page with a text and a button, so every layout tool has a valid change to make.
function pageDsl(): Record<string, unknown> {
  const box = { topRow: 0, bottomRow: 4, leftColumn: 0, rightColumn: 16 };

  return {
    widgetId: "0",
    widgetName: "MainContainer",
    type: "CANVAS_WIDGET",
    ...box,
    bottomRow: 400,
    rightColumn: 64,
    children: [
      {
        widgetId: "greet",
        widgetName: "Greeting",
        type: "TEXT_WIDGET",
        text: "Hi",
        parentId: "0",
        ...box,
      },
      {
        widgetId: "save",
        widgetName: "SaveBtn",
        type: "BUTTON_WIDGET",
        parentId: "0",
        ...box,
        topRow: 10,
        bottomRow: 14,
      },
    ],
  };
}

function setup() {
  const store = new MemoryGovernanceStore();
  let current = pageDsl();
  const updateLayout = jest.fn(
    async (
      _app: string,
      _page: string,
      _layout: string,
      dsl: Record<string, unknown>,
    ) => {
      current = dsl;

      return { ok: true };
    },
  );
  const api = {
    validateToken: jest.fn(async () => ({
      username: "user@appsmith.com",
      isAnonymous: false,
      organizationId: "org-default",
    })),
    getApplication: jest.fn(async () => ({})),
    getApplicationContext: jest.fn(async (applicationId: string) => ({
      pages: [],
      page: { applicationId },
      layout: { dsl: current },
    })),
    getApplicationPages: jest.fn(async () => ({
      application: { id: "app1", name: "Support" },
      pages: [{ id: "p1", name: "Home" }],
    })),
    getPage: jest.fn(async () => ({})),
    listActions: jest.fn(async () => []),
    listActionCollections: jest.fn(async () => []),
    updateLayout,
  } as unknown as AppsmithApi;
  const server = createMcpHttpServer(API_BASE_URL, () => api, {
    governance: new McpGovernanceCoordinator(store),
  });

  return { api, server, store, updateLayout, dsl: () => current };
}

// The servers that tests started, closed after each test.
const listening = new Set<ReturnType<typeof createMcpHttpServer>>();

afterEach(async () => {
  const servers = [...listening];

  listening.clear();
  await Promise.all(
    servers.map(
      async (server) =>
        new Promise<void>((resolve) => server.close(() => resolve())),
    ),
  );
});

async function callTool(
  server: ReturnType<typeof createMcpHttpServer>,
  name: string,
  args: Record<string, unknown>,
) {
  // Listen on the loopback address before supertest does. supertest listens on every address and then calls
  // 127.0.0.1, so another local program that holds the same port number on 127.0.0.1 would get the request.
  if (!server.listening) {
    await new Promise<void>((resolve) =>
      server.listen(0, "127.0.0.1", resolve),
    );
    listening.add(server);
  }

  const request = () =>
    supertest(server)
      .post("/mcp")
      .set("Accept", "application/json, text/event-stream")
      .set("Authorization", "Bearer mcp_user-token");
  const initialized = await request().send({
    jsonrpc: "2.0",
    id: 1,
    method: "initialize",
    params: {
      protocolVersion: "2025-03-26",
      capabilities: {},
      clientInfo: { name: "test-client", version: "1.0.0" },
    },
  });
  const sessionId = initialized.headers["mcp-session-id"] as string;

  await request()
    .set("mcp-session-id", sessionId)
    .send({ jsonrpc: "2.0", method: "notifications/initialized" });

  const call = await request()
    .set("mcp-session-id", sessionId)
    .send({
      jsonrpc: "2.0",
      id: 2,
      method: "tools/call",
      params: { name, arguments: args },
    });
  const dataLine = (call.text ?? "")
    .split("\n")
    .find((line) => line.startsWith("data:"));
  const payload =
    (call.body as { result?: unknown }).result !== undefined
      ? call.body
      : JSON.parse((dataLine ?? "").slice("data:".length).trim());

  return JSON.parse(payload.result.content[0].text) as Record<string, unknown>;
}

const PAGE = { applicationId: "app1", pageId: "p1", layoutId: "l1" };
const REVISION = fingerprintDsl(pageDsl() as never);
const REMOVAL_SPEC = { ...PAGE, revision: REVISION, names: ["Greeting"] };
const SEAM_PAGE = { applicationId: PAGE.applicationId, pageId: PAGE.pageId };

// One valid call for each tool that writes a layout in a single step.
const WRITE_TOOLS: [string, Record<string, unknown>][] = [
  [
    "edit_page",
    {
      ...PAGE,
      revision: REVISION,
      edit: { add: [{ type: "button", text: "Go" }] },
    },
  ],
  [
    "patch_widgets",
    {
      ...PAGE,
      revision: REVISION,
      patch: {
        operations: [
          { kind: "update", name: "Greeting", props: { text: "Hello" } },
        ],
      },
    },
  ],
  [
    "wire_event",
    {
      ...PAGE,
      revision: REVISION,
      spec: {
        widget: "SaveBtn",
        event: "onClick",
        action: { showAlert: "Saved", style: "success" },
      },
    },
  ],
];

describe("layout write refusal seam", () => {
  beforeEach(() => {
    mockRefusal.mockReset();
  });

  it("refuses nothing by default, and reads nothing", async () => {
    const { api } = setup();

    await expect(
      defaultRefusal({ api, ...SEAM_PAGE, dsl: pageDsl() }),
    ).resolves.toBeUndefined();

    for (const method of Object.values(api)) {
      expect(method).not.toHaveBeenCalled();
    }
  });

  // The seam gets the caller's API client and the page the tool read.
  function expectSeamCalledFor(api: AppsmithApi) {
    expect(mockRefusal).toHaveBeenCalledWith({
      api: expect.anything(),
      ...SEAM_PAGE,
      dsl: pageDsl(),
    });
    expect(mockRefusal.mock.calls[0][0].api).toBe(api);
  }

  // A check that fails must refuse the write, and its error text must not reach the answer.
  const rejectSeam = () =>
    mockRefusal.mockRejectedValue(new Error("secret upstream detail"));

  describe.each(WRITE_TOOLS)("%s", (tool, args) => {
    it("writes the layout when the seam refuses nothing", async () => {
      const { api, server, updateLayout } = setup();

      const body = await callTool(server, tool, args);

      expect(body.error).toBeUndefined();
      expect(body.changeId).toBeDefined();
      expect(updateLayout).toHaveBeenCalledTimes(1);
      expectSeamCalledFor(api);
    });

    it("answers the seam's message and writes nothing when the seam refuses", async () => {
      const { api, dsl, server, store, updateLayout } = setup();

      mockRefusal.mockResolvedValue(MESSAGE);

      const body = await callTool(server, tool, args);

      expect(body).toEqual(REFUSAL);
      expectSeamCalledFor(api);
      expect(updateLayout).not.toHaveBeenCalled();
      expect(store.changes).toHaveLength(0);
      expect(dsl()).toEqual(pageDsl());
    });

    it("refuses and writes nothing when the seam rejects", async () => {
      const { server, store, updateLayout } = setup();

      rejectSeam();

      const body = await callTool(server, tool, args);

      expect(body).toEqual(GENERAL_REFUSAL);
      expect(updateLayout).not.toHaveBeenCalled();
      expect(store.changes).toHaveLength(0);
    });

    it.each([[""], [null], [false], [0]])(
      "refuses and writes nothing when the seam answers %p instead of a message",
      async (answer) => {
        const { server, updateLayout } = setup();

        // A faulty edition check can answer a value that its type forbids.
        mockRefusal.mockResolvedValue(answer as unknown as string);

        const body = await callTool(server, tool, args);

        expect(body).toEqual(GENERAL_REFUSAL);
        expect(updateLayout).not.toHaveBeenCalled();
      },
    );
  });

  describe("prepare_remove_widgets", () => {
    it("prepares a confirmation when the seam refuses nothing", async () => {
      const { server, store } = setup();

      const body = await callTool(server, "prepare_remove_widgets", {
        spec: REMOVAL_SPEC,
      });

      expect(body.confirmationId).toBeDefined();
      expect(store.confirmations.size).toBe(1);
    });

    it("answers the seam's message and prepares no confirmation when the seam refuses", async () => {
      const { api, server, store, updateLayout } = setup();

      mockRefusal.mockResolvedValue(MESSAGE);

      const body = await callTool(server, "prepare_remove_widgets", {
        spec: REMOVAL_SPEC,
      });

      expect(body).toEqual(REFUSAL);
      expectSeamCalledFor(api);
      expect(store.confirmations.size).toBe(0);
      expect(updateLayout).not.toHaveBeenCalled();
    });

    it("refuses and prepares no confirmation when the seam rejects", async () => {
      const { server, store, updateLayout } = setup();

      rejectSeam();

      const body = await callTool(server, "prepare_remove_widgets", {
        spec: REMOVAL_SPEC,
      });

      expect(body).toEqual(GENERAL_REFUSAL);
      expect(store.confirmations.size).toBe(0);
      expect(updateLayout).not.toHaveBeenCalled();
    });
  });

  describe("confirm_remove_widgets", () => {
    it("removes the widgets when the seam refuses nothing", async () => {
      const { server, updateLayout } = setup();
      const prepared = await callTool(server, "prepare_remove_widgets", {
        spec: REMOVAL_SPEC,
      });

      const body = await callTool(server, "confirm_remove_widgets", {
        spec: REMOVAL_SPEC,
        confirmationId: prepared.confirmationId,
      });

      expect(body.error).toBeUndefined();
      expect(updateLayout).toHaveBeenCalledTimes(1);
    });

    it("checks again on confirm: a refusal after prepare writes nothing and keeps the token", async () => {
      const { api, dsl, server, store, updateLayout } = setup();
      const prepared = await callTool(server, "prepare_remove_widgets", {
        spec: REMOVAL_SPEC,
      });

      // The seam starts to refuse the page between prepare and confirm.
      mockRefusal.mockClear();
      mockRefusal.mockResolvedValue(MESSAGE);

      const body = await callTool(server, "confirm_remove_widgets", {
        spec: REMOVAL_SPEC,
        confirmationId: prepared.confirmationId,
      });

      expect(body).toEqual(REFUSAL);
      expectSeamCalledFor(api);
      expect(updateLayout).not.toHaveBeenCalled();
      expect(store.confirmations.has(prepared.confirmationId as string)).toBe(
        true,
      );
      expect(store.changes).toHaveLength(0);
      expect(dsl()).toEqual(pageDsl());
    });

    it("refuses, writes nothing and keeps the token when the seam rejects on confirm", async () => {
      const { server, store, updateLayout } = setup();
      const prepared = await callTool(server, "prepare_remove_widgets", {
        spec: REMOVAL_SPEC,
      });

      rejectSeam();

      const body = await callTool(server, "confirm_remove_widgets", {
        spec: REMOVAL_SPEC,
        confirmationId: prepared.confirmationId,
      });

      expect(body).toEqual(GENERAL_REFUSAL);
      expect(updateLayout).not.toHaveBeenCalled();
      expect(store.confirmations.has(prepared.confirmationId as string)).toBe(
        true,
      );
    });
  });

  describe("confirm_rollback", () => {
    async function editThenPrepareRollback() {
      const context = setup();
      const edited = await callTool(context.server, ...WRITE_TOOLS[0]);
      const prepared = await callTool(context.server, "prepare_rollback", {
        changeId: edited.changeId,
      });

      return {
        ...context,
        args: {
          changeId: edited.changeId,
          confirmationId: prepared.confirmationId,
        },
      };
    }

    it("rolls the layout back when the seam refuses nothing", async () => {
      const { args, dsl, server, updateLayout } =
        await editThenPrepareRollback();

      const body = await callTool(server, "confirm_rollback", args);

      expect(body.rolledBack).toBe(true);
      expect(updateLayout).toHaveBeenCalledTimes(2);
      expect(dsl()).toEqual(pageDsl());
    });

    // A rollback restores a snapshot that an earlier write recorded, so the seam must not block it.
    it("still rolls the layout back when the seam refuses", async () => {
      const { args, dsl, server, updateLayout } =
        await editThenPrepareRollback();

      mockRefusal.mockClear();
      mockRefusal.mockResolvedValue(MESSAGE);

      const body = await callTool(server, "confirm_rollback", args);

      expect(body.rolledBack).toBe(true);
      expect(mockRefusal).not.toHaveBeenCalled();
      // The edit wrote once and the rollback wrote once.
      expect(updateLayout).toHaveBeenCalledTimes(2);
      expect(dsl()).toEqual(pageDsl());
    });
  });
});
