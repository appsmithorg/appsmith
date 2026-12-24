import { createHash } from "node:crypto";
import { z } from "zod";
import {
  bindingExprProblem,
  bindingExprQueries,
  bindingExprReads,
  bindingExprSchema,
  compileBindingExpr,
} from "./bindingExpr.js";
import type { Expr } from "./jsExpr.js";
import {
  expectedShapes,
  PROTOTYPE_PROPERTY_NAMES,
  RAW_EXPRESSION,
  storedId,
  storeKeySchema,
} from "./schema.js";
import { canonicalStableSerialize } from "./semantic.js";

const MAX_BODY_BYTES = 8 * 1024;
// U+2028/U+2029 are included for the same reason schema.ts documents: JSON.stringify does NOT escape them, so a
// literal carrying one rides through emitValue() into the persisted actionConfiguration.body and can terminate the
// emitted string literal on a pre-ES2019 engine. assertBodySafe does not catch them either — it only looks for
// `${`, backticks, and unbalanced `{{`/`}}`.
const BINDING_IDENTIFIER = /^[A-Za-z_][A-Za-z0-9_]*$/;
const PROPERTY_PATH = /^[A-Za-z_][A-Za-z0-9_.]*$/;
const FIELD_KEY = /^[A-Za-z][A-Za-z0-9_.-]*$/;
const PATH_SEGMENT = /^[A-Za-z0-9][A-Za-z0-9._~-]*$/;
const SAFE_BINDING =
  /^\{\{ [A-Za-z_][A-Za-z0-9_]*\.[A-Za-z_][A-Za-z0-9_.]* \}\}$/;

const actionName = z
  .string()
  .min(1)
  .max(64)
  .regex(BINDING_IDENTIFIER, "must be alphanumeric/underscore");

// Stored IDs use the shared `storedId` schema — see schema.ts for why the charset is the security property here.
const identifier = storedId;

const literalScalar = z.union([
  z
    .string()
    .max(1000)
    .refine((value) => !RAW_EXPRESSION.test(value), "no template syntax"),
  z.number().finite(),
  z.boolean(),
  z.null(),
]);

// A computed value: a tree of the closed expression grammar (jsExpr.ts), with the rules of a widget binding
// (bindingExpr.ts). It may build a nested object or array, and read widgets, the store, the signed-in user and
// query data. The agent writes no code: compileExpr owns every character of the binding.
const exprRef = bindingExprSchema.superRefine((value, ctx) => {
  const problem = bindingExprProblem(value.expr);

  if (problem) {
    ctx.addIssue({
      code: z.ZodIssueCode.custom,
      message: problem,
      path: ["expr"],
    });
  }
});

function literalShorthand(value: unknown): unknown {
  return typeof value === "string" ||
    typeof value === "number" ||
    typeof value === "boolean"
    ? { literal: value }
    : value;
}

// A key of the Appsmith store. Short form of `{ expr: { store: key } }`.
const storeRef = z.object({ store: storeKeySchema }).strict();

// A value a JS object function passes when it runs the action: `{ run: "ListContacts", with: { after: … } }` makes
// `this.params.after` available inside the request. Compiled to the checked binding `{{ this.params.<name> }}`, as in
// the Mongo builder. Without a caller, the value is empty. A GET with such a value still runs on page load: it is a
// read, and it then loads its first page. A Mongo query that reads a param is manual, because an empty value there
// widens a filter.
const paramRef = z
  .object({
    param: z
      .string()
      .min(1)
      .max(64)
      .regex(/^[A-Za-z_][A-Za-z0-9_]*$/, "must be a plain identifier")
      // The same rule as a member name of a JS object: no name of Object.prototype.
      .refine(
        (name) => !PROTOTYPE_PROPERTY_NAMES.has(name) && name !== "prototype",
        "must not be a built-in property name",
      ),
  })
  .strict();

// Plain text, a number or a boolean is a short form of `{ literal }`.
const valueRef = z.preprocess(
  literalShorthand,
  z.union(
    [
      z.object({ literal: literalScalar }).strict(),
      z
        .object({
          widget: actionName,
          property: z
            .string()
            .min(1)
            .max(128)
            .regex(PROPERTY_PATH, "must be a dotted identifier path"),
        })
        .strict(),
      storeRef,
      paramRef,
      exprRef,
    ],
    expectedShapes(
      "{ literal: <text, number, true, false or null> }, { widget: <name>, property: <path> }, { store: <key> }, { param: <name> } or { expr: <tree> }",
    ),
  ),
);

const keyValueRef = z
  .object({
    key: z.string().min(1).max(64).regex(FIELD_KEY, "must be a safe key"),
    value: valueRef,
  })
  .strict();

// One field of a multipart body. `type` is how the server sends the field, as in the editor:
// - text (default): the value as plain text;
// - file: one file or a list of files, as the `files` of a file picker gives them (name, type, data). A file
//   comes from a widget, the store or a computed value, never from a literal;
// - array: one part for each item of a list;
// - json: the value as a JSON part.
const MULTIPART_TYPES = {
  text: "Text",
  file: "File",
  array: "Array",
  json: "JSON",
} as const;

const multipartField = z
  .object({
    key: z.string().min(1).max(64).regex(FIELD_KEY, "must be a safe key"),
    type: z.enum(["text", "file", "array", "json"]).default("text"),
    value: valueRef,
  })
  .strict()
  .refine(
    (field) =>
      field.type !== "file" ||
      !(
        "literal" in field.value ||
        // A fixed value written as an expression is still fixed text.
        ("expr" in field.value &&
          (field.value.expr === null || typeof field.value.expr !== "object"))
      ),
    "a file field takes { widget, property } (for example the files of a file picker), { store } or a computed { expr }, not fixed text",
  );

// A single dynamic path segment: either a safe literal segment, or a validated widget-property reference (e.g. a
// zip code from an input). Literal segments use the same conservative charset as the static path; a widget
// reference compiles to `{{ Widget.property }}` and is checked by SAFE_BINDING. The agent never writes raw `{{ }}`.
// A segment may also be a store key or a computed value, as in valueRef.
const pathSegmentRef = z.preprocess(
  literalShorthand,
  z.union(
    [
      z
        .object({
          literal: z
            .string()
            .min(1)
            .max(200)
            .regex(PATH_SEGMENT, "must be a safe path segment"),
        })
        .strict(),
      z
        .object({
          widget: actionName,
          property: z
            .string()
            .min(1)
            .max(128)
            .regex(PROPERTY_PATH, "must be a dotted identifier path"),
        })
        .strict(),
      storeRef,
      paramRef,
      exprRef,
    ],
    expectedShapes(
      "{ literal: <path segment> }, { widget: <name>, property: <path> }, { store: <key> }, { param: <name> } or { expr: <tree> }",
    ),
  ),
);

const safePath = z
  .string()
  .min(1)
  .max(512)
  .refine((value) => {
    if (
      !value.startsWith("/") ||
      value.includes("://") ||
      value.includes("//") ||
      value.includes("?") ||
      value.includes("#") ||
      RAW_EXPRESSION.test(value)
    ) {
      return false;
    }

    const segments = value.slice(1).split("/");

    return (
      segments.length > 0 &&
      segments.every(
        (segment) =>
          segment !== "." && segment !== ".." && PATH_SEGMENT.test(segment),
      )
    );
  }, "must be an absolute path made of safe segments");

const header = z
  .union([
    z
      .object({
        key: z.literal("Accept"),
        value: z.enum(["application/json", "text/plain", "*/*"]),
      })
      .strict(),
    z
      .object({
        key: z.literal("Content-Type"),
        value: z.enum([
          "application/json",
          "application/x-www-form-urlencoded",
          "multipart/form-data",
        ]),
      })
      .strict(),
  ])
  .refine((value) => !RAW_EXPRESSION.test(value.value), "no template syntax");

const body = z
  .discriminatedUnion("type", [
    z
      .object({
        type: z.literal("json"),
        values: z.record(z.string().min(1).max(64).regex(FIELD_KEY), valueRef),
      })
      .strict(),
    z
      .object({
        type: z.literal("form"),
        fields: z.array(keyValueRef).min(1).max(50),
      })
      .strict(),
    z
      .object({
        type: z.literal("multipart"),
        fields: z.array(multipartField).min(1).max(50),
      })
      .strict(),
  ])
  .refine(
    (value) =>
      value.type !== "json" || Object.entries(value.values).length <= 50,
    "must contain at most 50 fields",
  );

export const restApiSpecSchema = z
  .object({
    name: actionName,
    applicationId: identifier,
    pageId: identifier,
    // Stored datasource only: callers cannot submit an inline base URL or config.
    datasourceId: identifier,
    method: z.enum(["GET", "POST", "PUT", "PATCH", "DELETE"]),
    path: safePath,
    // Optional dynamic path segments appended after `path` (e.g. path "/us" + a zip from an input widget ->
    // /us/{{ ZipInput.text }}). Each is a safe literal or a validated widget reference.
    pathParams: z.array(pathSegmentRef).max(8).optional(),
    queryParameters: z
      .array(keyValueRef)
      .max(20)
      .refine(
        (values) =>
          new Set(values.map(({ key }) => key)).size === values.length,
        "must not repeat query parameter keys",
      )
      .optional(),
    headers: z
      .array(header)
      .max(2)
      .refine(
        (values) =>
          new Set(values.map(({ key }) => key)).size === values.length,
        "must not repeat header keys",
      )
      .optional(),
    body: body.optional(),
  })
  .strict();

export type RestApiSpec = z.infer<typeof restApiSpecSchema>;
type ValueRef = z.infer<typeof valueRef>;
type PathSegmentRef = z.infer<typeof pathSegmentRef>;
type RestBody = z.infer<typeof body>;

// The tree of a store key or a computed value, or undefined for a literal or a widget reference.
function exprOf(value: ValueRef | PathSegmentRef): Expr | undefined {
  if ("expr" in value) return value.expr;

  if ("store" in value) return { store: value.store };

  return undefined;
}

// The bindings compileExpr wrote for one request. assertBodySafe checks every other binding against SAFE_BINDING.
// It skips these: their code holds braces and quotes, and bindingExprProblem already checked the tree.
type ComputedBindings = Set<string>;

function emitComputed(expr: Expr, computed: ComputedBindings): string {
  const binding = compileBindingExpr(expr);

  computed.add(binding);

  return binding;
}

function emitValue(value: ValueRef, computed: ComputedBindings): string {
  if ("literal" in value) {
    return JSON.stringify(value.literal);
  }

  const expr = exprOf(value);

  if (expr !== undefined) return emitComputed(expr, computed);

  if (!("widget" in value) && !("param" in value)) {
    throw new Error("unknown request value");
  }

  const binding =
    "param" in value
      ? `{{ this.params.${value.param} }}`
      : `{{ ${value.widget}.${value.property} }}`;

  if (!SAFE_BINDING.test(binding)) {
    throw new Error(`unsafe binding emitted: ${binding}`);
  }

  return binding;
}

// A single path segment: a literal (already a safe segment) or a widget reference compiled to a checked binding.
function emitPathSegment(
  segment: PathSegmentRef,
  computed: ComputedBindings,
): string {
  if ("literal" in segment) {
    return segment.literal;
  }

  const expr = exprOf(segment);

  if (expr !== undefined) return emitComputed(expr, computed);

  if (!("widget" in segment) && !("param" in segment)) {
    throw new Error("unknown path segment");
  }

  const binding =
    "param" in segment
      ? `{{ this.params.${segment.param} }}`
      : `{{ ${segment.widget}.${segment.property} }}`;

  if (!SAFE_BINDING.test(binding)) {
    throw new Error(`unsafe path binding emitted: ${binding}`);
  }

  return binding;
}

// Appends any dynamic segments after the static path: "/us" + [zip] -> "/us/{{ ZipInput.text }}".
function compilePath(spec: RestApiSpec, computed: ComputedBindings): string {
  const base = spec.path.endsWith("/") ? spec.path.slice(0, -1) : spec.path;
  const suffix = (spec.pathParams ?? [])
    .map((segment) => `/${emitPathSegment(segment, computed)}`)
    .join("");

  return `${base}${suffix}`;
}

function emitParameterValue(
  value: ValueRef,
  computed: ComputedBindings,
): string {
  return "literal" in value
    ? value.literal === null
      ? "null"
      : String(value.literal)
    : emitValue(value, computed);
}

function compileBody(
  body: RestBody | undefined,
  computed: ComputedBindings,
): Pick<CompiledRestApi, "body" | "bodyFormData" | "apiContentType"> {
  if (!body) {
    return { body: "", bodyFormData: [], apiContentType: "none" };
  }

  if (body.type === "form") {
    return {
      body: "",
      bodyFormData: body.fields.map(({ key, value }) => ({
        key,
        value: emitParameterValue(value, computed),
      })),
      apiContentType: "application/x-www-form-urlencoded",
    };
  }

  if (body.type === "multipart") {
    return {
      body: "",
      bodyFormData: body.fields.map(({ key, type, value }) => ({
        key,
        value: emitParameterValue(value, computed),
        type: MULTIPART_TYPES[type],
      })),
      apiContentType: "multipart/form-data",
    };
  }

  const entries = Object.entries(body.values).map(
    ([key, value]) => `${JSON.stringify(key)}:${emitValue(value, computed)}`,
  );

  return {
    body: `{${entries.join(",")}}`,
    bodyFormData: [],
    apiContentType: "application/json",
  };
}

function assertBodySafe(text: string, computed: ComputedBindings): void {
  if (Buffer.byteLength(text, "utf8") > MAX_BODY_BYTES) {
    throw new Error("compiled REST body exceeds the size limit");
  }

  // Take out the bindings compileExpr wrote, then check what is left as before. A literal cannot hold `{{`, so
  // no caller text can match one of these bindings.
  let body = text;

  for (const binding of computed) {
    body = body.split(binding).join("null");
  }

  if (/\$\{|`/.test(body)) {
    throw new Error("compiled REST body contains forbidden template syntax");
  }

  const openings = (body.match(/\{\{/g) ?? []).length;
  const closings = (body.match(/\}\}/g) ?? []).length;
  const bindings = body.match(/\{\{ [^}]* \}\}/g) ?? [];

  if (
    openings !== closings ||
    openings !== bindings.length ||
    !bindings.every((binding) => SAFE_BINDING.test(binding))
  ) {
    throw new Error("compiled REST body contains an unsafe binding");
  }
}

// Adds the Content-Type header that matches the body, unless the caller supplied one.
//
// The REST plugin takes the type of the request from this header, not from `apiContentType`. Without the header:
// - a JSON body goes out with no type, and an API that needs the type cannot read the body.
// - a form body is not sent as form fields.
function withContentType(
  headers: CompiledRestApi["headers"],
  apiContentType: CompiledRestApi["apiContentType"],
): CompiledRestApi["headers"] {
  if (
    apiContentType === "none" ||
    headers.some(({ key }) => key === "Content-Type")
  ) {
    return headers;
  }

  return [...headers, { key: "Content-Type", value: apiContentType }];
}

export interface CompiledRestApi {
  path: string;
  queryParameters: { key: string; value: string }[];
  headers: { key: "Accept" | "Content-Type"; value: string }[];
  body: string;
  // `type` is set on the fields of a multipart body only.
  bodyFormData: { key: string; value: string; type?: string }[];
  apiContentType:
    | "none"
    | "application/json"
    | "application/x-www-form-urlencoded"
    | "multipart/form-data";
}

// Emits the only dynamic syntax accepted by REST actions. Values supplied by callers are either serialized literals
// or a validated widget reference; raw Appsmith bindings are never passed through.
export function compileRestApi(spec: RestApiSpec): CompiledRestApi {
  if (spec.body && spec.method === "GET") {
    throw new Error("GET requests cannot include a body");
  }

  const computed: ComputedBindings = new Set();
  const compiledBody = compileBody(spec.body, computed);

  assertBodySafe(compiledBody.body, computed);
  compiledBody.bodyFormData.forEach((field) =>
    assertBodySafe(field.value, computed),
  );

  const path = compilePath(spec, computed);
  const queryParameters = (spec.queryParameters ?? []).map(
    ({ key, value }) => ({ key, value: emitParameterValue(value, computed) }),
  );

  // A computed value can be long. The path and each query parameter get the size limit of the body.
  for (const text of [path, ...queryParameters.map(({ value }) => value)]) {
    if (Buffer.byteLength(text, "utf8") > MAX_BODY_BYTES) {
      throw new Error(
        "a compiled path or query parameter exceeds the size limit",
      );
    }
  }

  return {
    path,
    queryParameters,
    headers: withContentType(spec.headers ?? [], compiledBody.apiContentType),
    ...compiledBody,
  };
}

function requestValues(spec: RestApiSpec): (ValueRef | PathSegmentRef)[] {
  return [
    ...(spec.pathParams ?? []),
    ...(spec.queryParameters ?? []).map(({ value }) => value),
    ...(spec.body?.type === "json" ? Object.values(spec.body.values) : []),
    ...(spec.body?.type === "form" || spec.body?.type === "multipart"
      ? spec.body.fields.map(({ value }) => value)
      : []),
  ];
}

// The queries whose data the computed values of a request read. The tool checks each name against the page.
export function restApiQueryReads(spec: RestApiSpec): string[] {
  const names = new Set<string>();

  for (const value of requestValues(spec)) {
    const expr = exprOf(value);

    if (expr !== undefined) {
      for (const name of bindingExprQueries(expr)) names.add(name);
    }
  }

  return [...names];
}

// The names a request reads as a widget: a `{ widget, property }` value, and each `widget` or `table` leaf of a
// computed value. The compiler writes `<name>.<property>` for them and does not know what the name belongs to.
// It can be a query or a JS object, so the tool checks these names as well.
export function restApiEntityReads(spec: RestApiSpec): string[] {
  const names = new Set<string>();

  for (const value of requestValues(spec)) {
    const expr = exprOf(value);

    if (expr !== undefined) {
      for (const read of bindingExprReads(expr)) names.add(read.widget);
    } else if ("widget" in value) {
      names.add(value.widget);
    }
  }

  return [...names];
}

// The config get_action shows for a REST API the MCP wrote. Headers are only Accept and Content-Type (see
// CompiledRestApi), so nothing here holds a credential.
export interface McpRestConfig {
  httpMethod: string;
  path: string;
  headers: { key: string; value: string }[];
  queryParameters: { key: string; value: string }[];
  body: string;
  bodyFormData: { key: string; value: string; type?: string }[];
  apiContentType: string;
}

// A REST API the MCP wrote carries this formData key. Its value holds the sha256 of the config below, so get_action
// can show a config the MCP wrote and hide one edited afterwards, which may now hold a secret. The REST plugin reads
// only apiContentType from formData, so the key never reaches the remote API. Like the SQL marker, the hash is not
// keyed: a user who can edit the action could write a valid one, which only shows the agent what that user can read.
const MCP_REST_MARKER_KEY = "mcpAuthored";
const MCP_REST_MARKER = /^v1 sha256=([0-9a-f]{64})$/;

function textOf(value: unknown): string {
  return typeof value === "string" ? value : "";
}

function propertiesOf(value: unknown): { key: string; value: string }[] {
  if (!Array.isArray(value)) return [];

  return value
    .filter((entry) => entry !== null && typeof entry === "object")
    .map((entry) => ({
      key: textOf((entry as { key?: unknown }).key),
      value: textOf((entry as { value?: unknown }).value),
    }));
}

// The fields of a body. A field of a multipart body also keeps its type, which changes how the field is sent. A
// field with no type reads as before, so the marker of a form body written earlier stays valid.
function typedPropertiesOf(
  value: unknown,
): { key: string; value: string; type?: string }[] {
  if (!Array.isArray(value)) return [];

  return value
    .filter((entry) => entry !== null && typeof entry === "object")
    .map((entry) => {
      const type = textOf((entry as { type?: unknown }).type);

      return {
        key: textOf((entry as { key?: unknown }).key),
        value: textOf((entry as { value?: unknown }).value),
        ...(type === "" ? {} : { type }),
      };
    });
}

// The config as stored, reduced to the fields the compiler writes. The server may add fields to each key/value row
// or leave out empty lists, so each row keeps only key and value, and a missing list or text reads as empty.
function restConfigOf(actionConfiguration: unknown): McpRestConfig {
  const config = (actionConfiguration ?? {}) as Record<string, unknown>;
  const formData = (config.formData ?? {}) as Record<string, unknown>;

  return {
    httpMethod: textOf(config.httpMethod),
    path: textOf(config.path),
    headers: propertiesOf(config.headers),
    queryParameters: propertiesOf(config.queryParameters),
    body: textOf(config.body),
    bodyFormData: typedPropertiesOf(config.bodyFormData),
    apiContentType: textOf(formData.apiContentType),
  };
}

// The stored fields that change how the request is sent but are not returned, each read with the server's default
// when missing. The digest covers them, so an edit to any of them also hides the config.
function requestBehaviorOf(
  actionConfiguration: unknown,
): Record<string, unknown> {
  const config = (actionConfiguration ?? {}) as Record<string, unknown>;
  const templates = Array.isArray(config.pluginSpecifiedTemplates)
    ? config.pluginSpecifiedTemplates
    : [];

  return {
    httpVersion: textOf(config.httpVersion) || "HTTP11",
    encodeParamsToggle: config.encodeParamsToggle !== false,
    // The server returns 10000 for a missing or non-positive timeout (ActionConfiguration.getTimeoutInMillisecond).
    timeoutInMillisecond:
      typeof config.timeoutInMillisecond === "number" &&
      config.timeoutInMillisecond > 0
        ? config.timeoutInMillisecond
        : 10000,
    paginationType: textOf(config.paginationType) || "NONE",
    next: textOf(config.next),
    prev: textOf(config.prev),
    routeParameters: propertiesOf(config.routeParameters),
    autoGeneratedHeaders: propertiesOf(config.autoGeneratedHeaders),
    pluginSpecifiedTemplates: templates.map((entry) => {
      const value = (entry as { value?: unknown } | null)?.value;

      return typeof value === "boolean" || typeof value === "string"
        ? value
        : null;
    }),
  };
}

function restConfigDigest(actionConfiguration: unknown): string {
  return createHash("sha256")
    .update(
      canonicalStableSerialize({
        config: restConfigOf(actionConfiguration),
        behavior: requestBehaviorOf(actionConfiguration),
      }),
      "utf8",
    )
    .digest("hex");
}

// The config of a stored REST API the MCP wrote, or undefined when it has no marker or was changed after the MCP
// wrote it.
export function mcpAuthoredRestConfig(
  actionConfiguration: unknown,
): McpRestConfig | undefined {
  const formData = ((actionConfiguration ?? {}) as { formData?: unknown })
    .formData as Record<string, unknown> | undefined;
  const match = MCP_REST_MARKER.exec(textOf(formData?.[MCP_REST_MARKER_KEY]));

  if (!match) return undefined;

  const config = restConfigOf(actionConfiguration);

  return restConfigDigest(actionConfiguration) === match[1]
    ? config
    : undefined;
}

// --- The request of a REST API, in the form the tools take -----------------------------------------------------
//
// get_action returns the compiled config of a REST API the MCP wrote. A computed value in it is JavaScript, which
// an agent cannot send back. So the request part of the spec is stored with the action, and get_action returns it.
// - It is stored as base64url text of JSON, under its own formData key. The text holds no brace, quote or
//   backslash, so nothing evaluates it or rewrites it. The REST plugin does not read the key.
// - It is not trusted when read. It is returned only when the config has a valid marker, the text parses as a
//   request of the schema, and compiling it again gives exactly the stored config.
const MCP_REST_REQUEST_KEY = "mcpRequest";
const MAX_REQUEST_TEXT = 24 * 1024;

const restRequestSchema = restApiSpecSchema.omit({
  name: true,
  applicationId: true,
  pageId: true,
  datasourceId: true,
});

export type RestRequest = Pick<
  RestApiSpec,
  "method" | "path" | "pathParams" | "queryParameters" | "headers" | "body"
>;

function encodeRequest(spec: RestApiSpec): string | undefined {
  const request: RestRequest = {
    method: spec.method,
    path: spec.path,
    ...(spec.pathParams ? { pathParams: spec.pathParams } : {}),
    ...(spec.queryParameters ? { queryParameters: spec.queryParameters } : {}),
    ...(spec.headers ? { headers: spec.headers } : {}),
    ...(spec.body ? { body: spec.body } : {}),
  };
  const text = Buffer.from(JSON.stringify(request), "utf8").toString(
    "base64url",
  );

  // A request too long to keep is left out. get_action then returns the compiled config only.
  return text.length > MAX_REQUEST_TEXT ? undefined : text;
}

// The request of a stored REST API the MCP wrote, as create_rest_api and update_action take it. Undefined when
// the action has no valid marker, no stored request, or a stored request that does not compile to the config.
export function mcpRestRequest(
  actionConfiguration: unknown,
): RestRequest | undefined {
  const config = mcpAuthoredRestConfig(actionConfiguration);

  if (config === undefined) return undefined;

  const formData = ((actionConfiguration ?? {}) as { formData?: unknown })
    .formData as Record<string, unknown> | undefined;
  const text = textOf(formData?.[MCP_REST_REQUEST_KEY]);

  if (text === "" || text.length > MAX_REQUEST_TEXT) return undefined;

  try {
    const parsed = restRequestSchema.safeParse(
      JSON.parse(Buffer.from(text, "base64url").toString("utf8")),
    );

    if (!parsed.success) return undefined;

    const request = parsed.data as RestRequest;
    const compiled = compileRestApi({
      ...request,
      name: "check",
      applicationId: "check",
      pageId: "check",
      datasourceId: "check",
    } as RestApiSpec);
    const same =
      config.httpMethod === request.method &&
      canonicalStableSerialize({
        path: compiled.path,
        headers: compiled.headers,
        queryParameters: compiled.queryParameters,
        body: compiled.body,
        bodyFormData: compiled.bodyFormData,
        apiContentType: compiled.apiContentType,
      }) ===
        canonicalStableSerialize({
          path: config.path,
          headers: config.headers,
          queryParameters: config.queryParameters,
          body: config.body,
          bodyFormData: config.bodyFormData,
          apiContentType: config.apiContentType,
        });

    return same ? request : undefined;
  } catch {
    return undefined;
  }
}

// A patch that sets the timeout of a REST config. The marker digest covers the timeout. So when the MCP wrote the
// config and nobody edited it since, the patch also carries a new marker. Without one, get_action would stop
// returning the config. A config with no valid marker gets the timeout only.
export function restTimeoutPatch(
  actionConfiguration: unknown,
  timeoutMs: number,
): Record<string, unknown> {
  if (mcpAuthoredRestConfig(actionConfiguration) === undefined) {
    return { timeoutInMillisecond: timeoutMs };
  }

  const next: Record<string, unknown> = {
    ...(actionConfiguration as Record<string, unknown>),
    timeoutInMillisecond: timeoutMs,
  };

  return {
    timeoutInMillisecond: timeoutMs,
    formData: {
      ...((next.formData ?? {}) as Record<string, unknown>),
      [MCP_REST_MARKER_KEY]: `v1 sha256=${restConfigDigest(next)}`,
    },
  };
}

// Builds the REST ActionDTO accepted by POST /api/v1/actions. The datasource remains an embedded identifier; its
// configuration, including the base URL and authentication, stays server-side in the stored datasource.
//
// With `keepRequest`, the request of the spec is stored next to the marker, so get_action can return it in the
// form the tools take (see mcpRestRequest).
export function buildRestActionDto(
  spec: RestApiSpec,
  compiled: CompiledRestApi,
  timeoutMs?: number,
  options: { keepRequest?: boolean } = {},
): Record<string, unknown> {
  const actionConfiguration: Record<string, unknown> = {
    path: compiled.path,
    httpMethod: spec.method,
    httpVersion: "HTTP11",
    encodeParamsToggle: true,
    headers: compiled.headers,
    queryParameters: compiled.queryParameters,
    body: compiled.body,
    bodyFormData: compiled.bodyFormData,
    formData: { apiContentType: compiled.apiContentType },
    pluginSpecifiedTemplates: [{ value: true }],
    // The marker digest below covers the timeout, so it is set before the digest is taken.
    ...(timeoutMs === undefined ? {} : { timeoutInMillisecond: timeoutMs }),
  };

  const request = options.keepRequest ? encodeRequest(spec) : undefined;

  actionConfiguration.formData = {
    apiContentType: compiled.apiContentType,
    [MCP_REST_MARKER_KEY]: `v1 sha256=${restConfigDigest(actionConfiguration)}`,
    ...(request === undefined ? {} : { [MCP_REST_REQUEST_KEY]: request }),
  };

  return {
    name: spec.name,
    pageId: spec.pageId,
    datasource: { id: spec.datasourceId },
    // A GET is a data fetch: run it on page load so a bound widget populates without a manual trigger. Mutating
    // methods (POST/PUT/PATCH/DELETE) are user-triggered, so they stay manual.
    executeOnLoad: spec.method === "GET",
    actionConfiguration,
  };
}
