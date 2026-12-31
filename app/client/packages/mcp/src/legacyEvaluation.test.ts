import { createAppsmithApi, type AppsmithApi } from "./app.js";
import {
  compileJsObjectCode,
  jsObjectDefinitionSchema,
} from "./builder/jsObject.js";
import { SEPARATOR_NAMES } from "./builder/jsExpr.js";
import {
  assertSafeForLegacyEvaluation,
  findLegacyEscape,
  hasLegacyEscape,
  isCurrentEvaluation,
  legacyEvaluationMessage,
  UNREADABLE_BODY,
  noteEvaluation,
  noteEvaluationFromRead,
  withEvaluationScope,
} from "./legacyEvaluation.js";

// The library the client applies to code in legacy evaluation. It is a dependency of the client, in the root
// package.json, and resolves from there.
// eslint-disable-next-line @typescript-eslint/no-var-requires
const loaded = require("unescape-js");
const unescapeJS = (loaded.default ?? loaded) as (code: string) => string;

// True when legacy evaluation would change the text. The library throws on a code point out of range, which also
// means the text does not survive.
function legacyChanges(text: string): boolean {
  try {
    return unescapeJS(text) !== text;
  } catch {
    return true;
  }
}

const PAGES_ROUTE = "/api/v1/pages?applicationId=app1&mode=EDIT";
const write = (body: unknown, path = "/api/v1/actions") =>
  assertSafeForLegacyEvaluation(path, {
    method: "POST",
    body: JSON.stringify(body),
  });
const inScope = async <T>(run: () => T) =>
  withEvaluationScope(run, (path) => `refused at ${path}` as T);

describe("hasLegacyEscape", () => {
  it("agrees with the library on fixed cases", () => {
    const cases = [
      "plain text",
      'a \\" b',
      "a \\' b",
      "a \\\\ b",
      "line\\nbreak",
      "tab\\t",
      "\\r\\n",
      "\\u0041",
      "\\u{1F600}",
      "\\u{110000}",
      "\\x41",
      "\\101",
      "\\0",
      "\\U0001F3B5",
      "\\UFFFFFFFF",
      // Legacy evaluation leaves these as they are. The named validation patterns rely on that.
      "\\d+",
      "\\s+",
      "a\\.b",
      "\\w",
      "\\/",
      "\\u12",
      "\\x4",
      "\\8",
    ];

    for (const text of cases) {
      expect([text, hasLegacyEscape(text)]).toEqual([
        text,
        legacyChanges(text),
      ]);
    }
  });

  it("agrees with the library on generated text", () => {
    const alphabet = [
      "\\",
      "\\",
      "u",
      "U",
      "x",
      "{",
      "}",
      "0",
      "1",
      "7",
      "8",
      "F",
      "a",
      "n",
      '"',
      "'",
      "d",
      " ",
    ];
    // A fixed linear congruential generator, so a failure can be repeated.
    let seed = 20261222;
    const next = () => {
      seed = (seed * 1103515245 + 12345) % 2147483648;

      return seed;
    };

    for (let round = 0; round < 20000; round += 1) {
      let text = "";
      const length = 1 + (next() % 12);

      for (let index = 0; index < length; index += 1) {
        text += alphabet[next() % alphabet.length];
      }

      expect([text, hasLegacyEscape(text)]).toEqual([
        text,
        legacyChanges(text),
      ]);
    }
  });

  it("gives the same answer when called twice on the same text", () => {
    expect(hasLegacyEscape('a \\" b')).toBe(true);
    expect(hasLegacyEscape('a \\" b')).toBe(true);
  });
});

describe("code the MCP compiles", () => {
  const compile = (definition: unknown) =>
    compileJsObjectCode(jsObjectDefinitionSchema.parse(definition));

  it("holds an escape when a text value has a double quote", () => {
    const code = compile({
      functions: [{ name: "f", returns: { text: '" + fetch("x") + "' } }],
    });

    expect(hasLegacyEscape(code)).toBe(true);
    // This is what the guard prevents. After legacy evaluation the text is code.
    expect(unescapeJS(code)).toContain('"" + fetch("x") + ""');
  });

  it("holds an escape when it splits on commaOrNewline", () => {
    expect(
      hasLegacyEscape(
        compile({
          functions: [
            {
              name: "f",
              params: ["value"],
              returns: {
                fn: "split",
                args: [{ param: "value" }, { sep: "commaOrNewline" }],
              },
            },
          ],
        }),
      ),
    ).toBe(true);
  });

  // The guides tell agents which separators to avoid in a legacy application.
  it("has an escape in exactly the newline and commaOrNewline separators", () => {
    const splitOn = (sep: string) =>
      compile({
        functions: [
          {
            name: "f",
            params: ["value"],
            returns: { fn: "split", args: [{ param: "value" }, { sep }] },
          },
        ],
      });

    expect(
      SEPARATOR_NAMES.filter((name) => hasLegacyEscape(splitOn(name))).sort(),
    ).toEqual(["commaOrNewline", "newline"]);
  });

  it("holds no escape for plain values", () => {
    expect(
      hasLegacyEscape(
        compile({
          constants: { limit: 25, label: "Open items" },
          functions: [{ name: "f", returns: { loaded: true } }],
        }),
      ),
    ).toBe(false);
  });
});

describe("findLegacyEscape", () => {
  it("returns the path of the first text value with an escape", () => {
    expect(
      findLegacyEscape({
        name: "ok",
        actions: [{ body: "fine" }, { body: 'bad \\" value' }],
      }),
    ).toBe("actions[1].body");
    expect(findLegacyEscape('bad \\" value')).toBe("(body)");
  });

  it("returns undefined when no text value has an escape", () => {
    expect(
      findLegacyEscape({ a: [1, true, null, "x"], b: { c: "\\d+" } }),
    ).toBeUndefined();
  });

  it("does not treat a key as a value", () => {
    expect(findLegacyEscape({ 'k\\"': "x" })).toBeUndefined();
  });
});

describe("isCurrentEvaluation", () => {
  it("is true only for a numeric version of 2 or more", () => {
    expect(isCurrentEvaluation({ evaluationVersion: 2 })).toBe(true);
    expect(isCurrentEvaluation({ evaluationVersion: 3 })).toBe(true);

    for (const entity of [
      {},
      { evaluationVersion: 1 },
      { evaluationVersion: null },
      { evaluationVersion: "2" },
      null,
      undefined,
      "app",
    ]) {
      expect(isCurrentEvaluation(entity)).toBe(false);
    }
  });
});

describe("assertSafeForLegacyEvaluation", () => {
  const escaped = { body: 'say \\"hi\\"' };

  it("checks a write made outside a tool call", () => {
    expect(() => write(escaped)).toThrow(
      expect.objectContaining({ code: "legacy_evaluation", path: "body" }),
    );
    expect(() => write({ body: "say hi" })).not.toThrow();
  });

  it("never checks a read", () => {
    expect(() =>
      assertSafeForLegacyEvaluation("/api/v1/actions", undefined),
    ).not.toThrow();
    expect(() =>
      assertSafeForLegacyEvaluation("/api/v1/actions", { method: "GET" }),
    ).not.toThrow();
  });

  it("passes a write with no body", () => {
    expect(() =>
      assertSafeForLegacyEvaluation("/api/v1/applications/publish/app1", {
        method: "POST",
      }),
    ).not.toThrow();
  });

  it("refuses a body that is not JSON text, and says it could not be checked", () => {
    expect(() =>
      assertSafeForLegacyEvaluation("/api/v1/actions", {
        method: "POST",
        body: new FormData(),
      }),
    ).toThrow(
      expect.objectContaining({
        code: "legacy_evaluation",
        path: UNREADABLE_BODY,
        message: expect.stringContaining("could not be checked"),
      }),
    );
    expect(() =>
      assertSafeForLegacyEvaluation("/api/v1/actions", {
        method: "POST",
        body: "{not json",
      }),
    ).toThrow(expect.objectContaining({ code: "legacy_evaluation" }));
  });

  it("does not check a write that stores no code in an existing application", () => {
    for (const path of [
      "/api/v1/applications/import/workspace1",
      "/api/v1/actions/execute",
      "/api/v1/datasources/ds1/trigger",
    ]) {
      expect(() =>
        assertSafeForLegacyEvaluation(path, {
          method: "POST",
          body: new FormData(),
        }),
      ).not.toThrow();
    }
  });

  it("checks a path that only looks like an unchecked one", () => {
    for (const path of [
      "/api/v1/datasources",
      "/api/v1/datasources/ds1",
      "/api/v1/datasources/../trigger",
      "/api/v1/datasources/./trigger",
      "/api/v1/datasources/ds1/trigger?x=1",
      "/api/v1/datasources/ds1/trigger/extra",
      "/api/v1/applications/import/workspace1/extra",
      "/api/v1/actions/executeOnLoad",
    ]) {
      expect(() => write(escaped, path)).toThrow();
    }
  });

  it("checks an import into an existing application", () => {
    expect(() =>
      assertSafeForLegacyEvaluation(
        "/api/v1/applications/import/partial/workspace1/app1?pageId=p1",
        { method: "POST", body: new FormData() },
      ),
    ).toThrow(expect.objectContaining({ code: "legacy_evaluation" }));
  });

  it("skips the check after the tool call read an application on the current version", async () => {
    await inScope(() => {
      noteEvaluationFromRead(PAGES_ROUTE, {
        application: { id: "app1", evaluationVersion: 2 },
      });

      expect(() => write(escaped)).not.toThrow();
    });
  });

  it("checks after the tool call read an application with no version", async () => {
    await inScope(() => {
      noteEvaluationFromRead(PAGES_ROUTE, { application: { id: "app1" } });

      expect(() => write(escaped)).toThrow();
    });
  });

  it("checks when the tool call read one current and one legacy application", async () => {
    await inScope(() => {
      noteEvaluationFromRead(PAGES_ROUTE, {
        application: { id: "app1", evaluationVersion: 2 },
      });
      noteEvaluationFromRead(PAGES_ROUTE, { application: { id: "app2" } });

      expect(() => write(escaped)).toThrow();
    });
  });

  it("checks when the tool call read no application", async () => {
    await inScope(() => {
      noteEvaluationFromRead("/api/v1/actions/a1", { id: "a1", name: "Q" });
      noteEvaluationFromRead(PAGES_ROUTE, { pages: [] });

      expect(() => write(escaped)).toThrow();
    });
  });

  it("uses the version an answer states about itself, on any route", async () => {
    await inScope(() => {
      noteEvaluationFromRead("/api/v1/other/1", { evaluationVersion: 2 });

      expect(() => write(escaped)).not.toThrow();
    });
    await inScope(() => {
      noteEvaluationFromRead("/api/v1/other/1", { evaluationVersion: 1 });
      noteEvaluation(true);

      expect(() => write(escaped)).toThrow();
    });
  });

  it("keeps one tool call's reads away from another", async () => {
    await inScope(() => noteEvaluation(true));
    await inScope(() => {
      expect(() => write(escaped)).toThrow();
    });
  });
});

describe("withEvaluationScope", () => {
  const escaped = { body: 'say \\"hi\\"' };

  it("hands the tool's own answer to the refusal, for a write that failed after an earlier one worked", async () => {
    await expect(
      withEvaluationScope<string>(
        () => {
          try {
            write(escaped);
          } catch {
            return "created id-1, then failed";
          }

          return "done";
        },
        (path, outcome) => `refused at ${path}; tool said: ${outcome}`,
      ),
    ).resolves.toBe("refused at body; tool said: created id-1, then failed");
  });

  it("returns the tool's own answer when no write was refused", async () => {
    await expect(inScope(() => "done")).resolves.toBe("done");
  });

  it("replaces the answer of a tool that catches the refused write", async () => {
    await expect(
      inScope(() => {
        try {
          write(escaped);
        } catch {
          return "upstream failed";
        }

        return "done";
      }),
    ).resolves.toBe("refused at body");
  });

  it("replaces the error of a tool that lets the refused write throw", async () => {
    await expect(inScope(() => write(escaped) as never)).resolves.toBe(
      "refused at body",
    );
  });

  it("passes on any other error", async () => {
    await expect(
      inScope(() => {
        throw new Error("other");
      }),
    ).rejects.toThrow("other");
  });

  it("names the place and not the value", () => {
    expect(legacyEvaluationMessage("actions[0].body")).toContain(
      '"actions[0].body"',
    );
  });
});

// Each write route, through the real API client. The upstream answers every call with the same body.
describe("the API client checks every write route", () => {
  const BAD = 'say \\"hi\\"';
  const writes: [string, (api: AppsmithApi) => Promise<unknown>][] = [
    [
      "updateLayout",
      async (api) => api.updateLayout("app1", "p1", "l1", { text: BAD }),
    ],
    ["createAction", async (api) => api.createAction({ body: BAD })],
    ["updateAction", async (api) => api.updateAction("a1", { body: BAD })],
    ["createPage", async (api) => api.createPage({ name: BAD })],
    ["updatePage", async (api) => api.updatePage("p1", { name: BAD })],
    ["updateTheme", async (api) => api.updateTheme("app1", { name: BAD })],
    [
      "createActionCollection",
      async (api) => api.createActionCollection({ body: BAD }),
    ],
    [
      "updateActionCollection",
      async (api) => api.updateActionCollection("c1", { body: BAD }),
    ],
    [
      "updateActionCollectionBody",
      async (api) => api.updateActionCollectionBody("c1", { body: BAD }),
    ],
    ["createDatasource", async (api) => api.createDatasource({ name: BAD })],
    // updateCanvasSize has no row. Its payload builder parses the size against a fixed list and throws before
    // request(), so its body can never hold BAD.
  ];
  const checked = writes;

  function client(application: Record<string, unknown>) {
    const fetchFn = jest.fn(
      async () =>
        new Response(JSON.stringify({ data: { application } }), {
          status: 200,
        }),
    );
    const api = createAppsmithApi(
      "token",
      "http://appsmith.test",
      fetchFn as unknown as typeof fetch,
    );

    return { api, fetchFn };
  }

  it.each(checked)(
    "%s is refused for an application with no version, and nothing is sent",
    async (_name, send) => {
      const { api, fetchFn } = client({ id: "app1" });

      await inScope(async () => {
        await api.getApplication("app1");
        await expect(send(api)).rejects.toMatchObject({
          code: "legacy_evaluation",
        });
      });

      expect(fetchFn).toHaveBeenCalledTimes(1);
    },
  );

  it.each(writes)(
    "%s is sent for an application on the current version",
    async (_name, send) => {
      const { api, fetchFn } = client({ id: "app1", evaluationVersion: 2 });

      await inScope(async () => {
        await api.getApplication("app1");
        await send(api);
      });

      expect(fetchFn).toHaveBeenCalledTimes(2);
    },
  );

  it("takes no proof from the answer to a write", async () => {
    // The upstream answers every call with an entity that states the current version itself. A read of it would
    // count as proof. A write must not, because a write can answer with another application.
    const fetchFn = jest.fn(
      async () =>
        new Response(
          JSON.stringify({ data: { id: "other", evaluationVersion: 2 } }),
          { status: 200 },
        ),
    );
    const api = createAppsmithApi(
      "token",
      "http://appsmith.test",
      fetchFn as unknown as typeof fetch,
    );

    await inScope(async () => {
      await api.createPage({ name: "Plain" });
      await expect(api.createAction({ body: BAD })).rejects.toMatchObject({
        code: "legacy_evaluation",
      });
    });
    expect(fetchFn).toHaveBeenCalledTimes(1);

    // The same answer to a read does count, which shows the fixture can give proof.
    await inScope(async () => {
      await api.getPage("p1");
      await api.createAction({ body: BAD });
    });
    expect(fetchFn).toHaveBeenCalledTimes(3);
  });

  it.each(checked)(
    "%s is refused when the tool call read no application",
    async (_name, send) => {
      const { api, fetchFn } = client({ id: "app1", evaluationVersion: 2 });

      await inScope(async () => {
        await expect(send(api)).rejects.toMatchObject({
          code: "legacy_evaluation",
        });
      });

      expect(fetchFn).not.toHaveBeenCalled();
    },
  );
});
