import supertest from "supertest";
import { MCP_BUILD_INFO } from "./buildInfo.js";
import {
  IDLE_MCP_ERROR,
  IDLE_STARTUP_LINE,
  createIdleMcpHttpServer,
  isInternalSecretSet,
  startMcp,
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
