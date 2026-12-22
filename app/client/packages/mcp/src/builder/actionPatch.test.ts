import {
  buildDeleteActionDto,
  buildDuplicateActionDto,
  buildUpdateActionDto,
  deleteActionSpecSchema,
  duplicateActionSpecSchema,
  updateActionSpecSchema,
} from "./actionPatch.js";
import { markMcpAuthoredBody } from "./query.js";
import { mcpAuthoredRestConfig, mcpRestRequest } from "./restApi.js";

const revision = "a".repeat(64);
const reference = {
  actionId: "storedAction1",
  applicationId: "app1",
  revision,
};

const query = {
  name: "ListUsers",
  applicationId: "app1",
  pageId: "page1",
  datasourceId: "storedSqlDatasource",
  operation: "SELECT",
  table: "users",
};

const rest = {
  name: "GetUsers",
  applicationId: "app1",
  pageId: "page1",
  datasourceId: "storedRestDatasource",
  method: "GET",
  path: "/v1/users",
};

function parseUpdate(spec: unknown) {
  return updateActionSpecSchema.parse(spec);
}

describe("action lifecycle builders", () => {
  it("builds a SQL update DTO solely from structured SQL and stored IDs", () => {
    const dto = buildUpdateActionDto(
      parseUpdate({ ...reference, kind: "SQL", name: "ListUsers", query }),
    );

    expect(dto).toEqual({
      ...reference,
      action: {
        id: "storedAction1",
        name: "ListUsers",
        pageId: "page1",
        datasource: { id: "storedSqlDatasource" },
        // A SELECT runs on page load so a bound widget populates without a manual trigger.
        executeOnLoad: true,
        actionConfiguration: {
          // The stored body carries the MCP-authored marker (APP-16324 F9).
          body: markMcpAuthoredBody("SELECT * FROM users;"),
          pluginSpecifiedTemplates: [{ value: true }],
        },
      },
    });
  });

  it("compiles an isNull filter on the update_action path", () => {
    const dto = buildUpdateActionDto(
      parseUpdate({
        ...reference,
        kind: "SQL",
        name: "ListUsers",
        query: { ...query, filters: [{ column: "deleted_at", op: "isNull" }] },
      }),
    );

    expect(dto).toMatchObject({
      action: {
        actionConfiguration: {
          body: markMcpAuthoredBody(
            "SELECT * FROM users WHERE users.deleted_at IS NULL;",
          ),
        },
      },
    });
  });

  it("builds a REST update DTO solely from structured REST fields", () => {
    const dto = buildUpdateActionDto(
      parseUpdate({ ...reference, kind: "REST", name: "GetUsers", rest }),
    );

    expect(dto.action).toMatchObject({
      id: "storedAction1",
      name: "GetUsers",
      pageId: "page1",
      datasource: { id: "storedRestDatasource" },
      actionConfiguration: {
        path: "/v1/users",
        httpMethod: "GET",
        httpVersion: "HTTP11",
      },
    });
    expect(dto.action).not.toHaveProperty("applicationId");
  });

  it("adds the Content-Type header when update_action gives a REST API a JSON body", () => {
    const dto = buildUpdateActionDto(
      parseUpdate({
        ...reference,
        kind: "REST",
        rest: {
          ...rest,
          method: "POST",
          body: { type: "json", values: { name: { literal: "Ada" } } },
        },
      }),
    );

    expect(dto.action).toMatchObject({
      actionConfiguration: {
        headers: expect.arrayContaining([
          { key: "Content-Type", value: "application/json" },
        ]),
      },
    });
  });

  // update_action rebuilds the whole REST config, so it writes a fresh marker that get_action accepts.
  it("marks a REST update as MCP-authored", () => {
    const dto = buildUpdateActionDto(
      parseUpdate({ ...reference, kind: "REST", rest }),
    );

    expect(
      mcpAuthoredRestConfig(
        (dto.action as { actionConfiguration: unknown }).actionConfiguration,
      ),
    ).toMatchObject({ httpMethod: "GET", path: "/v1/users" });
  });

  it("stores the request of a REST update, so get_action can return it", () => {
    const dto = buildUpdateActionDto(
      parseUpdate({ ...reference, kind: "REST", rest }),
    );

    expect(
      mcpRestRequest(
        (dto.action as { actionConfiguration: unknown }).actionConfiguration,
      ),
    ).toMatchObject({ method: "GET", path: "/v1/users" });
  });

  it("stores an Oracle SQL update in formData", () => {
    const dto = buildUpdateActionDto(
      parseUpdate({ ...reference, kind: "SQL", query }),
      { packageName: "oracle-plugin" },
    );
    const config = (
      dto.action as {
        actionConfiguration: {
          body?: unknown;
          formData: { body: { data: string } };
        };
      }
    ).actionConfiguration;

    expect(config.body).toBeUndefined();
    expect(config.formData.body.data).toContain("SELECT");
  });

  it("allows a name-only update without an action configuration", () => {
    const dto = buildUpdateActionDto(
      parseUpdate({ ...reference, kind: "SQL", name: "RenamedQuery" }),
    );

    expect(dto.action).toEqual({ id: "storedAction1", name: "RenamedQuery" });
  });

  it("builds duplicate and delete requests from stored references", () => {
    expect(
      buildDuplicateActionDto(
        duplicateActionSpecSchema.parse({
          ...reference,
          kind: "REST",
          name: "GetUsersCopy",
        }),
      ),
    ).toEqual({ ...reference, kind: "REST", name: "GetUsersCopy" });
    expect(
      buildDeleteActionDto(deleteActionSpecSchema.parse(reference)),
    ).toEqual(reference);
  });
});

describe("action lifecycle schemas reject unsafe action mutation", () => {
  const badUpdate: [string, Record<string, unknown>][] = [
    ["unsupported action kind", { kind: "GRAPHQL", name: "Bad" }],
    [
      "raw SQL body",
      { kind: "SQL", query: { ...query, body: "DROP TABLE users" } },
    ],
    [
      "raw SQL binding",
      { kind: "SQL", query: { ...query, table: "{{ evil }}" } },
    ],
    [
      "raw REST binding",
      { kind: "REST", rest: { ...rest, path: "/v1/{{ evil }}" } },
    ],
    [
      "URL change",
      {
        kind: "REST",
        rest: { ...rest, path: "https://attacker.example/users" },
      },
    ],
    [
      "arbitrary header",
      {
        kind: "REST",
        rest: {
          ...rest,
          headers: [{ key: "Authorization", value: "Bearer secret" }],
        },
      },
    ],
    [
      "credentials",
      { kind: "REST", rest: { ...rest, credentials: { username: "a" } } },
    ],
    [
      "inline datasource URL",
      {
        kind: "REST",
        rest: { ...rest, datasourceId: { url: "https://attacker.example" } },
      },
    ],
    [
      "mismatched application",
      {
        kind: "SQL",
        name: "ListUsers",
        query: { ...query, applicationId: "app2" },
      },
    ],
    ["mismatched action name", { kind: "REST", name: "Other", rest }],
    ["empty update", { kind: "SQL" }],
  ];

  it.each(badUpdate)("rejects %s", (_label, override) => {
    expect(
      updateActionSpecSchema.safeParse({ ...reference, ...override }).success,
    ).toBe(false);
  });

  it("rejects unknown fields and invalid lifecycle references", () => {
    expect(
      duplicateActionSpecSchema.safeParse({
        ...reference,
        kind: "SQL",
        name: "Copy",
        actionConfiguration: { body: "SELECT 1" },
      }).success,
    ).toBe(false);
    expect(
      deleteActionSpecSchema.safeParse({
        actionId: "action1",
        applicationId: "app1",
      }).success,
    ).toBe(false);
    expect(
      deleteActionSpecSchema.safeParse({ ...reference, revision: "stale" })
        .success,
    ).toBe(false);
    expect(
      deleteActionSpecSchema.safeParse({
        ...reference,
        url: "https://attacker.example",
      }).success,
    ).toBe(false);
  });

  // Stored IDs are interpolated into URL path segments. encodeURIComponent leaves "." untouched, so before the
  // charset was pinned a bare ".." reached the wrapper intact and the WHATWG URL parser collapsed
  // /api/v1/actions/.. to /api/v1/ — letting an agent-chosen id retarget the request at a different endpoint.
  it.each([
    ["parent dot segment", ".."],
    ["current dot segment", "."],
    ["embedded traversal", "a/../.."],
    ["backslash separator", "a\\..\\.."],
    ["percent-encoded dot segment", "%2e%2e"],
    ["forward slash", "actions/1"],
  ])("rejects %s in a stored identifier", (_label, actionId) => {
    expect(
      deleteActionSpecSchema.safeParse({ ...reference, actionId }).success,
    ).toBe(false);
    expect(
      deleteActionSpecSchema.safeParse({
        ...reference,
        applicationId: actionId,
      }).success,
    ).toBe(false);
  });
});
