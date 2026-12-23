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

  it("does not read a JS object name inside a string or a comment", () => {
    const jsMembers = new Map([
      ["Utils", new Set(["load"])],
      ["Other", new Set(["go"])],
    ]);
    const errors = collectPageErrors(
      input({
        jsMembers,
        layout: {
          dsl: {
            children: [
              { widgetName: "A", text: "{{ \"Utils.gone\" + 'Utils.lost' }}" },
              { widgetName: "B", text: "{{ /* Utils.old */ Utils.load() }}" },
              { widgetName: "C", text: '{{ "it\\"s Utils.quoted" }}' },
            ],
          },
        },
        collections: [
          {
            name: "Other",
            pageId: PAGE,
            body: 'export default {\n\t// Utils.note\n\tgo() { return "Utils.text"; },\n\tnext() { return Utils.missing(); }\n}',
          },
        ],
      }),
    );

    expect(errors.map((error: PageError) => error.message)).toEqual([
      "JS object Other reads Utils.missing, but that JS object has no member of that name",
    ]);
  });

  it("still reads the code after a string and after a comment", () => {
    const errors = collectPageErrors(
      input({
        jsMembers: new Map([["Utils", new Set(["load"])]]),
        layout: {
          dsl: {
            children: [
              { widgetName: "A", text: '{{ "a" + Utils.one() }}' },
              { widgetName: "B", text: "{{ /* note */ Utils.two() }}" },
              { widgetName: "C", text: "{{ `${Utils.three()}` }}" },
            ],
          },
        },
      }),
    );

    expect(errors.map((error: PageError) => error.message).sort()).toEqual([
      "a widget reads Utils.one, but the JS object has no member of that name",
      "a widget reads Utils.three, but the JS object has no member of that name",
      "a widget reads Utils.two, but the JS object has no member of that name",
    ]);
  });

  it("reads a binding that holds line breaks", () => {
    const errors = collectPageErrors(
      input({
        jsMembers: new Map([["Utils", new Set(["load"])]]),
        layout: {
          dsl: {
            children: [{ widgetName: "A", text: "{{\nUtils.gone()\n}}" }],
          },
        },
        actions: [
          {
            name: "Send",
            pageId: PAGE,
            actionConfiguration: { body: "{{\n\tUtils.payload()\n}}" },
          },
        ],
      }),
    );

    expect(errors.map((error: PageError) => error.message)).toEqual([
      "a widget reads Utils.gone, but the JS object has no member of that name",
      "query Send reads Utils.payload, but the JS object has no member of that name",
    ]);
  });

  it("does not take a quote in the text of a template literal for a string", () => {
    const errors = collectPageErrors(
      input({
        jsMembers: new Map([["Utils", new Set(["load"])]]),
        layout: {
          dsl: {
            children: [
              { widgetName: "A", text: "{{ `don't ${Utils.gone()}` }}" },
              { widgetName: "B", text: "{{ `https://x.io/${Utils.lost()}` }}" },
            ],
          },
        },
      }),
    );

    expect(errors.map((error: PageError) => error.message)).toEqual([
      "a widget reads Utils.gone, but the JS object has no member of that name",
      "a widget reads Utils.lost, but the JS object has no member of that name",
    ]);
  });

  it("does not read the text of a template literal as code, and reads the code in its ${ }", () => {
    const errors = collectPageErrors(
      input({
        jsMembers: new Map([
          ["Utils", new Set(["load"])],
          ["Other", new Set(["run"])],
        ]),
        layout: {
          dsl: {
            children: [
              { widgetName: "A", text: "{{ `Utils.text` }}" },
              {
                widgetName: "B",
                text: "{{ `see Utils.text ${Utils.inCode()} Utils.after` }}",
              },
              {
                widgetName: "C",
                text: '{{ `a ${ ok ? `in ${Utils.deep()} Utils.inner` : "Utils.str" } Utils.tail` + Utils.outside() }}',
              },
              {
                widgetName: "D",
                text: "{{ `${ { a: Utils.inObject() }.a } Utils.afterObject` }}",
              },
              { widgetName: "E", text: "{{ `never closed Utils.open" + " }}" },
              { widgetName: "F", text: "{{ `a \\` Utils.escaped ${1}` }}" },
            ],
          },
        },
        collections: [
          {
            name: "Other",
            pageId: PAGE,
            body: "export default { run() { return `Utils.gone ${Utils.real()}`; } }",
          },
        ],
      }),
    );

    expect(
      errors.map((error: PageError) => error.message.split(",")[0]).sort(),
    ).toEqual([
      "JS object Other reads Utils.real",
      "a widget reads Utils.deep",
      "a widget reads Utils.inCode",
      "a widget reads Utils.inObject",
      // A template literal that is never closed is read as code, as before.
      "a widget reads Utils.open",
      "a widget reads Utils.outside",
    ]);
  });

  it("ends a binding at the braces that close its own code", () => {
    const errors = collectPageErrors(
      input({
        jsMembers: new Map([["Utils", new Set(["run"])]]),
        layout: {
          dsl: {
            children: [
              {
                widgetName: "A",
                text: "{{ Utils.run({a: {b: 1}}) || Utils.afterObject() }}",
              },
              {
                widgetName: "B",
                text: "{{ {a: {b: Utils.nested()}}}} Utils.text {{ Utils.second() }}",
              },
              // A string that holds one brace: the braces do not pair up, so the binding ends at its first }}.
              {
                widgetName: "C",
                text: '{{ Utils.open("{") }} Utils.label {{ Utils.third() }}',
              },
              // Two bindings are never read as one, also when the braces in their strings pair up.
              {
                widgetName: "D",
                text: '{{ "{" + Utils.run() }} it\'s {{ Utils.fourth() + "}}" }}',
              },
              { widgetName: "E", text: '{{ "{" }} Utils.label {{ 1 + "}}" }}' },
            ],
          },
        },
      }),
    );

    expect(
      errors.map((error: PageError) => error.message.split(",")[0]).sort(),
    ).toEqual([
      "a widget reads Utils.afterObject",
      "a widget reads Utils.fourth",
      "a widget reads Utils.nested",
      "a widget reads Utils.open",
      "a widget reads Utils.second",
      "a widget reads Utils.third",
    ]);
  });

  it("does not count a brace in a string, a template literal or a comment of a binding", () => {
    const errors = collectPageErrors(
      input({
        jsMembers: new Map([["Utils", new Set(["run"])]]),
        layout: {
          dsl: {
            children: [
              // The binding ends at its first }}. The text after it is not code.
              { widgetName: "A", text: '{{ "}{" }} Utils.textA }}' },
              { widgetName: "B", text: "{{ `}{` }} Utils.textB }}" },
              { widgetName: "C", text: "{{ 1 /* }{ */ }} Utils.textC }}" },
              { widgetName: "D", text: "{{ '{' }} Utils.textD {{ '}' }}" },
              // The }} in the string does not end the binding.
              {
                widgetName: "E",
                text: '{{ fn("}}") || Utils.afterString() }}',
              },
              // A template literal inside the ${ } of another one: every brace is counted, and they pair up.
              { widgetName: "I", text: "{{ `${`}{`}` }} Utils.textI }}" },
              {
                widgetName: "J",
                text: "{{ `a ${ {b: {c: 1}}.b } }` || Utils.afterTemplate() }}",
              },
              // A ${ } does not stop the handling of the text around it.
              {
                widgetName: "K",
                text: "{{ `${a} }}` + Utils.afterBraces() }}",
              },
              {
                widgetName: "L",
                text: "{{ `{ ${a}` + f({b:{c:1}}) + Utils.afterOpenBrace() }}",
              },
              // A brace in a string inside a ${ } is not counted.
              {
                widgetName: "M",
                text: '{{ `${"{"}` + f({a:{b:1}}) + Utils.afterQuotedBrace() }}',
              },
              // A quote in a regex literal opens no string, so every brace is counted.
              {
                widgetName: "G",
                text: '{{ s.replace(/\'/g, "") + f({a:{b:1}}) || Utils.afterQuoteRegex() }}',
              },
              {
                widgetName: "H",
                text: '{{ s.replace(/\\//g, "-") + f({a:{b:1}}) || Utils.afterSlashRegex() }}',
              },
              // A string that is not closed: the binding ends at its first }}.
              { widgetName: "F", text: '{{ Utils.open(" }} Utils.textF' },
            ],
          },
        },
      }),
    );

    expect(
      errors.map((error: PageError) => error.message.split(",")[0]).sort(),
    ).toEqual([
      "a widget reads Utils.afterBraces",
      "a widget reads Utils.afterOpenBrace",
      "a widget reads Utils.afterQuoteRegex",
      "a widget reads Utils.afterQuotedBrace",
      "a widget reads Utils.afterSlashRegex",
      "a widget reads Utils.afterString",
      "a widget reads Utils.afterTemplate",
      "a widget reads Utils.open",
    ]);
  });

  it("reads many bindings with an open string or comment in one pass", () => {
    const started = Date.now();
    const errors = collectPageErrors(
      input({
        jsMembers: new Map([["Utils", new Set(["run"])]]),
        layout: {
          dsl: {
            a: `${'{{ " }} '.repeat(200_000)}{{ Utils.one() }}`,
            b: `${"{{ /* }} ".repeat(200_000)}{{ Utils.two() }}`,
          },
        },
      }),
    );

    expect(
      errors.map((error: PageError) => error.message.split(",")[0]).sort(),
    ).toEqual(["a widget reads Utils.one", "a widget reads Utils.two"]);
    expect(Date.now() - started).toBeLessThan(5_000);
  });

  it("does not join the names on the two sides of a comment into one word", () => {
    const body = [
      "export default { run(a, wait, x) {",
      "  a/*",
      "  */wait / Utils.afterBlockComment() / 2;",
      "  const r = x.match(return_ => 1) || 1;",
      "  return/**//Utils.inRegex/.test(x);",
      "} }",
    ].join("\n");
    const errors = collectPageErrors(
      input({
        jsMembers: new Map([
          ["Utils", new Set(["run"])],
          ["Other", new Set(["run"])],
        ]),
        collections: [{ name: "Other", pageId: PAGE, body }],
      }),
    );

    expect(
      errors.map((error: PageError) => error.message.split(",")[0]),
    ).toEqual(["JS object Other reads Utils.afterBlockComment"]);
  });

  it("reads many bindings whose braces do not pair up in one pass", () => {
    const started = Date.now();
    const errors = collectPageErrors(
      input({
        jsMembers: new Map([["Utils", new Set(["run"])]]),
        layout: {
          dsl: { text: `${"{{ { }} ".repeat(400_000)}{{ Utils.gone() }}` },
        },
      }),
    );

    expect(errors.map((error: PageError) => error.rule)).toEqual([
      "missing-js-member",
    ]);
    expect(Date.now() - started).toBeLessThan(5_000);
  });

  it("takes a regex literal out, and reads a division as code", () => {
    const body = [
      "export default { run(x, y) {",
      '  x.replace(/`/g, "");',
      "  Utils.betweenBackticks();",
      '  y.replace(/`/g, "");',
      '  const a = x.match(/[/"]Utils.inClass/) ? 1 : 2;',
      "  if (/Utils.inRegex'/.test(x)) return /Utils.afterReturn`/;",
      "  const half = x / 2 + Utils.afterDivision() / y;",
      "  const t = `${ /}/.test(x) ? Utils.inTemplate() : 1 } Utils.text`;",
      "  return (a + half) / Utils.last();",
      "} }",
    ].join("\n");
    const errors = collectPageErrors(
      input({
        jsMembers: new Map([
          ["Utils", new Set(["run"])],
          ["Other", new Set(["run"])],
        ]),
        collections: [{ name: "Other", pageId: PAGE, body }],
      }),
    );

    expect(
      errors.map((error: PageError) => error.message.split(",")[0]).sort(),
    ).toEqual([
      "JS object Other reads Utils.afterDivision",
      "JS object Other reads Utils.betweenBackticks",
      "JS object Other reads Utils.inTemplate",
      "JS object Other reads Utils.last",
    ]);
  });

  it("reads a division after a name that ends like a keyword, a name outside ASCII, a number and a property", () => {
    const body = [
      "export default { run(xin, myreturn, цена, o) {",
      "  const a = xin              / Utils.afterName() / 2;",
      "  const b = myreturn          / Utils.afterLongName() / 2;",
      "  const c = цена / Utils.afterOtherAlphabet() / 2;",
      "  const d = 1. / Utils.afterNumber() / 2;",
      "  const e = o.return / Utils.afterProperty() / 2;",
      "  const f = /abc\\",
      "  Utils.afterBackslash() / 2;",
      "  return a + b + c + d + e + f;",
      "} }",
    ].join("\n");
    const errors = collectPageErrors(
      input({
        jsMembers: new Map([
          ["Utils", new Set(["run"])],
          ["Other", new Set(["run"])],
        ]),
        collections: [{ name: "Other", pageId: PAGE, body }],
      }),
    );

    expect(
      errors.map((error: PageError) => error.message.split(",")[0]).sort(),
    ).toEqual([
      "JS object Other reads Utils.afterBackslash",
      "JS object Other reads Utils.afterLongName",
      "JS object Other reads Utils.afterName",
      "JS object Other reads Utils.afterNumber",
      "JS object Other reads Utils.afterOtherAlphabet",
      "JS object Other reads Utils.afterProperty",
    ]);
  });

  it("reads a text of the size limit that is all divisions in one pass", () => {
    const started = Date.now();
    const errors = collectPageErrors(
      input({
        jsMembers: new Map([
          ["Utils", new Set(["run"])],
          ["Other", new Set(["run"])],
        ]),
        collections: [
          {
            name: "Other",
            pageId: PAGE,
            body: `${"a/".repeat(2_400_000)}Utils.gone()`,
          },
        ],
      }),
    );

    expect(errors.map((error: PageError) => error.rule)).toEqual([
      "missing-js-member",
    ]);
    expect(Date.now() - started).toBeLessThan(5_000);
  });

  it("reads a long line of slashes that start no regex literal in one pass", () => {
    const started = Date.now();
    const errors = collectPageErrors(
      input({
        jsMembers: new Map([
          ["Utils", new Set(["run"])],
          ["Other", new Set(["run"])],
        ]),
        collections: [
          {
            name: "Other",
            pageId: PAGE,
            body: `${"(/[".repeat(500_000)}\nUtils.gone()`,
          },
        ],
      }),
    );

    expect(errors.map((error: PageError) => error.rule)).toEqual([
      "missing-js-member",
    ]);
    expect(Date.now() - started).toBeLessThan(5_000);
  });

  it("hides nothing after a backtick that opens no template literal", () => {
    const errors = collectPageErrors(
      input({
        jsMembers: new Map([
          ["Utils", new Set(["load"])],
          ["Other", new Set(["run"])],
        ]),
        collections: [
          {
            name: "Other",
            pageId: PAGE,
            body: "export default { run(x) { x.replace(/`/g, '');\n return Utils.gone(); } }",
          },
        ],
      }),
    );

    expect(errors.map((error: PageError) => error.message)).toEqual([
      "JS object Other reads Utils.gone, but that JS object has no member of that name",
    ]);
  });

  it("reads a long run of nested template literals with no recursion", () => {
    const depth = 200_000;
    const text = `{{ ${"`${".repeat(depth)}Utils.gone()${"}`".repeat(depth)} }}`;
    const errors = collectPageErrors(
      input({
        jsMembers: new Map([["Utils", new Set(["load"])]]),
        layout: { dsl: { text } },
      }),
    );

    expect(errors.map((error: PageError) => error.rule)).toEqual([
      "missing-js-member",
    ]);
  });

  it("keeps the too-large entry when the list is capped", () => {
    const errors = collectPageErrors(
      input({
        lintIssues: Array.from({ length: 200 }, () => ({
          sev: "warn" as const,
          rule: "overlap",
          msg: "overlaps",
        })),
        layout: {
          dsl: { children: Array.from({ length: 20_001 }, () => ({ t: "x" })) },
        },
      }),
    );

    expect(errors).toHaveLength(200);
    expect(errors[0].rule).toBe("too-large-to-check");
    expect(errors[0].severity).toBe("error");
  });

  it("keeps the order the entries were found in when the list is below the cap", () => {
    const errors = collectPageErrors(
      input({
        lintIssues: [
          { sev: "warn" as const, rule: "overlap", msg: "overlaps" },
        ],
        layout: {
          dsl: { children: Array.from({ length: 20_001 }, () => ({ t: "x" })) },
        },
      }),
    );

    expect(errors.map((error: PageError) => error.rule)).toEqual([
      "overlap",
      "too-large-to-check",
    ]);
  });

  it("stops at the value limit of the page, says so once, and reads no later part", () => {
    const errors = collectPageErrors(
      input({
        jsMembers: new Map([["Utils", new Set(["load"])]]),
        layout: {
          dsl: {
            first: "{{ Utils.seen() }}",
            children: Array.from({ length: 500_001 }, () => 1),
          },
        },
        actions: [
          {
            name: "A",
            pageId: PAGE,
            actionConfiguration: { body: "{{ Utils.a() }}" },
          },
          {
            name: "B",
            pageId: PAGE,
            actionConfiguration: { body: "{{ Utils.b() }}" },
          },
        ],
        collections: [{ name: "Other", pageId: PAGE, body: "Utils.c()" }],
      }),
    );

    expect(errors.map((error: PageError) => error.message)).toEqual([
      "the page is too large to check in full. From a widget on, JS object references were not checked",
    ]);
    expect(errors[0].rule).toBe("too-large-to-check");
    expect(errors[0].severity).toBe("error");
  });

  it("counts the values of every part against one limit", () => {
    const part = () => ({ values: Array.from({ length: 200_000 }, () => 1) });
    const errors = collectPageErrors(
      input({
        layout: { dsl: part() },
        actions: ["A", "B", "C"].map((name) => ({
          name,
          pageId: PAGE,
          actionConfiguration: part(),
        })),
      }),
    );

    expect(
      errors.map((error: PageError) => [error.entity, error.rule]),
    ).toEqual([["B", "too-large-to-check"]]);
    expect(errors[0].message).toBe(
      "the page is too large to check in full. From query B on, JS object references were not checked",
    );
  });

  it("stops at the text limit of the page, in a query and in a JS object", () => {
    const long = `{{ ${"x".repeat(3_000_000)} }}`;
    const inQuery = collectPageErrors(
      input({
        layout: { dsl: { text: long } },
        actions: [
          { name: "A", pageId: PAGE, actionConfiguration: { body: long } },
        ],
      }),
    );
    const inObject = collectPageErrors(
      input({
        jsMembers: new Map([["Utils", new Set(["load"])]]),
        layout: { dsl: { text: long } },
        collections: [
          { name: "Big", pageId: PAGE, body: long },
          { name: "Later", pageId: PAGE, body: "Utils.gone()" },
        ],
      }),
    );

    expect(inQuery.map((error: PageError) => error.message)).toEqual([
      "the page is too large to check in full. From query A on, JS object references were not checked",
    ]);
    expect(inObject.map((error: PageError) => error.message)).toEqual([
      "the page is too large to check in full. From JS object Big on, JS object references were not checked",
    ]);
  });

  it("does not count text with no binding against the text limit", () => {
    const image = "x".repeat(6_000_000);

    expect(
      collectPageErrors(
        input({
          jsMembers: new Map([["Utils", new Set(["load"])]]),
          layout: { dsl: { image, text: "{{ Utils.gone() }}" } },
        }),
      ).map((error: PageError) => error.rule),
    ).toEqual(["missing-js-member"]);
  });

  it("reads a page of exactly the value limit and the text limit in full", () => {
    // The layout object holds two values, and the list holds the rest.
    const errors = collectPageErrors(
      input({
        layout: {
          dsl: {
            children: Array.from({ length: 499_998 }, () => 1),
            text: `{{${"x".repeat(4_999_996)}}}`,
          },
        },
      }),
    );
    const oneMore = collectPageErrors(
      input({
        layout: {
          dsl: {
            children: Array.from({ length: 499_999 }, () => 1),
            text: "x",
          },
        },
      }),
    );
    const oneCharMore = collectPageErrors(
      input({
        layout: { dsl: { text: `{{${"x".repeat(4_999_997)}}}` } },
      }),
    );

    expect(errors).toEqual([]);
    expect(oneMore.map((error: PageError) => error.rule)).toEqual([
      "too-large-to-check",
    ]);
    expect(oneCharMore.map((error: PageError) => error.rule)).toEqual([
      "too-large-to-check",
    ]);
  });

  it("keeps the order at exactly the cap, and lists no entry twice above it", () => {
    const lint = (length: number) =>
      Array.from({ length }, () => ({
        sev: "warn" as const,
        rule: "overlap",
        msg: "overlaps",
      }));
    const layout = {
      dsl: { children: Array.from({ length: 20_001 }, () => ({ t: "x" })) },
    };
    const atCap = collectPageErrors(input({ lintIssues: lint(199), layout }));
    const above = collectPageErrors(input({ lintIssues: lint(250), layout }));

    expect(atCap).toHaveLength(200);
    expect(atCap[199].rule).toBe("too-large-to-check");
    expect(above).toHaveLength(200);
    expect(
      above.filter((error: PageError) => error.rule === "too-large-to-check"),
    ).toHaveLength(1);
    expect(above[0].rule).toBe("too-large-to-check");
  });

  it("checks many JS objects in one pass over the code", () => {
    const names = Array.from({ length: 2_000 }, (_, at) => `Obj${at}`);
    const started = Date.now();
    const errors = collectPageErrors(
      input({
        jsMembers: new Map(names.map((name) => [name, new Set(["run"])])),
        layout: {
          dsl: {
            text: `{{ ${names.map((name) => `${name}.run()`).join(";")}; Obj7.gone() }}`,
          },
        },
        collections: names.map((name) => ({
          name,
          pageId: PAGE,
          body: "export default { run() { return Obj1.run() } }",
        })),
      }),
    );

    expect(errors.map((error: PageError) => error.message)).toEqual([
      "a widget reads Obj7.gone, but the JS object has no member of that name",
    ]);
    expect(Date.now() - started).toBeLessThan(5_000);
  });

  it("still reports what the server says about a JS object after the page limit", () => {
    const errors = collectPageErrors(
      input({
        layout: { dsl: { children: Array.from({ length: 500_001 }, () => 1) } },
        collections: [
          {
            name: "Obj",
            pageId: PAGE,
            body: "x",
            errorReports: [{ message: "bad" }],
          },
        ],
      }),
    );

    expect(errors.map((error: PageError) => error.rule)).toEqual([
      "too-large-to-check",
      "js-object-error",
    ]);
  });

  it("reports a layout with too many text values to check", () => {
    const errors = collectPageErrors(
      input({
        jsMembers: new Map([["Utils", new Set(["load"])]]),
        layout: {
          dsl: { children: Array.from({ length: 20_001 }, () => ({ t: "x" })) },
        },
      }),
    );

    expect(
      errors.map((error: PageError) => [error.rule, error.severity]),
    ).toEqual([["too-large-to-check", "error"]]);
  });

  it("keeps reading the next binding after a comment or a string that is never closed", () => {
    const errors = collectPageErrors(
      input({
        jsMembers: new Map([["Utils", new Set(["load"])]]),
        layout: {
          dsl: {
            children: [
              { widgetName: "C", text: "{{ Utils.three() }}" },
              {
                widgetName: "B",
                text:
                  '{{ "ends in a backslash\\\\' + "\\" + " }}{{ Utils.two() }}",
              },
              {
                widgetName: "A",
                text: "{{ base + `/*` + 1 /* open }}{{ Utils.one() }}",
              },
            ],
          },
        },
      }),
    );

    expect(errors.map((error: PageError) => error.message).sort()).toEqual([
      "a widget reads Utils.one, but the JS object has no member of that name",
      "a widget reads Utils.three, but the JS object has no member of that name",
      "a widget reads Utils.two, but the JS object has no member of that name",
    ]);
  });

  it("reads a list too long to spread", () => {
    const errors = collectPageErrors(
      input({
        jsMembers: new Map([["Utils", new Set(["load"])]]),
        layout: {
          dsl: {
            children: [
              { widgetName: "A", text: "{{ Utils.gone() }}" },
              { rows: Array.from({ length: 300_000 }, () => 1) },
            ],
          },
        },
      }),
    );

    expect(errors.map((error: PageError) => error.rule)).toEqual([
      "missing-js-member",
    ]);
  });

  it("does not join an opening of one property with a closing of another", () => {
    const errors = collectPageErrors(
      input({
        jsMembers: new Map([["Utils", new Set(["load"])]]),
        layout: {
          dsl: {
            children: [
              {
                widgetName: "A",
                text: "an opening {{ only",
                label: "Utils.gone",
              },
              { widgetName: "B", text: "a closing }} only" },
            ],
          },
        },
      }),
    );

    expect(errors).toEqual([]);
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
