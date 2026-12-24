import { graphqlQuerySpecSchema } from "./graphqlQuery.js";
import { mongoQuerySpecSchema } from "./mongoQuery.js";
import { compileQuery, querySpecSchema } from "./query.js";
import { compileRestApi, restApiSpecSchema } from "./restApi.js";
import { expandValueShorthand } from "./schema.js";

const ids = { applicationId: "app1", pageId: "page1", datasourceId: "ds1" };

describe("short forms of a value", () => {
  it("reads plain text, a number and a boolean as a literal", () => {
    expect(expandValueShorthand("a")).toEqual({ literal: "a" });
    expect(expandValueShorthand(3)).toEqual({ literal: 3 });
    expect(expandValueShorthand(false)).toEqual({ literal: false });
  });

  it("reads { store } as the key of the Appsmith store", () => {
    expect(expandValueShorthand({ store: "cursor" })).toEqual({
      widget: "appsmith",
      property: "store.cursor",
    });
  });

  it.each([
    ["an unsafe store key", { store: "a.b" }],
    ["a store key with another key", { store: "a", property: "x" }],
    ["null", null],
    ["a list", ["a"]],
    ["a long form", { literal: "a" }],
  ])("leaves %s as it is", (_name, value) => {
    expect(expandValueShorthand(value)).toEqual(value);
  });

  it("takes both short forms in a SQL filter", () => {
    const spec = querySpecSchema.parse({
      name: "byCursor",
      ...ids,
      operation: "SELECT",
      table: "users",
      filters: [
        { column: "status", op: "eq", value: "active" },
        { column: "id", op: "gt", value: { store: "cursor" } },
      ],
    });

    expect(compileQuery(spec)).toContain("{{ appsmith.store.cursor }}");
  });

  it("takes a store key in a Mongo filter and a GraphQL variable", () => {
    expect(
      mongoQuerySpecSchema.safeParse({
        name: "find1",
        ...ids,
        operation: "FIND",
        collection: "users",
        filter: [{ field: "id", value: { store: "cursor" } }],
      }).success,
    ).toBe(true);
    expect(
      graphqlQuerySpecSchema.safeParse({
        name: "gql1",
        ...ids,
        query: "query Q($c: String) { users(after: $c) { id } }",
        variables: [{ name: "c", value: { store: "cursor" } }],
      }).success,
    ).toBe(true);
  });

  it("still refuses raw binding text in a short form", () => {
    expect(
      querySpecSchema.safeParse({
        name: "q",
        ...ids,
        operation: "SELECT",
        table: "users",
        filters: [{ column: "id", op: "eq", value: "{{ evil() }}" }],
      }).success,
    ).toBe(false);
  });

  it("names the shapes when a value has the wrong shape", () => {
    const parsed = querySpecSchema.safeParse({
      name: "q",
      ...ids,
      operation: "SELECT",
      table: "users",
      filters: [{ column: "id", op: "eq", value: { text: "a" } }],
    });

    expect(parsed.success).toBe(false);
    expect(JSON.stringify(parsed.error?.issues)).toContain(
      "expected one of: { literal:",
    );
  });

  it("takes plain text in a REST query parameter, a body value and a path segment", () => {
    const compiled = compileRestApi(
      restApiSpecSchema.parse({
        name: "send",
        ...ids,
        method: "POST",
        path: "/v1",
        pathParams: ["users"],
        queryParameters: [{ key: "limit", value: 25 }],
        body: { type: "json", values: { subject: "Hi", urgent: true } },
      }),
    );

    expect(compiled.path).toBe("/v1/users");
    expect(compiled.queryParameters).toEqual([{ key: "limit", value: "25" }]);
    expect(compiled.body).toBe('{"subject":"Hi","urgent":true}');
  });

  it("names the shapes when a REST value has the wrong shape", () => {
    const parsed = restApiSpecSchema.safeParse({
      name: "send",
      ...ids,
      method: "GET",
      path: "/v1",
      queryParameters: [{ key: "q", value: { text: "a" } }],
    });

    expect(JSON.stringify(parsed.error?.issues)).toContain(
      "{ store: <key> }, { param: <name> } or { expr: <tree> }",
    );
  });
});
