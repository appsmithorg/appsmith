import { Client } from "@modelcontextprotocol/sdk/client/index.js";
import { InMemoryTransport } from "@modelcontextprotocol/sdk/inMemory.js";
import { ElicitRequestSchema } from "@modelcontextprotocol/sdk/types.js";
import supertest from "supertest";
import {
  buildMcpServer,
  createMcpHttpServer,
  type AppsmithApi,
} from "./app.js";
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
  const getApplication = jest.fn(async (): Promise<unknown> => ({}));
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
    getApplication,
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

  return {
    api,
    getApplication,
    server,
    store,
    updateLayout,
    dsl: () => current,
  };
}

// The servers that tests started, closed after each test.
const listening = new Set<ReturnType<typeof createMcpHttpServer>>();
// The clients that tests connected, closed after each test.
const connected = new Set<Client>();

// One session with a client that shows approval prompts. The client accepts every prompt. `onPrompt` runs while
// the prompt is open, so a test can change something before the tool continues.
async function connectPromptingClient(
  api: AppsmithApi,
  store: MemoryGovernanceStore,
  onPrompt: () => void,
) {
  const mcpServer = buildMcpServer(api, {
    dataEnabled: false,
    jsEnabled: false,
    governance: new McpGovernanceCoordinator(store),
    actorId: "user@appsmith.com",
    organizationId: "org-default",
  });
  const client = new Client(
    { name: "test-client", version: "1.0.0" },
    { capabilities: { elicitation: {} } },
  );
  let prompts = 0;

  client.setRequestHandler(ElicitRequestSchema, async () => {
    prompts += 1;
    onPrompt();

    return { action: "accept", content: { confirm: true } };
  });

  const [clientTransport, serverTransport] =
    InMemoryTransport.createLinkedPair();

  await Promise.all([
    mcpServer.connect(serverTransport),
    client.connect(clientTransport),
  ]);
  connected.add(client);

  return {
    prompts: () => prompts,
    call: async (name: string, args: Record<string, unknown>) => {
      const answer = await client.callTool({ name, arguments: args });
      const text = (answer.content as { type: string; text: string }[])[0].text;

      return JSON.parse(text) as Record<string, unknown>;
    },
  };
}

afterEach(async () => {
  const servers = [...listening];
  const clients = [...connected];

  connected.clear();
  await Promise.all(clients.map(async (client) => client.close()));
  listening.clear();
  await Promise.all(
    servers.map(
      async (server) =>
        new Promise<void>((resolve) => server.close(() => resolve())),
    ),
  );
});

const mcpRequest = (server: ReturnType<typeof createMcpHttpServer>) =>
  supertest(server)
    .post("/mcp")
    .set("Accept", "application/json, text/event-stream")
    .set("Authorization", "Bearer mcp_user-token");

// Opens a session and returns its id, so a test can make several calls in one session.
async function openSession(server: ReturnType<typeof createMcpHttpServer>) {
  // Listen on the loopback address before supertest does. supertest listens on every address and then calls
  // 127.0.0.1, so another local program that holds the same port number on 127.0.0.1 would get the request.
  if (!server.listening) {
    await new Promise<void>((resolve) =>
      server.listen(0, "127.0.0.1", resolve),
    );
    listening.add(server);
  }

  const initialized = await mcpRequest(server).send({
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

  await mcpRequest(server)
    .set("mcp-session-id", sessionId)
    .send({ jsonrpc: "2.0", method: "notifications/initialized" });

  return sessionId;
}

async function callInSession(
  server: ReturnType<typeof createMcpHttpServer>,
  sessionId: string,
  name: string,
  args: Record<string, unknown>,
) {
  const call = await mcpRequest(server)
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

// One call in a session of its own.
async function callTool(
  server: ReturnType<typeof createMcpHttpServer>,
  name: string,
  args: Record<string, unknown>,
) {
  return callInSession(server, await openSession(server), name, args);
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
      readApplication: expect.any(Function),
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

  // The seam can read the application through readApplication. That read is the cached read of the git branch gate.
  describe("readApplication", () => {
    const BRANCH = "main";
    // Connected to git, so the gate keeps its answer for the whole session.
    const APPLICATION = {
      id: "app1",
      name: "Support",
      gitApplicationMetadata: {
        branchName: BRANCH,
        remoteUrl: "git@git.example:team/support.git",
      },
    };
    const GIT_STATE_UNKNOWN = {
      error: "could not verify the application's git state; retry",
      code: "git_state_unknown",
    };

    // A seam that reads the application and then refuses nothing. It records what each read resolved.
    function readThenAllow() {
      const seen: unknown[] = [];

      mockRefusal.mockImplementation(async (input) => {
        seen.push(await input.readApplication?.());

        return undefined;
      });

      return seen;
    }

    // An edit of the page as it is now, so a second edit in the same test has a current revision.
    const editArgs = (dsl: Record<string, unknown>) => ({
      ...PAGE,
      revision: fingerprintDsl(dsl as never),
      branch: BRANCH,
      edit: { add: [{ type: "button", text: "Go" }] },
    });

    function setupWithApplication() {
      const context = setup();

      context.getApplication.mockResolvedValue(APPLICATION);

      return context;
    }

    it("resolves the application that the API returns", async () => {
      const { getApplication, server, updateLayout } = setupWithApplication();
      const seen = readThenAllow();

      const body = await callTool(server, "edit_page", editArgs(pageDsl()));

      expect(body.error).toBeUndefined();
      expect(seen).toEqual([APPLICATION]);
      expect(seen[0]).toBe(APPLICATION);
      expect(getApplication).toHaveBeenCalledWith(PAGE.applicationId);
      expect(updateLayout).toHaveBeenCalledTimes(1);
    });

    it("makes one application read for two writes and the git branch gate in one session", async () => {
      const { dsl, getApplication, server, updateLayout } =
        setupWithApplication();
      const seen = readThenAllow();
      const sessionId = await openSession(server);

      // In edit_page the seam reads first. The git branch gate runs later, when the layout is written.
      const first = await callInSession(
        server,
        sessionId,
        "edit_page",
        editArgs(dsl()),
      );
      const second = await callInSession(
        server,
        sessionId,
        "edit_page",
        editArgs(dsl()),
      );

      expect(first.changeId).toBeDefined();
      expect(second.changeId).toBeDefined();
      expect(updateLayout).toHaveBeenCalledTimes(2);
      expect(seen).toEqual([APPLICATION, APPLICATION]);
      expect(getApplication).toHaveBeenCalledTimes(1);
    });

    it("makes no second application read when the git branch gate read first", async () => {
      const { dsl, getApplication, server } = setupWithApplication();
      const sessionId = await openSession(server);

      // The seam reads nothing in this call, so the only read is the gate's.
      const first = await callInSession(
        server,
        sessionId,
        "edit_page",
        editArgs(dsl()),
      );

      expect(first.changeId).toBeDefined();
      expect(getApplication).toHaveBeenCalledTimes(1);

      const seen = readThenAllow();
      const second = await callInSession(
        server,
        sessionId,
        "edit_page",
        editArgs(dsl()),
      );

      expect(second.changeId).toBeDefined();
      expect(seen).toEqual([APPLICATION]);
      expect(getApplication).toHaveBeenCalledTimes(1);
    });

    describe.each<[string, (read: jest.Mock) => void]>([
      [
        "rejects",
        (read) =>
          read.mockRejectedValueOnce(new Error("secret upstream detail")),
      ],
      ["resolves null", (read) => read.mockResolvedValueOnce(null)],
    ])("when the application read %s", (_name, failOnce) => {
      it("answers git_state_unknown, writes nothing, and reads again on the next call", async () => {
        const { dsl, getApplication, server, store, updateLayout } =
          setupWithApplication();
        const seen = readThenAllow();
        const sessionId = await openSession(server);

        failOnce(getApplication);

        const failed = await callInSession(
          server,
          sessionId,
          "edit_page",
          editArgs(dsl()),
        );

        expect(failed).toEqual(GIT_STATE_UNKNOWN);
        expect(seen).toEqual([]);
        expect(updateLayout).not.toHaveBeenCalled();
        expect(store.changes).toHaveLength(0);
        expect(dsl()).toEqual(pageDsl());

        // The failed read was not cached, so the next call reads again and succeeds.
        const retried = await callInSession(
          server,
          sessionId,
          "edit_page",
          editArgs(dsl()),
        );

        expect(retried.changeId).toBeDefined();
        expect(seen).toEqual([APPLICATION]);
        expect(getApplication).toHaveBeenCalledTimes(2);
        expect(updateLayout).toHaveBeenCalledTimes(1);
      });

      it("answers git_state_unknown even when the seam then refuses nothing", async () => {
        const { getApplication, server, store } = setupWithApplication();

        failOnce(getApplication);
        // A seam that hides the failed read and allows the write.
        mockRefusal.mockImplementation(async (input) => {
          await input.readApplication?.().catch(() => undefined);

          return undefined;
        });

        // prepare_remove_widgets does not run the git branch gate, so this answer comes from the seam's read alone.
        const body = await callTool(server, "prepare_remove_widgets", {
          spec: REMOVAL_SPEC,
        });

        expect(body).toEqual(GIT_STATE_UNKNOWN);
        expect(store.confirmations.size).toBe(0);
      });

      it("answers git_state_unknown even when the seam then answers a message", async () => {
        const { getApplication, server, store } = setupWithApplication();

        failOnce(getApplication);
        mockRefusal.mockImplementation(async (input) => {
          await input.readApplication?.().catch(() => undefined);

          return MESSAGE;
        });

        const body = await callTool(server, "prepare_remove_widgets", {
          spec: REMOVAL_SPEC,
        });

        expect(body).toEqual(GIT_STATE_UNKNOWN);
        expect(store.confirmations.size).toBe(0);
      });
    });

    type Server = ReturnType<typeof createMcpHttpServer>;
    // Calls one tool in a session. `useSeam` sets the seam for the call that is tested, after any call that only
    // prepares it. The first number is how many confirmations stay in the store when the tool is refused. The
    // second is how many times the tool calls the seam.
    type ToolCall = (
      server: Server,
      sessionId: string,
      useSeam: () => void,
    ) => Promise<Record<string, unknown>>;

    const EVERY_TOOL: [string, ToolCall, number, number][] = [
      ...WRITE_TOOLS.map(([tool, args]): [string, ToolCall, number, number] => [
        tool,
        async (server, sessionId, useSeam) => {
          useSeam();

          return callInSession(server, sessionId, tool, {
            ...args,
            branch: BRANCH,
          });
        },
        0,
        1,
      ]),
      [
        "prepare_remove_widgets",
        async (server, sessionId, useSeam) => {
          useSeam();

          return callInSession(server, sessionId, "prepare_remove_widgets", {
            spec: REMOVAL_SPEC,
          });
        },
        0,
        1,
      ],
      [
        "confirm_remove_widgets",
        async (server, sessionId, useSeam) => {
          const prepared = await callInSession(
            server,
            sessionId,
            "prepare_remove_widgets",
            { spec: REMOVAL_SPEC },
          );

          useSeam();

          return callInSession(server, sessionId, "confirm_remove_widgets", {
            spec: REMOVAL_SPEC,
            confirmationId: prepared.confirmationId,
            branch: BRANCH,
          });
        },
        1,
        2,
      ],
    ];

    describe.each(EVERY_TOOL)("%s", (_tool, call, tokensLeft, seamCalls) => {
      it("gives the seam the application object", async () => {
        const { server } = setupWithApplication();
        let seen: unknown[] = [];
        const sessionId = await openSession(server);

        const body = await call(server, sessionId, () => {
          seen = readThenAllow();
        });

        expect(body.error).toBeUndefined();
        expect(seen).toEqual(Array(seamCalls).fill(APPLICATION));
        expect(seen[0]).toBe(APPLICATION);
      });

      it("answers git_state_unknown and writes nothing when the seam's read fails", async () => {
        const { dsl, getApplication, server, store, updateLayout } =
          setupWithApplication();
        const sessionId = await openSession(server);

        // read_git_status caches a git state with no application object. The git branch gate then answers from
        // the cache, so the only application read in the tool is the seam's, and that read fails.
        getApplication.mockResolvedValueOnce(null);
        await callInSession(server, sessionId, "read_git_status", {
          applicationId: PAGE.applicationId,
        });

        const body = await call(server, sessionId, () => {
          getApplication.mockRejectedValueOnce(
            new Error("secret upstream detail"),
          );
          readThenAllow();
        });

        expect(body).toEqual(GIT_STATE_UNKNOWN);
        expect(getApplication).toHaveBeenCalledTimes(2);
        expect(updateLayout).not.toHaveBeenCalled();
        expect(store.changes).toHaveLength(0);
        expect(store.confirmations.size).toBe(tokensLeft);
        expect(dsl()).toEqual(pageDsl());
      });
    });

    it("answers git_state_unknown when the seam starts a read, does not wait for it, and refuses nothing", async () => {
      const { getApplication, server, store, updateLayout } =
        setupWithApplication();
      const unhandled = jest.fn();

      process.on("unhandledRejection", unhandled);

      try {
        // The read fails late, after the seam has answered.
        getApplication.mockImplementationOnce(
          async () =>
            new Promise((_resolve, reject) =>
              setTimeout(() => reject(new Error("secret upstream detail")), 20),
            ),
        );
        mockRefusal.mockImplementation(async (input) => {
          void input.readApplication?.();

          return undefined;
        });

        const body = await callTool(server, "prepare_remove_widgets", {
          spec: REMOVAL_SPEC,
        });

        // An unhandled rejection is reported after the current turn of the event loop.
        await new Promise((resolve) => setImmediate(resolve));

        expect(body).toEqual(GIT_STATE_UNKNOWN);
        expect(store.confirmations.size).toBe(0);
        expect(updateLayout).not.toHaveBeenCalled();
        expect(unhandled).not.toHaveBeenCalled();
      } finally {
        process.off("unhandledRejection", unhandled);
      }
    });

    it("answers git_state_unknown when a second read, chained from the first and not waited for, fails", async () => {
      const { getApplication, server, store, updateLayout } =
        setupWithApplication();
      // Two reads that the test settles by hand.
      const settle: {
        resolve: (application: unknown) => void;
        reject: (error: Error) => void;
      }[] = [];
      const deferredRead = async () =>
        new Promise<unknown>((resolve, reject) => {
          settle.push({ resolve, reject });
        });
      const readsStarted = async (count: number) => {
        while (settle.length < count) {
          await new Promise((resolve) => setImmediate(resolve));
        }
      };

      getApplication
        .mockImplementationOnce(deferredRead)
        .mockImplementationOnce(deferredRead);
      mockRefusal.mockImplementation(async (input) => {
        // The seam starts the first read, chains a second read from it, waits for neither, and refuses nothing.
        void input
          .readApplication?.()
          .then(async () => input.readApplication?.())
          .catch(() => undefined);

        return undefined;
      });

      const answer = callTool(server, "prepare_remove_widgets", {
        spec: REMOVAL_SPEC,
      });

      // Connected to git with no branch name. The gate does not cache this state, so the second read goes upstream.
      await readsStarted(1);
      settle[0].resolve({
        id: "app1",
        gitApplicationMetadata: {
          remoteUrl: "git@git.example:team/support.git",
        },
      });
      await readsStarted(2);
      settle[1].reject(new Error("secret upstream detail"));

      expect(await answer).toEqual(GIT_STATE_UNKNOWN);
      expect(getApplication).toHaveBeenCalledTimes(2);
      expect(store.confirmations.size).toBe(0);
      expect(store.changes).toHaveLength(0);
      expect(updateLayout).not.toHaveBeenCalled();
    });

    it("makes no application read when the seam does not call readApplication", async () => {
      const { getApplication, server, store } = setupWithApplication();

      // prepare_remove_widgets does not run the git branch gate, so any read here would come from the seam's check.
      const body = await callTool(server, "prepare_remove_widgets", {
        spec: REMOVAL_SPEC,
      });

      expect(body.confirmationId).toBeDefined();
      expect(store.confirmations.size).toBe(1);
      expect(mockRefusal).toHaveBeenCalledTimes(1);
      expect(getApplication).not.toHaveBeenCalled();
    });

    it("makes one application read on a tool without the git branch gate when the seam reads", async () => {
      const { getApplication, server } = setupWithApplication();
      const seen = readThenAllow();

      const body = await callTool(server, "prepare_remove_widgets", {
        spec: REMOVAL_SPEC,
      });

      expect(body.confirmationId).toBeDefined();
      expect(seen).toEqual([APPLICATION]);
      expect(getApplication).toHaveBeenCalledTimes(1);
    });

    // confirm_remove_widgets calls the seam before the approval prompt and again after it. The seam's answer can
    // change while the user answers the prompt, with no change to the page.
    describe("confirm_remove_widgets after the approval prompt", () => {
      async function prepareWithPrompt(onPrompt: () => void) {
        const context = setupWithApplication();
        const session = await connectPromptingClient(
          context.api,
          context.store,
          onPrompt,
        );
        const prepared = await session.call("prepare_remove_widgets", {
          spec: REMOVAL_SPEC,
        });
        const confirmationId = prepared.confirmationId as string;

        // Count only the seam calls that the confirm makes.
        mockRefusal.mockClear();

        return {
          ...context,
          session,
          confirmationId,
          confirm: async () =>
            session.call("confirm_remove_widgets", {
              spec: REMOVAL_SPEC,
              confirmationId,
              branch: BRANCH,
            }),
        };
      }

      it("removes the widgets when the seam refuses nothing, and calls the seam before and after the prompt", async () => {
        const { confirm, session, store, updateLayout } =
          await prepareWithPrompt(() => undefined);

        const body = await confirm();

        expect(body.error).toBeUndefined();
        expect(body.changeId).toBeDefined();
        expect(session.prompts()).toBe(1);
        expect(mockRefusal).toHaveBeenCalledTimes(2);
        expect(updateLayout).toHaveBeenCalledTimes(1);
        expect(store.changes).toHaveLength(1);
      });

      it("refuses, writes nothing and keeps the token when the seam starts to refuse during the prompt", async () => {
        const { confirm, confirmationId, dsl, session, store, updateLayout } =
          await prepareWithPrompt(() => {
            mockRefusal.mockResolvedValue(MESSAGE);
          });

        const body = await confirm();

        expect(body).toEqual(REFUSAL);
        expect(session.prompts()).toBe(1);
        expect(mockRefusal).toHaveBeenCalledTimes(2);
        expect(updateLayout).not.toHaveBeenCalled();
        expect(store.confirmations.has(confirmationId)).toBe(true);
        expect(store.changes).toHaveLength(0);
        // The page did not change, so the revision check alone would let the removal through.
        expect(dsl()).toEqual(pageDsl());
      });

      it("answers git_state_unknown, writes nothing and keeps the token when the seam's read fails after the prompt", async () => {
        const context = setupWithApplication();
        const { dsl, getApplication, store, updateLayout } = context;
        const session = await connectPromptingClient(context.api, store, () => {
          // From here the seam reads the application, and that read fails.
          getApplication.mockRejectedValueOnce(
            new Error("secret upstream detail"),
          );
          readThenAllow();
        });

        // read_git_status caches a git state with no application object. The git branch gate then answers from
        // the cache, so the only application read in the confirm is the seam's read after the prompt.
        getApplication.mockResolvedValueOnce(null);
        await session.call("read_git_status", {
          applicationId: PAGE.applicationId,
        });

        const prepared = await session.call("prepare_remove_widgets", {
          spec: REMOVAL_SPEC,
        });
        const confirmationId = prepared.confirmationId as string;

        const body = await session.call("confirm_remove_widgets", {
          spec: REMOVAL_SPEC,
          confirmationId,
        });

        expect(body).toEqual(GIT_STATE_UNKNOWN);
        expect(session.prompts()).toBe(1);
        expect(getApplication).toHaveBeenCalledTimes(2);
        expect(updateLayout).not.toHaveBeenCalled();
        expect(store.confirmations.has(confirmationId)).toBe(true);
        expect(store.changes).toHaveLength(0);
        expect(dsl()).toEqual(pageDsl());
      });
    });

    it("does not call the seam on confirm_rollback, and makes no further application read", async () => {
      const { dsl, getApplication, server, updateLayout } =
        setupWithApplication();
      const seen = readThenAllow();
      const sessionId = await openSession(server);
      const edited = await callInSession(
        server,
        sessionId,
        "edit_page",
        editArgs(dsl()),
      );
      const prepared = await callInSession(
        server,
        sessionId,
        "prepare_rollback",
        { changeId: edited.changeId },
      );

      mockRefusal.mockClear();

      const body = await callInSession(server, sessionId, "confirm_rollback", {
        changeId: edited.changeId,
        confirmationId: prepared.confirmationId,
        branch: BRANCH,
      });

      expect(body.rolledBack).toBe(true);
      expect(mockRefusal).not.toHaveBeenCalled();
      expect(seen).toEqual([APPLICATION]);
      expect(getApplication).toHaveBeenCalledTimes(1);
      expect(updateLayout).toHaveBeenCalledTimes(2);
      expect(dsl()).toEqual(pageDsl());
    });

    // read_git_status also fills the cache of the git branch gate, from its own application read.
    describe("after read_git_status filled the gate's cache", () => {
      it("resolves the application that read_git_status read, with no second read", async () => {
        const { dsl, getApplication, server, updateLayout } =
          setupWithApplication();
        const seen = readThenAllow();
        const sessionId = await openSession(server);

        await callInSession(server, sessionId, "read_git_status", {
          applicationId: PAGE.applicationId,
        });

        expect(getApplication).toHaveBeenCalledTimes(1);

        const body = await callInSession(
          server,
          sessionId,
          "edit_page",
          editArgs(dsl()),
        );

        expect(body.changeId).toBeDefined();
        expect(seen).toEqual([APPLICATION]);
        expect(seen[0]).toBe(APPLICATION);
        // One read by read_git_status. The seam's read and the gate's read both come from the cache.
        expect(getApplication).toHaveBeenCalledTimes(1);
        expect(updateLayout).toHaveBeenCalledTimes(1);
      });

      it("reads the application again when the cached answer holds none", async () => {
        const { dsl, getApplication, server, updateLayout } =
          setupWithApplication();
        const seen = readThenAllow();
        const sessionId = await openSession(server);

        // read_git_status caches an answer from a read that carried no application object.
        getApplication.mockResolvedValueOnce(null);
        await callInSession(server, sessionId, "read_git_status", {
          applicationId: PAGE.applicationId,
        });

        const first = await callInSession(
          server,
          sessionId,
          "edit_page",
          editArgs(dsl()),
        );
        const second = await callInSession(
          server,
          sessionId,
          "edit_page",
          editArgs(dsl()),
        );

        expect(first.changeId).toBeDefined();
        expect(second.changeId).toBeDefined();
        expect(seen).toEqual([APPLICATION, APPLICATION]);
        // One read by read_git_status and one by the seam. The second write reads nothing.
        expect(getApplication).toHaveBeenCalledTimes(2);
        expect(updateLayout).toHaveBeenCalledTimes(2);
      });

      it.each<[string, (read: jest.Mock) => void]>([
        [
          "rejects",
          (read) =>
            read.mockRejectedValueOnce(new Error("secret upstream detail")),
        ],
        ["resolves null", (read) => read.mockResolvedValueOnce(null)],
      ])(
        "answers git_state_unknown and writes nothing when the cached answer holds none and the read %s",
        async (_name, failOnce) => {
          const { dsl, getApplication, server, store, updateLayout } =
            setupWithApplication();
          const seen = readThenAllow();
          const sessionId = await openSession(server);

          getApplication.mockResolvedValueOnce(null);
          await callInSession(server, sessionId, "read_git_status", {
            applicationId: PAGE.applicationId,
          });
          failOnce(getApplication);

          const body = await callInSession(
            server,
            sessionId,
            "edit_page",
            editArgs(dsl()),
          );

          expect(body).toEqual(GIT_STATE_UNKNOWN);
          expect(seen).toEqual([]);
          expect(getApplication).toHaveBeenCalledTimes(2);
          expect(updateLayout).not.toHaveBeenCalled();
          expect(store.changes).toHaveLength(0);
        },
      );
    });
  });
});
