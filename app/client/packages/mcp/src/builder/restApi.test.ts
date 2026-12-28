import {
  buildRestActionDto,
  compileRestApi,
  mcpAuthoredRestConfig,
  mcpRestRequest,
  restApiEntityReads,
  restApiQueryReads,
  restApiSpecSchema,
} from "./restApi.js";

function parse(spec: unknown) {
  const result = restApiSpecSchema.safeParse(spec);

  if (!result.success) throw new Error("spec did not parse");

  return result.data;
}

const base = {
  name: "getUsers",
  applicationId: "app1",
  pageId: "page1",
  datasourceId: "storedRestDatasource",
  method: "GET",
  path: "/v1/users",
};

describe("compileRestApi — structured REST actions", () => {
  it("compiles safe query parameters and allowlisted headers", () => {
    const compiled = compileRestApi(
      parse({
        ...base,
        queryParameters: [
          { key: "limit", value: { literal: 25 } },
          {
            key: "userId",
            value: { widget: "UsersTable", property: "selectedRow.id" },
          },
        ],
        headers: [
          { key: "Accept", value: "application/json" },
          { key: "Content-Type", value: "application/json" },
        ],
      }),
    );

    expect(compiled).toMatchObject({
      path: "/v1/users",
      queryParameters: [
        { key: "limit", value: "25" },
        { key: "userId", value: "{{ UsersTable.selectedRow.id }}" },
      ],
      headers: [
        { key: "Accept", value: "application/json" },
        { key: "Content-Type", value: "application/json" },
      ],
      body: "",
      bodyFormData: [],
      apiContentType: "none",
    });
  });

  it("appends dynamic path segments from a widget (path '/us' + zip -> /us/{{ ZipInput.text }})", () => {
    const compiled = compileRestApi(
      parse({
        ...base,
        path: "/us",
        pathParams: [{ widget: "ZipInput", property: "text" }],
      }),
    );

    expect(compiled.path).toBe("/us/{{ ZipInput.text }}");
  });

  it("appends literal path segments and mixes them with a widget reference", () => {
    const compiled = compileRestApi(
      parse({
        ...base,
        path: "/api",
        pathParams: [
          { literal: "v2" },
          { widget: "CountrySelect", property: "selectedOptionValue" },
        ],
      }),
    );

    expect(compiled.path).toBe(
      "/api/v2/{{ CountrySelect.selectedOptionValue }}",
    );
  });

  it("rejects unsafe dynamic path segments (template syntax, slashes, raw bindings)", () => {
    for (const literal of ["a/b", "{{evil}}", "..", "a b"]) {
      expect(
        restApiSpecSchema.safeParse({ ...base, pathParams: [{ literal }] })
          .success,
      ).toBe(false);
    }
  });

  it("compiles JSON and form bodies with compiler-authored widget bindings", () => {
    const json = compileRestApi(
      parse({
        ...base,
        method: "PATCH",
        body: {
          type: "json",
          values: {
            name: { literal: "Ada" },
            active: { literal: true },
            userId: { widget: "UsersTable", property: "selectedRow.id" },
          },
        },
      }),
    );
    const form = compileRestApi(
      parse({
        ...base,
        method: "POST",
        body: {
          type: "form",
          fields: [
            { key: "name", value: { literal: "Ada" } },
            {
              key: "userId",
              value: { widget: "UsersTable", property: "selectedRow.id" },
            },
          ],
        },
      }),
    );

    expect(json).toMatchObject({
      body: '{"name":"Ada","active":true,"userId":{{ UsersTable.selectedRow.id }}}',
      bodyFormData: [],
      apiContentType: "application/json",
    });
    expect(form).toMatchObject({
      body: "",
      bodyFormData: [
        { key: "name", value: "Ada" },
        { key: "userId", value: "{{ UsersTable.selectedRow.id }}" },
      ],
      apiContentType: "application/x-www-form-urlencoded",
    });
  });

  it("builds a REST ActionDTO with the stored datasource", () => {
    const spec = parse({
      ...base,
      method: "POST",
      body: { type: "json", values: { name: { literal: "Ada" } } },
    });
    const dto = buildRestActionDto(spec, compileRestApi(spec)) as {
      name: string;
      pageId: string;
      datasource: { id: string };
      actionConfiguration: {
        path: string;
        httpMethod: string;
        httpVersion: string;
        formData: { apiContentType: string };
        body: string;
      };
    };

    expect(dto.name).toBe("getUsers");
    expect(dto.pageId).toBe("page1");
    expect(dto.datasource).toEqual({ id: "storedRestDatasource" });
    expect(dto.actionConfiguration).toMatchObject({
      path: "/v1/users",
      httpMethod: "POST",
      httpVersion: "HTTP11",
      formData: { apiContentType: "application/json" },
      body: '{"name":"Ada"}',
    });
  });
});

describe("APP-16375: the MCP-authored marker on a REST API", () => {
  function storedConfig(): Record<string, unknown> {
    const spec = parse({
      ...base,
      method: "POST",
      queryParameters: [{ key: "page", value: { literal: 2 } }],
      body: { type: "json", values: { name: { literal: "Ada" } } },
    });

    return structuredClone(
      (
        buildRestActionDto(spec, compileRestApi(spec)) as {
          actionConfiguration: Record<string, unknown>;
        }
      ).actionConfiguration,
    );
  }

  it("reads back the config the MCP wrote", () => {
    expect(mcpAuthoredRestConfig(storedConfig())).toEqual({
      httpMethod: "POST",
      path: "/v1/users",
      headers: [{ key: "Content-Type", value: "application/json" }],
      queryParameters: [{ key: "page", value: "2" }],
      body: '{"name":"Ada"}',
      bodyFormData: [],
      apiContentType: "application/json",
    });
  });

  it("still matches when the server adds fields to each row or drops an empty list", () => {
    const stored = storedConfig();

    stored.queryParameters = (
      stored.queryParameters as Record<string, unknown>[]
    ).map((row) => ({ ...row, editable: true }));
    delete stored.bodyFormData;
    // The server returns its defaults for fields the compiler leaves unset.
    stored.paginationType = "NONE";
    stored.timeoutInMillisecond = 10000;
    stored.encodeParamsToggle = true;

    expect(mcpAuthoredRestConfig(stored)).toBeDefined();
  });

  it.each([
    ["the path", (c: Record<string, unknown>) => (c.path = "/v1/admin")],
    [
      "a header",
      (c: Record<string, unknown>) =>
        (c.headers = [{ key: "Authorization", value: "Bearer secret" }]),
    ],
    ["the body", (c: Record<string, unknown>) => (c.body = '{"name":"Eve"}')],
    [
      "URL encoding",
      (c: Record<string, unknown>) => (c.encodeParamsToggle = false),
    ],
    [
      "smart JSON substitution",
      (c: Record<string, unknown>) =>
        (c.pluginSpecifiedTemplates = [{ value: false }]),
    ],
    ["pagination", (c: Record<string, unknown>) => (c.paginationType = "URL")],
    [
      "the timeout",
      (c: Record<string, unknown>) => (c.timeoutInMillisecond = 60000),
    ],
    [
      "the marker",
      (c: Record<string, unknown>) =>
        (c.formData = { apiContentType: "application/json" }),
    ],
  ])("hides the config after an edit to %s", (_label, edit) => {
    const stored = storedConfig();

    edit(stored);

    expect(mcpAuthoredRestConfig(stored)).toBeUndefined();
  });
});

describe("a { param } name and a file field", () => {
  const withQuery = (value: unknown) =>
    restApiSpecSchema.safeParse({
      applicationId: "a".repeat(24),
      pageId: "b".repeat(24),
      datasourceId: "c".repeat(24),
      name: "ListContacts",
      method: "GET",
      path: "/v1/contacts",
      queryParameters: [{ key: "after", value }],
    });

  it.each(["__proto__", "constructor", "toString", "prototype"])(
    "refuses the built-in name %s as a param",
    (param) => {
      expect(withQuery({ param }).success).toBe(false);
    },
  );

  it("accepts a plain param name", () => {
    expect(withQuery({ param: "after" }).success).toBe(true);
  });

  it("refuses fixed text for a file field, also when written as an expression", () => {
    const withFile = (value: unknown) =>
      restApiSpecSchema.safeParse({
        applicationId: "a".repeat(24),
        pageId: "b".repeat(24),
        datasourceId: "c".repeat(24),
        name: "Upload",
        method: "POST",
        path: "/v1/files",
        body: {
          type: "multipart",
          fields: [{ key: "file", type: "file", value }],
        },
      });

    expect(withFile({ literal: "abc" }).success).toBe(false);
    expect(withFile({ expr: "data:text/plain;base64,QQ==" }).success).toBe(
      false,
    );
    expect(withFile({ widget: "FilePicker1", property: "files" }).success).toBe(
      true,
    );
  });
});

describe("restApiSpecSchema — rejects injection and unbounded input", () => {
  const bad: [string, Record<string, unknown>][] = [
    ["absolute URL", { path: "https://attacker.example/users" }],
    ["protocol-relative path", { path: "//attacker.example/users" }],
    ["path traversal", { path: "/v1/../admin" }],
    ["template path", { path: "/v1/{{evil}}" }],
    ["path query string", { path: "/v1/users?admin=true" }],
    ["unsupported method", { method: "OPTIONS" }],
    [
      "raw query binding",
      { queryParameters: [{ key: "id", value: { literal: "{{evil()}}" } }] },
    ],
    [
      "unsafe widget property",
      {
        queryParameters: [
          {
            key: "id",
            value: { widget: "Table1", property: "selectedRow;run()" },
          },
        ],
      },
    ],
    [
      "arbitrary authorization header",
      { headers: [{ key: "Authorization", value: "Bearer secret" }] },
    ],
    [
      "templated header value",
      { headers: [{ key: "Accept", value: "{{evil()}}" }] },
    ],
    [
      "duplicate query key",
      {
        queryParameters: [
          { key: "id", value: { literal: 1 } },
          { key: "id", value: { literal: 2 } },
        ],
      },
    ],
    [
      "inline datasource config",
      { datasourceId: { url: "https://attacker.example" } },
    ],
    // JSON.stringify does not escape U+2028/U+2029, so before RAW_EXPRESSION covered them a literal carrying one
    // landed raw inside the persisted actionConfiguration.body — and assertBodySafe does not catch them either
    // (it only inspects `${`, backticks, and `{{`/`}}` balance).
    [
      "U+2028 line separator in a body literal",
      {
        method: "POST",
        body: {
          type: "json",
          values: { note: { literal: `a${String.fromCharCode(0x2028)}b` } },
        },
      },
    ],
    [
      "U+2029 paragraph separator in a query literal",
      {
        queryParameters: [
          {
            key: "note",
            value: { literal: `a${String.fromCharCode(0x2029)}b` },
          },
        ],
      },
    ],
  ];

  it.each(bad)("rejects %s", (_label, override) => {
    expect(restApiSpecSchema.safeParse({ ...base, ...override }).success).toBe(
      false,
    );
  });

  it("rejects a GET body and oversized compiled body", () => {
    const getWithBody = parse({
      ...base,
      body: { type: "json", values: { id: { literal: 1 } } },
    });
    const oversized = parse({
      ...base,
      method: "POST",
      body: {
        type: "json",
        values: Object.fromEntries(
          Array.from({ length: 10 }, (_, index) => [
            `field${index}`,
            { literal: "x".repeat(1000) },
          ]),
        ),
      },
    });

    expect(() => compileRestApi(getWithBody)).toThrow(
      "GET requests cannot include a body",
    );
    expect(() => compileRestApi(oversized)).toThrow("exceeds the size limit");
  });
});

// The REST plugin takes the type of the request from the Content-Type header, not from the body type. Without the
// header a JSON body goes out with no type, and an API that needs the type cannot read it.
describe("the Content-Type header of a request with a body", () => {
  function headersOf(spec: unknown) {
    return compileRestApi(parse(spec)).headers;
  }

  const json = { type: "json", values: { name: { literal: "Ada" } } };
  const form = {
    type: "form",
    fields: [{ key: "name", value: { literal: "Ada" } }],
  };

  it("adds application/json for a JSON body", () => {
    expect(headersOf({ ...base, method: "POST", body: json })).toEqual([
      { key: "Content-Type", value: "application/json" },
    ]);
  });

  it("adds application/x-www-form-urlencoded for a form body", () => {
    expect(headersOf({ ...base, method: "POST", body: form })).toEqual([
      { key: "Content-Type", value: "application/x-www-form-urlencoded" },
    ]);
  });

  it("keeps the other headers and adds the type after them", () => {
    expect(
      headersOf({
        ...base,
        method: "POST",
        headers: [{ key: "Accept", value: "application/json" }],
        body: json,
      }),
    ).toEqual([
      { key: "Accept", value: "application/json" },
      { key: "Content-Type", value: "application/json" },
    ]);
  });

  it("keeps a Content-Type header that the caller supplies", () => {
    expect(
      headersOf({
        ...base,
        method: "POST",
        headers: [
          { key: "Content-Type", value: "application/x-www-form-urlencoded" },
        ],
        body: json,
      }),
    ).toEqual([
      { key: "Content-Type", value: "application/x-www-form-urlencoded" },
    ]);
  });

  it("adds no header to a request with no body", () => {
    expect(headersOf(base)).toEqual([]);
    expect(headersOf({ ...base, method: "DELETE" })).toEqual([]);
  });

  it("writes the header to the stored action, and get_action reads it back", () => {
    const spec = parse({ ...base, method: "POST", body: json });
    const { actionConfiguration } = buildRestActionDto(
      spec,
      compileRestApi(spec),
    ) as { actionConfiguration: Record<string, unknown> };

    expect(actionConfiguration.headers).toEqual([
      { key: "Content-Type", value: "application/json" },
    ]);
    expect(
      mcpAuthoredRestConfig(structuredClone(actionConfiguration))?.headers,
    ).toEqual([{ key: "Content-Type", value: "application/json" }]);
  });
});

describe("computed request values: { expr } and { store }", () => {
  const recipients = {
    expr: {
      object: {
        to: { array: [{ widget: "EmailInput", property: "text" }] },
        tags: { store: "tags" },
        count: {
          fn: "length",
          args: [{ widget: "Recipients", property: "selectedRows" }],
        },
      },
    },
  };

  // The text between `{{ ` and ` }}` of a compiled value.
  function codeOf(value: string): string {
    expect(value.startsWith("{{ ")).toBe(true);
    expect(value.endsWith(" }}")).toBe(true);

    return value.slice(3, -3);
  }

  it("compiles a nested object with bindings into one JSON body value", () => {
    const compiled = compileRestApi(
      parse({
        ...base,
        method: "POST",
        body: {
          type: "json",
          values: { subject: { literal: "Hi" }, payload: recipients },
        },
      }),
    );

    expect(compiled.body.startsWith('{"subject":"Hi","payload":{{ ')).toBe(
      true,
    );
    expect(compiled.body.endsWith(" }}}")).toBe(true);

    const code = compiled.body.slice(
      '{"subject":"Hi","payload":{{ '.length,
      -4,
    );
    const evaluate = new Function(
      "EmailInput",
      "Recipients",
      "appsmith",
      `return ${code};`,
    );

    expect(
      evaluate(
        { text: "a@example.com" },
        { selectedRows: [1, 2, 3] },
        { store: { tags: ["x"] } },
      ),
    ).toEqual({ to: ["a@example.com"], tags: ["x"], count: 3 });
  });

  it("compiles an expr in a query parameter, a form field and a path segment", () => {
    const lower = {
      expr: {
        fn: "lower",
        args: [{ widget: "EmailInput", property: "text" }],
      },
    };
    const compiled = compileRestApi(
      parse({
        ...base,
        method: "POST",
        pathParams: [{ literal: "segments" }, lower],
        queryParameters: [{ key: "email", value: lower }],
        body: { type: "form", fields: [{ key: "email", value: lower }] },
      }),
    );
    const evaluate = (code: string) =>
      new Function("EmailInput", `return ${code};`)({ text: "A@B.Com" });

    expect(compiled.path.startsWith("/v1/users/segments/{{ ")).toBe(true);
    expect(
      evaluate(codeOf(compiled.path.slice("/v1/users/segments/".length))),
    ).toBe("a@b.com");
    expect(evaluate(codeOf(compiled.queryParameters[0].value))).toBe("a@b.com");
    expect(evaluate(codeOf(compiled.bodyFormData[0].value))).toBe("a@b.com");
  });

  it("reads a store key with { store }", () => {
    const compiled = compileRestApi(
      parse({
        ...base,
        pathParams: [{ store: "segmentId" }],
        queryParameters: [{ key: "cursor", value: { store: "cursor" } }],
      }),
    );

    expect(compiled.path).toBe("/v1/users/{{ appsmith.store.segmentId }}");
    expect(compiled.queryParameters).toEqual([
      { key: "cursor", value: "{{ appsmith.store.cursor }}" },
    ]);
  });

  it("sends an object as JSON text with toJson", () => {
    const compiled = compileRestApi(
      parse({
        ...base,
        queryParameters: [
          {
            key: "filter",
            value: {
              expr: {
                fn: "toJson",
                args: [
                  {
                    object: {
                      email: { widget: "EmailInput", property: "text" },
                    },
                  },
                ],
              },
            },
          },
        ],
      }),
    );

    expect(
      new Function(
        "EmailInput",
        `return ${codeOf(compiled.queryParameters[0].value)};`,
      )({ text: "a@b.com" }),
    ).toBe('{"email":"a@b.com"}');
  });

  it.each([
    ["a function call", { call: { object: "Helpers", function: "make" } }],
    ["a parameter", { param: "x" }],
    ["a brace in text", { fn: "concat", args: ["{", "x"] }],
    ["an unknown function", { fn: "eval", args: ["1"] }],
    ["raw code", "{{ evil() }}"],
  ])("refuses %s in an expr", (_name, expr) => {
    expect(
      restApiSpecSchema.safeParse({
        ...base,
        queryParameters: [{ key: "q", value: { expr } }],
      }).success,
    ).toBe(false);
  });

  it("still refuses a body with a raw binding next to an expr", () => {
    expect(
      restApiSpecSchema.safeParse({
        ...base,
        method: "POST",
        body: {
          type: "json",
          values: { a: recipients, b: { literal: "{{ evil() }}" } },
        },
      }).success,
    ).toBe(false);
  });

  it("refuses a path or a query parameter that compiles to more than the size limit", () => {
    const long = {
      fn: "concat",
      args: Array.from({ length: 8 }, () => "x".repeat(900)),
    };
    const big = { expr: { array: [long, long] } };

    expect(() =>
      compileRestApi(
        parse({ ...base, queryParameters: [{ key: "q", value: big }] }),
      ),
    ).toThrow("size limit");
    expect(() => compileRestApi(parse({ ...base, pathParams: [big] }))).toThrow(
      "size limit",
    );
  });

  it("reads back a config with a computed value through the marker", () => {
    const spec = parse({
      ...base,
      queryParameters: [{ key: "q", value: recipients }],
    });
    const compiled = compileRestApi(spec);
    const dto = buildRestActionDto(spec, compiled);

    expect(
      mcpAuthoredRestConfig(dto.actionConfiguration)?.queryParameters,
    ).toEqual(compiled.queryParameters);
  });

  it("lists the names a request reads as a widget", () => {
    const spec = parse({
      ...base,
      method: "POST",
      pathParams: [{ widget: "GetSegment", property: "data.id" }],
      body: {
        type: "json",
        values: {
          b: { expr: { table: "UsersTable", column: "id" } },
          c: { literal: "x" },
        },
      },
    });

    expect(restApiEntityReads(spec).sort()).toEqual([
      "GetSegment",
      "UsersTable",
    ]);
  });

  it("lists the queries an expr reads", () => {
    const spec = parse({
      ...base,
      method: "POST",
      pathParams: [{ expr: { query: "GetSegment", field: "id" } }],
      queryParameters: [
        { key: "a", value: { expr: { query: "GetUsers", field: "total" } } },
      ],
      body: {
        type: "json",
        values: { b: { expr: { array: [{ query: "GetUsers" }] } } },
      },
    });

    expect(restApiQueryReads(spec).sort()).toEqual(["GetSegment", "GetUsers"]);
  });
});

describe("the request get_action returns for a REST API the MCP wrote", () => {
  const spec = () =>
    parse({
      ...base,
      method: "POST",
      pathParams: ["segments", { store: "segmentId" }],
      queryParameters: [{ key: "limit", value: 25 }],
      headers: [{ key: "Accept", value: "application/json" }],
      body: {
        type: "json",
        values: {
          subject: "Hi",
          payload: {
            expr: {
              object: {
                to: { array: [{ widget: "Email", property: "text" }] },
              },
            },
          },
        },
      },
    });
  const stored = (keepRequest = true) => {
    const parsed = spec();

    return buildRestActionDto(parsed, compileRestApi(parsed), undefined, {
      keepRequest,
    }).actionConfiguration as Record<string, unknown> & {
      formData: Record<string, string>;
    };
  };

  it("returns the request in the form the tools take", () => {
    const request = mcpRestRequest(stored());

    expect(request).toEqual({
      method: "POST",
      path: "/v1/users",
      pathParams: [{ literal: "segments" }, { store: "segmentId" }],
      queryParameters: [{ key: "limit", value: { literal: 25 } }],
      headers: [{ key: "Accept", value: "application/json" }],
      body: spec().body,
    });
    // Sent back as it is, it compiles to the same config.
    expect(compileRestApi(parse({ ...base, ...request }))).toEqual(
      compileRestApi(spec()),
    );
  });

  it("stores the request as text with no brace, quote or backslash", () => {
    expect(stored().formData.mcpRequest).toMatch(/^[A-Za-z0-9_-]+$/);
  });

  it("returns nothing when the request was not kept", () => {
    expect(stored(false).formData.mcpRequest).toBeUndefined();
    expect(mcpRestRequest(stored(false))).toBeUndefined();
  });

  it("returns nothing when the config was edited after the MCP wrote it", () => {
    expect(mcpRestRequest({ ...stored(), path: "/v1/other" })).toBeUndefined();
  });

  it("returns nothing when the stored request does not compile to the config", () => {
    const config = stored();
    const other = buildRestActionDto(
      parse({ ...base, method: "POST", path: "/v1/other" }),
      compileRestApi(parse({ ...base, method: "POST", path: "/v1/other" })),
      undefined,
      { keepRequest: true },
    ).actionConfiguration as { formData: Record<string, string> };

    expect(
      mcpRestRequest({
        ...config,
        formData: {
          ...config.formData,
          mcpRequest: other.formData.mcpRequest,
        },
      }),
    ).toBeUndefined();
  });

  it("returns nothing, at once, for a stored request with a deep chain of fn nodes", () => {
    let deep: unknown = "x";

    // 18 levels: fast when each value is parsed once, and several seconds, not hours, if that is lost.
    for (let i = 0; i < 18; i += 1) deep = { fn: "trim", args: [deep] };

    const config = stored();
    const mcpRequest = Buffer.from(
      JSON.stringify({
        method: "GET",
        path: "/v1/users",
        queryParameters: [{ key: "q", value: { expr: deep } }],
      }),
      "utf8",
    ).toString("base64url");
    const started = Date.now();

    expect(
      mcpRestRequest({
        ...config,
        formData: { ...config.formData, mcpRequest },
      }),
    ).toBeUndefined();
    expect(Date.now() - started).toBeLessThan(1000);
  });

  it.each(["not base64 json", "e30", ""])(
    "returns nothing for the stored text %j",
    (mcpRequest) => {
      const config = stored();

      expect(
        mcpRestRequest({
          ...config,
          formData: { ...config.formData, mcpRequest },
        }),
      ).toBeUndefined();
    },
  );
});

describe("guards of computed values that a refactor could drop", () => {
  it.each([
    [
      "a JSON body",
      {
        type: "json",
        values: { id: { expr: { query: "OnlyHere", field: "id" } } },
      },
    ],
    [
      "a form field",
      {
        type: "form",
        fields: [
          { key: "id", value: { expr: { query: "OnlyHere", field: "id" } } },
        ],
      },
    ],
  ])("lists a query that only %s reads", (_where, body) => {
    expect(restApiQueryReads(parse({ ...base, method: "POST", body }))).toEqual(
      ["OnlyHere"],
    );
  });

  it("writes the text null for a missing value in toJson", () => {
    const compiled = compileRestApi(
      parse({
        ...base,
        queryParameters: [
          {
            key: "f",
            value: {
              expr: {
                fn: "toJson",
                args: [{ widget: "EmailInput", property: "missing" }],
              },
            },
          },
        ],
      }),
    );
    const code = compiled.queryParameters[0].value.slice(3, -3);

    expect(new Function("EmailInput", `return ${code};`)({})).toBe("null");
  });

  it("refuses a computed value over the size limit in a JSON body", () => {
    const part = {
      fn: "concat",
      args: Array.from({ length: 8 }, () => "x".repeat(900)),
    };
    const big = { expr: { array: [part, part] } };

    expect(() =>
      compileRestApi(
        parse({
          ...base,
          method: "POST",
          body: { type: "json", values: { a: big } },
        }),
      ),
    ).toThrow("size limit");
  });
});

describe("a multipart body", () => {
  const upload = (fields: unknown[]) =>
    parse({
      ...base,
      method: "POST",
      path: "/v1/contacts/imports",
      body: { type: "multipart", fields },
    });

  it("compiles each field with the type the editor stores", () => {
    const compiled = compileRestApi(
      upload([
        {
          key: "file",
          type: "file",
          value: { widget: "CsvPicker", property: "files" },
        },
        { key: "segment", type: "text", value: { store: "segmentId" } },
        { key: "note", value: "from the MCP" },
        {
          key: "tags",
          type: "array",
          value: { expr: { array: ["a", "b"] } },
        },
        {
          key: "options",
          type: "json",
          value: { expr: { object: { dedupe: true } } },
        },
      ]),
    );

    expect(compiled.apiContentType).toBe("multipart/form-data");
    expect(compiled.body).toBe("");
    expect(compiled.headers).toEqual([
      { key: "Content-Type", value: "multipart/form-data" },
    ]);
    expect(compiled.bodyFormData).toEqual([
      { key: "file", value: "{{ CsvPicker.files }}", type: "File" },
      { key: "segment", value: "{{ appsmith.store.segmentId }}", type: "Text" },
      { key: "note", value: "from the MCP", type: "Text" },
      { key: "tags", value: '{{ ["a", "b"] }}', type: "Array" },
      { key: "options", value: "{{ { dedupe: true } }}", type: "JSON" },
    ]);
  });

  it("refuses a literal as the value of a file field", () => {
    expect(
      restApiSpecSchema.safeParse({
        ...base,
        method: "POST",
        body: {
          type: "multipart",
          fields: [
            { key: "file", type: "file", value: "data:text/csv;base64,YQ==" },
          ],
        },
      }).success,
    ).toBe(false);
  });

  it("refuses an unknown field type and a multipart body on a GET", () => {
    expect(
      restApiSpecSchema.safeParse({
        ...base,
        method: "POST",
        body: {
          type: "multipart",
          fields: [{ key: "a", type: "binary", value: "x" }],
        },
      }).success,
    ).toBe(false);
    expect(() =>
      compileRestApi(
        parse({
          ...base,
          body: { type: "multipart", fields: [{ key: "a", value: "x" }] },
        }),
      ),
    ).toThrow("GET requests cannot include a body");
  });

  it("lists the queries and names its fields read", () => {
    const spec = upload([
      {
        key: "segment",
        value: { expr: { query: "GetSegment", field: "id" } },
      },
      {
        key: "file",
        type: "file",
        value: { widget: "CsvPicker", property: "files" },
      },
    ]);

    expect(restApiQueryReads(spec)).toEqual(["GetSegment"]);
    expect(restApiEntityReads(spec)).toContain("CsvPicker");
  });

  it("is shown by get_action, with its field types, and hidden after an edit", () => {
    const spec = upload([
      {
        key: "file",
        type: "file",
        value: { widget: "CsvPicker", property: "files" },
      },
      { key: "note", value: "hello" },
    ]);
    const config = buildRestActionDto(spec, compileRestApi(spec), undefined, {
      keepRequest: true,
    }).actionConfiguration as Record<string, unknown>;

    expect(mcpAuthoredRestConfig(config)?.bodyFormData).toEqual([
      { key: "file", value: "{{ CsvPicker.files }}", type: "File" },
      { key: "note", value: "hello", type: "Text" },
    ]);
    expect(mcpRestRequest(config)?.body).toEqual(spec.body);
    expect(
      mcpAuthoredRestConfig({
        ...config,
        bodyFormData: [
          { key: "file", value: "{{ CsvPicker.files }}", type: "Text" },
          { key: "note", value: "hello", type: "Text" },
        ],
      }),
    ).toBeUndefined();
  });

  it("keeps the digest of a form body written before field types existed", () => {
    const spec = parse({
      ...base,
      method: "POST",
      body: { type: "form", fields: [{ key: "a", value: "b" }] },
    });
    const compiled = compileRestApi(spec);

    expect(compiled.bodyFormData).toEqual([{ key: "a", value: "b" }]);
    expect(
      mcpAuthoredRestConfig(
        buildRestActionDto(spec, compiled).actionConfiguration,
      ),
    ).toBeDefined();
  });
});

describe("{ param }: a value a JS object function passes when it runs the action", () => {
  it("compiles to this.params in a query parameter, a body and a path segment", () => {
    const compiled = compileRestApi(
      parse({
        ...base,
        method: "POST",
        pathParams: [{ param: "segmentId" }],
        queryParameters: [{ key: "after", value: { param: "after" } }],
        body: { type: "json", values: { email: { param: "email" } } },
      }),
    );

    expect(compiled.path).toBe("/v1/users/{{ this.params.segmentId }}");
    expect(compiled.queryParameters).toEqual([
      { key: "after", value: "{{ this.params.after }}" },
    ]);
    expect(compiled.body).toBe('{"email":{{ this.params.email }}}');
  });

  it("reads no query and no widget", () => {
    const spec = parse({
      ...base,
      queryParameters: [{ key: "after", value: { param: "after" } }],
    });

    expect(restApiQueryReads(spec)).toEqual([]);
    expect(restApiEntityReads(spec)).toEqual([]);
  });

  it.each(["a.b", "a b", "{{x}}", "", "params['x']"])(
    "refuses the name %j",
    (param) => {
      expect(
        restApiSpecSchema.safeParse({
          ...base,
          queryParameters: [{ key: "after", value: { param } }],
        }).success,
      ).toBe(false);
    },
  );
});
