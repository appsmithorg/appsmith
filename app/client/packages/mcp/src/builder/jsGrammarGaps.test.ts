import {
  compileExpr,
  compileSteps,
  compileStepsBlock,
  type Expr,
  type ExprContext,
  exprKindKeys,
  exprKinds,
  exprSchema,
  REPEAT_MAX,
  type Step,
  stepKindKeys,
  stepKinds,
  stepSchema,
  stepsProblem,
  validateExpr,
  WAIT_MAX_MS,
} from "./jsExpr.js";
import {
  compileJsObject,
  compileJsObjectCode,
  jsObjectDefinitionSchema,
} from "./jsObject.js";

const ctx = (over: Partial<ExprContext> = {}): ExprContext => ({
  params: new Set(),
  vars: new Set(),
  constants: new Set(),
  functions: new Set(),
  allowItem: false,
  ...over,
});

function expr(input: unknown): Expr {
  const parsed = exprSchema.safeParse(input);

  if (!parsed.success) throw new Error(JSON.stringify(parsed.error.issues));

  return parsed.data;
}

function steps(input: unknown): Step[] {
  const parsed = stepSchema.array().safeParse(input);

  if (!parsed.success) throw new Error(JSON.stringify(parsed.error.issues));

  return parsed.data;
}

const evaluate = (input: unknown, scope: Record<string, unknown> = {}) =>
  new Function(...Object.keys(scope), `return ${compileExpr(expr(input))};`)(
    ...Object.values(scope),
  );

// Runs compiled steps as the body of an async function, in both layouts, and checks that they agree.
async function runSteps(
  input: unknown,
  scope: Record<string, unknown> = {},
  params: Record<string, unknown> = {},
): Promise<unknown> {
  const parsed = steps(input);
  const names = [...Object.keys(scope), ...Object.keys(params)];
  const values = [...Object.values(scope), ...Object.values(params)];
  const AsyncFunction = Object.getPrototypeOf(async () => {}).constructor;
  const oneLine = await new AsyncFunction(
    ...names,
    compileSteps(parsed).join(" "),
  )(...values);
  const readable = await new AsyncFunction(
    ...names,
    compileStepsBlock(parsed, "\t").join("\n"),
  )(...values);

  expect(readable).toEqual(oneLine);

  return oneLine;
}

describe("list functions", () => {
  it("concatArrays joins lists and skips what is not a list", () => {
    expect(
      evaluate(
        { fn: "concatArrays", args: [{ param: "a" }, { param: "b" }, null] },
        { a: [1, 2], b: [3] },
      ),
    ).toEqual([1, 2, 3]);
    expect(
      evaluate(
        { fn: "concatArrays", args: [{ param: "a" }, { param: "b" }] },
        { a: undefined, b: "text" },
      ),
    ).toEqual([]);
  });

  it("flatten removes one level of nesting", () => {
    expect(
      evaluate(
        { fn: "flatten", args: [{ param: "a" }] },
        { a: [[1, 2], 3, [[4]]] },
      ),
    ).toEqual([1, 2, 3, [4]]);
    expect(
      evaluate({ fn: "flatten", args: [{ param: "a" }] }, { a: 5 }),
    ).toEqual([]);
  });
});

describe("replaceTokens", () => {
  const replace = (text: string, values: unknown) =>
    evaluate(
      { fn: "replaceTokens", args: [{ param: "text" }, { param: "values" }] },
      { text, values },
    );

  it("replaces a placeholder with the value, or with its fallback", () => {
    const text = "Hi [[First-name|there]], your plan is [[ Plan ]].";

    expect(replace(text, { first_name: "Ada", plan: "Pro" })).toBe(
      "Hi Ada, your plan is Pro.",
    );
    expect(replace(text, { first_name: "", plan: null })).toBe(
      "Hi there, your plan is .",
    );
    expect(replace(text, undefined)).toBe("Hi there, your plan is .");
  });

  it("reads own keys only, and leaves other text alone", () => {
    expect(replace("[[constructor|x]] [[toString]] [a] [[]] [[ |y]]", {})).toBe(
      "x  [a] [[]] y",
    );
    expect(replace("no tokens", { a: 1 })).toBe("no tokens");
    expect(replace("[[n]]", { n: 0 })).toBe("0");
  });

  it("stays fast on text made to slow a regex down", () => {
    const started = Date.now();

    replace(`${"[[".repeat(50_000)}${"|".repeat(50_000)}`, {});
    expect(Date.now() - started).toBeLessThan(1000);
  });
});

describe("parseCsv", () => {
  const parse = (text: unknown) =>
    evaluate({ fn: "parseCsv", args: [{ param: "text" }] }, { text });

  it("gives one object for each row, by the header row", () => {
    expect(
      parse("Email, First name ,2nd-Address,\r\na@x.io,Ada\nb@x.io,\n\n"),
    ).toEqual([
      { email: "a@x.io", first_name: "Ada", _2nd_address: "", column_4: "" },
      { email: "b@x.io", first_name: "", _2nd_address: "", column_4: "" },
    ]);
  });

  it("reads quoted cells with commas, quotes and line breaks", () => {
    expect(
      parse('name,note\n"Lovelace, Ada","said ""hi""\nthen left"'),
    ).toEqual([{ name: "Lovelace, Ada", note: 'said "hi"\nthen left' }]);
  });

  it("gives an empty list for empty or missing text", () => {
    expect(parse("")).toEqual([]);
    expect(parse(undefined)).toEqual([]);
    expect(parse("only,a,header")).toEqual([]);
  });

  it("keeps a header such as __proto__ as a plain key", () => {
    const [row] = parse("__proto__,a\nx,1") as Record<string, unknown>[];

    expect(Object.keys(row)).toEqual(["proto", "a"]);
    expect(Object.getPrototypeOf(row)).toBe(Object.prototype);
    expect(({} as Record<string, unknown>).x).toBeUndefined();
  });

  it("refuses text over the size limit", () => {
    expect(() => parse("a".repeat(5_000_001))).toThrow("parseCsv");
  });

  it("refuses two headers that give the same key", () => {
    expect(() => parse("First name,first-name\nAda,Grace")).toThrow(
      "two columns have the name first_name",
    );
    expect(() => parse("column_2,,x\n1,2,3")).toThrow(
      "two columns have the name column_2",
    );
    expect(parse("a,,\n1,2,3")).toEqual([
      { a: "1", column_2: "2", column_3: "3" },
    ]);
  });
});

describe("a bounded loop: { repeat, while, do }", () => {
  it("loads every page of a cursor-based list into one array", async () => {
    const pages: Record<string, { data: { id: string }[]; has_more: boolean }> =
      {
        start: { data: [{ id: "a" }, { id: "b" }], has_more: true },
        b: { data: [{ id: "c" }], has_more: true },
        c: { data: [{ id: "d" }], has_more: false },
      };
    const store: Record<string, unknown> = {};
    const ListContacts = {
      run: jest.fn(async () => pages[String(store.cursor)]),
    };
    const result = await runSteps(
      [
        { let: "all", value: { array: [] } },
        { let: "more", value: true },
        { storeValue: "cursor", value: "start" },
        {
          repeat: 100,
          while: { var: "more" },
          do: [
            { run: "ListContacts", into: "page" },
            {
              set: "all",
              value: {
                fn: "concatArrays",
                args: [
                  { var: "all" },
                  { fn: "get", args: [{ var: "page" }, "data"] },
                ],
              },
            },
            {
              set: "more",
              value: { fn: "get", args: [{ var: "page" }, "has_more"] },
            },
            {
              storeValue: "cursor",
              value: {
                fn: "get",
                args: [
                  {
                    fn: "last",
                    args: [{ fn: "get", args: [{ var: "page" }, "data"] }],
                  },
                  "id",
                ],
              },
            },
          ],
        },
        { return: { var: "all" } },
      ],
      {
        ListContacts,
        storeValue: async (key: string, value: unknown) => {
          store[key] = value;
        },
      },
    );

    expect(result).toEqual([
      { id: "a" },
      { id: "b" },
      { id: "c" },
      { id: "d" },
    ]);
    // Three pages in each of the two layouts.
    expect(ListContacts.run).toHaveBeenCalledTimes(6);
  });

  it("stops at the count when the condition never turns false", async () => {
    expect(
      await runSteps([
        { let: "n", value: 0 },
        {
          repeat: 7,
          while: true,
          do: [{ set: "n", value: { op: "add", args: [{ var: "n" }, 1] } }],
        },
        { return: { var: "n" } },
      ]),
    ).toBe(7);
  });

  it("runs the count with no condition", async () => {
    expect(
      await runSteps([
        { let: "n", value: 0 },
        {
          repeat: 3,
          do: [{ set: "n", value: { op: "add", args: [{ var: "n" }, 1] } }],
        },
        { return: { var: "n" } },
      ]),
    ).toBe(3);
  });

  it.each([0, -1, 1.5, REPEAT_MAX + 1, "10"])(
    "refuses the count %p",
    (repeat) => {
      expect(stepSchema.safeParse({ repeat, do: [{ log: "x" }] }).success).toBe(
        false,
      );
    },
  );

  it("refuses a loop inside a loop", () => {
    expect(
      stepsProblem(
        steps([{ repeat: 2, do: [{ repeat: 2, do: [{ log: "x" }] }] }]),
        ctx(),
      ),
    ).toContain("inside another repeat");
  });

  it("refuses a call inside a loop, as a step and as a value", () => {
    const withFn = ctx({ functions: new Set(["other"]) });

    expect(
      stepsProblem(steps([{ repeat: 2, do: [{ call: "other" }] }]), withFn),
    ).toContain("call is not allowed inside a repeat");
    expect(
      stepsProblem(
        steps([{ repeat: 2, do: [{ log: { call: "other" } }] }]),
        withFn,
      ),
    ).toContain("call is not allowed inside a repeat");
    expect(
      stepsProblem(
        steps([
          {
            repeat: 2,
            do: [
              { if: true, then: [{ call: { object: "A", function: "f" } }] },
            ],
          },
        ]),
        withFn,
      ),
    ).toContain("call is not allowed inside a repeat");
    // A call before or after the loop is fine.
    expect(
      stepsProblem(
        steps([{ call: "other" }, { repeat: 2, do: [{ log: "x" }] }]),
        withFn,
      ),
    ).toBeUndefined();
  });

  it("refuses a loop inside a forEach, at any depth", () => {
    expect(
      stepsProblem(
        steps([
          {
            forEach: { array: [1, 2] },
            as: "row",
            do: [{ if: true, then: [{ repeat: 2, do: [{ log: "x" }] }] }],
          },
        ]),
        ctx(),
      ),
    ).toContain("a repeat cannot be inside a forEach");
    // A forEach inside a loop stays allowed.
    expect(
      stepsProblem(
        steps([
          {
            repeat: 2,
            do: [{ forEach: { array: [1] }, as: "row", do: [{ log: "x" }] }],
          },
        ]),
        ctx(),
      ),
    ).toBeUndefined();
  });

  it("checks the scope of the condition and the body", () => {
    expect(
      stepsProblem(
        steps([{ repeat: 2, while: { var: "missing" }, do: [{ log: "x" }] }]),
        ctx(),
      ),
    ).toContain("missing");
    expect(
      stepsProblem(
        steps([{ repeat: 2, do: [{ set: "missing", value: 1 }] }]),
        ctx(),
      ),
    ).toContain("missing");
  });
});

describe("{ wait }", () => {
  it("waits the given milliseconds", async () => {
    const setTimeout = jest.fn((done: () => void) => done());

    await runSteps([{ wait: 1500 }, { return: 1 }], { setTimeout });
    expect(setTimeout).toHaveBeenCalledWith(expect.any(Function), 1500);
  });

  it.each([0, -5, 2.5, WAIT_MAX_MS + 1, "100", { var: "ms" }])(
    "refuses %p",
    (wait) => {
      expect(stepSchema.safeParse({ wait }).success).toBe(false);
    },
  );
});

describe("{ errorStatus } inside onError", () => {
  const failing = (statusCode: unknown) => {
    const Send: Record<string, unknown> = {
      run: async () => {
        Send.responseMeta = { statusCode };
        throw new Error("failed");
      },
    };

    return Send;
  };
  const read = [
    {
      run: "Send",
      onError: [{ return: { errorStatus: true } }],
    },
    { return: "sent" },
  ];

  it.each([
    ["429 TOO_MANY_REQUESTS", 429],
    ["404", 404],
    [500, 500],
    [undefined, null],
    ["PE-ARG-5000", null],
  ])("reads the status %p as %p", async (statusCode, expected) => {
    expect(await runSteps(read, { Send: failing(statusCode) })).toBe(expected);
  });

  it("gives null when the query has no response data", async () => {
    expect(
      await runSteps(read, {
        Send: {
          run: async () => {
            throw new Error("failed");
          },
        },
      }),
    ).toBeNull();
  });

  it("is refused outside onError, and in a value outside the grammar of steps", () => {
    expect(
      stepsProblem(steps([{ return: { errorStatus: true } }]), ctx()),
    ).toContain("onError");
    expect(validateExpr(expr({ errorStatus: true }), ctx())).toContain(
      "onError",
    );
  });

  it("gives the status of the failed call, also after the handler runs the query again", async () => {
    let calls = 0;
    const Send: Record<string, unknown> = {
      run: async () => {
        calls += 1;

        // runSteps runs the steps twice, once for each layout. Every odd call fails.
        if (calls % 2 === 1) {
          Send.responseMeta = { statusCode: "429 TOO_MANY_REQUESTS" };
          throw new Error("failed");
        }

        Send.responseMeta = { statusCode: "200 OK" };
      },
    };

    expect(
      await runSteps(
        [
          {
            run: "Send",
            onError: [{ run: "Send" }, { return: { errorStatus: true } }],
          },
        ],
        { Send },
      ),
    ).toBe(429);
    expect(calls).toBe(4);
  });

  it.each([
    ["let", [{ let: "Send", value: 0 }]],
    ["into", [{ run: "Other", into: "Send" }]],
    [
      "a forEach alias",
      [
        {
          forEach: { array: [1] },
          as: "Send",
          do: [{ let: "seen", value: { var: "Send" } }],
        },
      ],
    ],
  ])(
    "is not changed by a handler local with the name of the query (%s)",
    async (_, shadow) => {
      const handler = [...shadow, { return: { errorStatus: true } }];

      expect(
        stepsProblem(steps([{ run: "Send", onError: handler }]), ctx()),
      ).toBeUndefined();
      expect(
        await runSteps([{ run: "Send", onError: handler }], {
          Send: failing("429"),
          Other: { run: async () => 1 },
        }),
      ).toBe(429);
    },
  );

  it("adds no status capture to a handler that does not read it", () => {
    const plain = steps([{ run: "Send", onError: [{ showAlert: "failed" }] }]);

    expect(compileSteps(plain).join(" ")).not.toContain("$s");
    expect(compileStepsBlock(plain, "\t").join("\n")).not.toContain("$s");
  });

  it("keeps the status of the outer call after an inner handler read its own", async () => {
    expect(
      await runSteps(
        [
          {
            run: "Outer",
            onError: [
              { let: "before", value: { errorStatus: true } },
              {
                run: "Inner",
                onError: [{ let: "inner", value: { errorStatus: true } }],
              },
              {
                return: {
                  array: [{ var: "before" }, { errorStatus: true }],
                },
              },
            ],
          },
        ],
        { Outer: failing("500"), Inner: failing("404") },
      ),
    ).toEqual([500, 500]);
  });

  it("reads the query of the nearest onError", async () => {
    const Outer = failing("500");
    const Inner = failing("404");

    expect(
      await runSteps(
        [
          {
            run: "Outer",
            onError: [
              { run: "Inner", onError: [{ return: { errorStatus: true } }] },
            ],
          },
        ],
        { Outer, Inner },
      ),
    ).toBe(404);
  });
});

describe("unique lower-case emails from pasted text", () => {
  it("works with the functions of the grammar", () => {
    expect(
      evaluate(
        {
          fn: "unique",
          args: [
            {
              fn: "filter",
              args: [
                {
                  fn: "map",
                  args: [
                    {
                      fn: "split",
                      args: [{ param: "text" }, { sep: "commaOrNewline" }],
                    },
                    {
                      fn: "lower",
                      args: [{ fn: "trim", args: [{ item: true }] }],
                    },
                  ],
                },
                { fn: "isEmail", args: [{ item: true }] },
              ],
            },
          ],
        },
        {
          text: " Ada@X.io,\nada@x.io\r\n\nbob@x.io , not-an-email, a@b, a b@c.io",
        },
      ),
    ).toEqual(["ada@x.io", "bob@x.io"]);
  });
});

describe("constants with nested JSON", () => {
  const definition = (constants: unknown) => ({
    constants,
    functions: [{ name: "read", steps: [{ return: { constant: "config" } }] }],
  });

  it("accepts lists and objects, and writes them as JSON", () => {
    const parsed = jsObjectDefinitionSchema.parse(
      definition({
        config: {
          sizes: [1, 2, { wide: true }],
          labels: { "first name": "Name" },
        },
      }),
    );

    expect(compileJsObjectCode(parsed)).toContain(
      'config: { "sizes": [ 1, 2, { "wide": true } ], "labels": { "first name": "Name" } }',
    );
    expect(
      compileJsObjectCode(
        jsObjectDefinitionSchema.parse(definition({ config: 50, empty: {} })),
      ),
    ).toContain("config: 50, empty: {}");
  });

  it.each([
    ["a __proto__ key", { config: JSON.parse('{"__proto__": {"a": 1}}') }],
    ["binding text in a nested value", { config: { a: ["{{ x }}"] } }],
    ["binding text in a nested key", { config: { "{{ x }}": 1 } }],
    [
      "a value that is too large",
      { config: { a: "x".repeat(900), b: Array(40).fill("y".repeat(900)) } },
    ],
  ])("refuses %s", (_name, constants) => {
    expect(
      jsObjectDefinitionSchema.safeParse(definition(constants)).success,
    ).toBe(false);
  });

  it("refuses JSON nested too deep", () => {
    let deep: unknown = 1;

    for (let i = 0; i < 12; i += 1) deep = [deep];

    expect(
      jsObjectDefinitionSchema.safeParse(definition({ config: deep })).success,
    ).toBe(false);
  });
});

describe("text checks", () => {
  it("contains looks for text in text", () => {
    expect(evaluate({ fn: "contains", args: ["a@b.io", "@"] })).toBe(true);
    expect(evaluate({ fn: "contains", args: [null, "@"] })).toBe(false);
    expect(
      evaluate({ fn: "contains", args: [{ param: "v" }, "1"] }, { v: 210 }),
    ).toBe(true);
  });

  it.each([
    ["ada@x.io", true],
    ["a.b+c@mail.example.org", true],
    ["a@b", false],
    ["a b@c.io", false],
    ["a@b..io", false],
    ["@b.io", false],
    [`${"a".repeat(250)}@b.io`, false],
    [42, false],
    [null, false],
  ])("isEmail of %p is %p", (value, expected) => {
    expect(
      evaluate({ fn: "isEmail", args: [{ param: "v" }] }, { v: value }),
    ).toBe(expected);
  });

  it("isEmail stays fast on text made to slow a regex down", () => {
    const isEmail = new Function(
      "v",
      `return ${compileExpr(expr({ fn: "isEmail", args: [{ param: "v" }] }))};`,
    );
    const hostile = `a@${".a".repeat(120)} `;
    const started = Date.now();

    for (let i = 0; i < 2000; i += 1) expect(isEmail(hostile)).toBe(false);

    expect(Date.now() - started).toBeLessThan(1000);
  });
});

describe("the call-depth guard and the editor's linter", () => {
  const definition = jsObjectDefinitionSchema.parse({
    functions: [
      {
        name: "send",
        steps: [
          { call: { object: "Utils", function: "count" }, into: "n" },
          { return: { var: "n" } },
        ],
      },
    ],
  });

  // The linter reports `<object>.<name>` and `<object>["<name>"]` when <name> is not a member of the object. It
  // does not check `<object>[<identifier>]`.
  it("does not read the counter as a named member in the readable layout", () => {
    const body = compileJsObject(definition, { readable: true });

    expect(body).not.toMatch(/this\.mcpCallDepth/);
    expect(body).not.toMatch(/this\[["']mcpCallDepth/);
    expect(body).toContain("this[$d]");
  });

  it("keeps the text of the one-line layout, which a marker is recognised by", () => {
    expect(compileJsObjectCode(definition)).toContain(
      "this.mcpCallDepth ?? 0) >= 32",
    );
  });

  it("still stops a cycle of calls, and leaves the counter at 0", async () => {
    const body = compileJsObject(definition, { readable: true });
    const source = body.slice(body.indexOf("{"), body.lastIndexOf("}") + 1);
    const build = new Function("Utils", `return (${source});`);
    const Utils: { count: () => Promise<unknown> } = { count: async () => 1 };
    const object = build(Utils) as {
      send: () => Promise<unknown>;
      mcpCallDepth?: number;
    };

    expect(await object.send()).toBe(1);
    expect(object.mcpCallDepth).toBe(0);

    Utils.count = async () => object.send();
    await expect(object.send()).rejects.toThrow("call depth exceeded 32");
    expect(object.mcpCallDepth).toBe(0);
  });
});

describe("parsing time does not grow with nesting", () => {
  // Each level used to be parsed by several union members, so 14 levels took about 15 seconds.
  it("refuses a deep chain of fn nodes at once", () => {
    let deep: unknown = "x";

    // 18 levels: fast when each value is parsed once, and several seconds, not hours, if that is lost.
    for (let i = 0; i < 18; i += 1) deep = { fn: "trim", args: [deep] };

    const started = Date.now();
    const parsed = exprSchema.safeParse(deep);

    expect(Date.now() - started).toBeLessThan(1000);
    // The value has the right shape. Its depth is refused by the check after the parse.
    expect(parsed.success).toBe(true);
    expect(validateExpr(parsed.data as Expr, ctx())).toContain("nests deeper");
  });

  it("parses a deep chain of steps at once", () => {
    let deep: unknown[] = [{ log: "x" }];

    // 18 levels: fast when each value is parsed once, and several seconds, not hours, if that is lost.
    for (let i = 0; i < 18; i += 1) deep = [{ if: true, then: deep }];

    const started = Date.now();
    const parsed = stepSchema.array().safeParse(deep);

    expect(Date.now() - started).toBeLessThan(1000);
    expect(parsed.success).toBe(true);
    expect(stepsProblem(parsed.data as Step[], ctx())).toBeDefined();
  });

  it("names the keys when a value is no known expression or step", () => {
    const expression = exprSchema.safeParse({ nope: 1 });
    const step = stepSchema.safeParse({ nope: 1 });

    expect(JSON.stringify(expression.error?.issues)).toContain(
      "not a known expression",
    );
    expect(JSON.stringify(step.error?.issues)).toContain("not a known step");
    expect(exprSchema.safeParse([1]).success).toBe(false);
  });

  it("reports a problem deep in a value with its path", () => {
    const parsed = exprSchema.safeParse({
      op: "add",
      args: [
        1,
        { fn: "trim", args: [{ widget: "bad name", property: "text" }] },
      ],
    });

    expect(parsed.success).toBe(false);
    expect(parsed.error?.issues[0].path).toEqual([
      "args",
      1,
      "args",
      0,
      "widget",
    ]);
  });
});

describe("returns: { errorStatus: true }", () => {
  it("is refused outside onError, and is not written as a plain record", () => {
    const parsed = jsObjectDefinitionSchema.safeParse({
      functions: [{ name: "f", returns: { errorStatus: true } }],
    });

    expect(parsed.success).toBe(false);
    expect(JSON.stringify(parsed.error?.issues)).toContain("onError");
  });
});

describe("the kinds of the grammar", () => {
  it("lists one key for each expression kind and each step kind", () => {
    expect(exprKinds()).toEqual(
      expect.arrayContaining(["param", "fn", "op", "call", "errorStatus"]),
    );
    expect(stepKinds()).toEqual(
      expect.arrayContaining(["let", "run", "repeat", "wait", "call"]),
    );
    expect(new Set(exprKinds()).size).toBe(exprKinds().length);
    expect(new Set(stepKinds()).size).toBe(stepKinds().length);
  });

  it("no kind accepts a key that names another kind", () => {
    for (const keysOf of [exprKindKeys(), stepKindKeys()]) {
      const kinds = new Set(Object.keys(keysOf));

      for (const [kind, keys] of Object.entries(keysOf)) {
        // Every kind's shape was found, and it holds its own key.
        expect(keys).toContain(kind);
        expect(keys.filter((key) => key !== kind && kinds.has(key))).toEqual(
          [],
        );
      }
    }
  });
});

describe("the while of a repeat", () => {
  it("refuses a call, in the same way as the steps of the repeat", () => {
    expect(
      stepsProblem(
        steps([{ repeat: 5, while: { call: "other" }, do: [{ wait: 100 }] }]),
        ctx({ functions: new Set(["other"]) }),
      ),
    ).toMatch(/call is not allowed inside a repeat/);
  });
});
