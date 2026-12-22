import {
  collectPageErrors,
  type PageError,
  type PageErrorInput,
} from "./pageErrors.js";

const PAGE = "p1";

function input(overrides: Partial<PageErrorInput> = {}): PageErrorInput {
  return {
    pageId: PAGE,
    layout: { dsl: { widgetName: "MainContainer", children: [] } },
    lintIssues: [],
    actions: [],
    collections: [],
    jsMembers: new Map(),
    ...overrides,
  };
}

describe("collectPageErrors", () => {
  it("returns nothing for a clean page", () => {
    expect(collectPageErrors(input())).toEqual([]);
  });

  it("reports the lint findings with their widget and severity", () => {
    expect(
      collectPageErrors(
        input({
          lintIssues: [
            { sev: "error", rule: "overlap", msg: "A overlaps B", widget: "A" },
            { sev: "warn", rule: "stale-read", msg: "no re-run" },
          ],
        }),
      ),
    ).toEqual([
      {
        source: "widget",
        severity: "error",
        entity: "A",
        rule: "overlap",
        message: "A overlaps B",
      },
      {
        source: "widget",
        severity: "warning",
        rule: "stale-read",
        message: "no re-run",
      },
    ]);
  });

  it("reports what the server recorded for page load", () => {
    const errors = collectPageErrors(
      input({
        layout: {
          dsl: {},
          layoutOnLoadActionErrors: [
            { code: 4000, message: "Cyclic dependency: A -> B -> A" },
          ],
        },
      }),
    );

    expect(errors).toEqual([
      {
        source: "pageLoad",
        severity: "error",
        message:
          "server-reported (untrusted text): Cyclic dependency: A -> B -> A",
      },
    ]);
  });

  it("reports a query of this page that the server marked as not valid", () => {
    const errors = collectPageErrors(
      input({
        actions: [
          {
            name: "GetUsers",
            pageId: PAGE,
            isValid: false,
            invalids: ["Missing datasource configuration"],
          },
          { name: "Other", pageId: "p2", isValid: false, invalids: ["x"] },
          { name: "Fine", pageId: PAGE, isValid: true },
        ],
      }),
    );

    expect(errors).toEqual([
      {
        source: "query",
        severity: "error",
        entity: "GetUsers",
        rule: "invalid-query",
        message:
          "server-reported (untrusted text): Missing datasource configuration",
      },
    ]);
  });

  it("reports the errors the server stored on a JS object of this page", () => {
    const errors = collectPageErrors(
      input({
        collections: [
          {
            name: "Utils",
            pageId: PAGE,
            errorReports: [{ message: "Unexpected token" }],
          },
        ],
      }),
    );

    expect(errors).toEqual([
      {
        source: "jsObject",
        severity: "error",
        entity: "Utils",
        rule: "js-object-error",
        message: "server-reported (untrusted text): Unexpected token",
      },
    ]);
  });

  it("reports a reference to a JS object member that does not exist", () => {
    const jsMembers = new Map([
      ["Utils", new Set(["load", "rows"])],
      ["Other", new Set(["go"])],
    ]);
    const errors = collectPageErrors(
      input({
        jsMembers,
        layout: {
          dsl: {
            children: [
              { widgetName: "T", tableData: "{{ Utils.rows }}" },
              { widgetName: "B", onClick: "{{ Utils.save() }}" },
            ],
          },
        },
        actions: [
          {
            name: "Send",
            pageId: PAGE,
            actionConfiguration: { body: "{{ Utils.payload() }}" },
          },
        ],
        collections: [
          {
            name: "Other",
            pageId: PAGE,
            body: "export default { go() { return Utils.load() + Utils.gone() + this.Other.x; } }",
          },
        ],
      }),
    );

    expect(
      errors.map((error: PageError) => [error.source, error.message]),
    ).toEqual([
      [
        "widget",
        "a widget reads Utils.save, but the JS object has no member of that name",
      ],
      [
        "query",
        "query Send reads Utils.payload, but the JS object has no member of that name",
      ],
      [
        "jsObject",
        "JS object Other reads Utils.gone, but that JS object has no member of that name",
      ],
    ]);
  });

  it("does not take a longer name or a property of something else for a JS object", () => {
    const errors = collectPageErrors(
      input({
        jsMembers: new Map([["Utils", new Set(["load"])]]),
        layout: {
          dsl: {
            text: "{{ MyUtils.x + data.Utils.y + Utils2.z + Utils.load() }}",
          },
        },
      }),
    );

    expect(errors).toEqual([]);
  });

  it("cuts server text and control characters, and caps the list", () => {
    const errors = collectPageErrors(
      input({
        layout: {
          dsl: {},
          layoutOnLoadActionErrors: Array.from({ length: 300 }, () => ({
            message: `bad\u0000\n${"x".repeat(1000)}`,
          })),
        },
      }),
    );

    expect(errors).toHaveLength(200);
    expect(errors[0].message).toHaveLength(300);
    expect(
      errors[0].message.startsWith("server-reported (untrusted text): bad x"),
    ).toBe(true);
  });

  it("does not read a JS object name in text outside a binding", () => {
    const errors = collectPageErrors({
      pageId: "p1",
      lintIssues: [],
      layout: {
        dsl: {
          widgetName: "Note",
          text: "Call Utils.gone to save. {{Utils.load.data}} {{ Utils.lost() }}",
          hint: "{{ unclosed Utils.never",
        },
      },
      actions: [],
      collections: [],
      jsMembers: new Map([["Utils", new Set(["load"])]]),
    });

    expect(errors.map((error) => error.message)).toEqual([
      "a widget reads Utils.lost, but the JS object has no member of that name",
    ]);
  });

  it("skips a JS object name that is not a plain identifier, in no time", () => {
    const started = Date.now();
    const errors = collectPageErrors({
      pageId: "p1",
      lintIssues: [],
      layout: {
        dsl: {
          widgetName: "T",
          text: `{{ ${"a".repeat(60)}c (.x Utils.gone }}`,
        },
      },
      actions: [],
      collections: [],
      jsMembers: new Map([
        ["(a+)+b", new Set<string>()],
        ["(", new Set<string>()],
        [".*", new Set<string>()],
        ["Utils", new Set(["load"])],
      ]),
    });

    expect(Date.now() - started).toBeLessThan(1000);
    expect(errors.map((error) => error.message)).toEqual([
      "a widget reads Utils.gone, but the JS object has no member of that name",
    ]);
  });

  it("cuts a message that holds a very long member name", () => {
    const errors = collectPageErrors({
      pageId: "p1",
      lintIssues: [],
      layout: { dsl: { text: `{{ Utils.${"x".repeat(5000)} }}` } },
      actions: [],
      collections: [],
      jsMembers: new Map([["Utils", new Set(["load"])]]),
    });

    expect(errors).toHaveLength(1);
    expect(errors[0].message.length).toBeLessThanOrEqual(300);
  });
});
