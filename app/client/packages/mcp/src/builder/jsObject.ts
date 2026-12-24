import { createHash } from "node:crypto";
import { z } from "zod";
import {
  compileExpr,
  compileSteps,
  compileStepsBlock,
  stripOuterParens,
  withReadableExpressions,
  type Expr,
  type ExprContext,
  exprSchema,
  identifier,
  JS_IDENTIFIER_SOURCE,
  exceedsJsonDepth,
  literalSchema,
  localName,
  MAX_DEFINITION_JSON_DEPTH,
  memberName,
  PARAMS_MAX,
  RAW_EXPRESSION,
  type Step,
  stepSchema,
  STEPS_MAX,
  stepsProblem,
  USER_FIELDS,
  validateExpr,
  CALL_DEPTH_MEMBER,
} from "./jsExpr.js";
import { HOST_NAMES, storedId } from "./schema.js";

export { JS_IDENTIFIER_SOURCE } from "./jsExpr.js";

const IDENTIFIER = new RegExp(`^${JS_IDENTIFIER_SOURCE}$`);
const REVISION = /^[a-f0-9]{64}$/;

// Stored IDs use the shared `storedId` schema — see schema.ts for why the charset is the security property here.
const entityId = storedId;
const revision = z.string().regex(REVISION, "must be a SHA-256 revision token");
// The object's name is emitted bare in event bindings (`Name.fn(...)`), so a host global can never be one.
const collectionName = z
  .string()
  .min(1)
  .max(64)
  .regex(IDENTIFIER, "must be a plain identifier")
  .refine(
    (name) => !HOST_NAMES.has(name),
    "is a host global, not a JS object name",
  );

// The ONE identifier grammar for JS-object names and function names. events.ts (`call`) and app.ts (the
// body-shape scan) reuse these exports, so a function that can be created can always be referenced. Function
// names are object-literal keys, so prototype names are refused (memberName); params use the shared jsExpr
// reserved list (localName) so `class` / `eval` can never reach `async function (<param>)`.
export const jsFunctionName = memberName;
export const jsCollectionName = collectionName;

// A constant is JSON: a literal, or lists and objects of literals. It is written into the object with
// JSON.stringify.
// - A key "__proto__" is refused: in an object literal it would set the prototype.
// - Text and keys hold no binding syntax, as in literalSchema.
// - Depth and size are bounded, because the value is stored in the body and in the definition marker.
export const CONSTANT_MAX_DEPTH = 8;
export const CONSTANT_MAX_JSON_CHARS = 16 * 1024;
type ConstantValue =
  | z.infer<typeof literalSchema>
  | ConstantValue[]
  | { [key: string]: ConstantValue };

function constantProblem(value: unknown, depth = 1): string | undefined {
  if (value === null || typeof value !== "object") return undefined;

  if (depth > CONSTANT_MAX_DEPTH) {
    return `nests deeper than ${CONSTANT_MAX_DEPTH}`;
  }

  const entries: [string, unknown][] = Array.isArray(value)
    ? value.map((entry, index) => [String(index), entry])
    : Object.entries(value);

  for (const [key, entry] of entries) {
    if (key === "__proto__") return 'has the key "__proto__"';

    if (key.length > 64 || RAW_EXPRESSION.test(key)) {
      return "has a key that is too long or holds template syntax";
    }

    if (
      entry !== null &&
      typeof entry !== "object" &&
      !literalSchema.safeParse(entry).success
    ) {
      return "holds a value that is not a JSON literal, or text with template syntax";
    }

    const problem = constantProblem(entry, depth + 1);

    if (problem) return problem;
  }

  return undefined;
}

// z.custom passes the value through as it is. A zod record would copy it key by key, and a "__proto__" key would
// be lost in the copy without an error.
const constantValue: z.ZodType<ConstantValue> = z
  .custom<ConstantValue>((value) => value !== undefined)
  .superRefine((value, context) => {
    // The depth is checked before JSON.stringify, which would overflow on a very deep value.
    const problem =
      (value !== null &&
      typeof value !== "object" &&
      !literalSchema.safeParse(value).success
        ? "is not a JSON literal, or is text with template syntax"
        : undefined) ??
      constantProblem(value) ??
      (JSON.stringify(value).length > CONSTANT_MAX_JSON_CHARS
        ? `is larger than ${CONSTANT_MAX_JSON_CHARS} characters of JSON`
        : undefined);

    if (problem) {
      context.addIssue({
        code: z.ZodIssueCode.custom,
        message: `a constant ${problem}`,
      });
    }
  });

// A constant as source text. A literal is written with JSON.stringify, as before. A list or an object is written
// with a space inside its brackets, so two braces never touch: `}}` would read as binding syntax.
function renderConstant(value: ConstantValue): string {
  if (value === null || typeof value !== "object") return JSON.stringify(value);

  if (Array.isArray(value)) {
    return value.length === 0
      ? "[]"
      : `[ ${value.map(renderConstant).join(", ")} ]`;
  }

  const entries = Object.entries(value);

  return entries.length === 0
    ? "{}"
    : `{ ${entries.map(([key, entry]) => `${JSON.stringify(key)}: ${renderConstant(entry)}`).join(", ")} }`;
}

const constants = z
  .record(memberName, constantValue)
  .refine(
    (value) => Object.keys(value).length <= 50,
    "must contain at most 50 constants",
  );

// A function: optional parameters, an ordered list of statements from the closed jsExpr grammar, and an optional
// return expression. `run` (a fixed list of query calls) and a literal-record `returns` are the original grammar and
// stay accepted so existing agents keep working; they compile to the same text they always did.
const functionSpecSchema = z
  .object({
    name: memberName,
    params: z.array(localName).max(PARAMS_MAX).optional(),
    run: z
      .array(
        z
          .object({
            query: identifier.refine(
              (name) => !HOST_NAMES.has(name),
              "is a host global, not a query name",
            ),
          })
          .strict(),
      )
      .max(20)
      .optional(),
    steps: z.array(stepSchema).max(STEPS_MAX).optional(),
    returns: z
      .union([exprSchema, z.record(memberName, literalSchema)])
      .optional(),
  })
  .strict()
  .refine(
    ({ params }) => new Set(params ?? []).size === (params ?? []).length,
    { path: ["params"], message: "parameter names must be unique" },
  );

export type FunctionSpec = z.infer<typeof functionSpecSchema>;

const functions = z.array(functionSpecSchema).min(1).max(50);

// Everything that describes the object's code: constants + functions. This is what the compiler consumes and what
// it embeds (encoded) in the emitted body so the object can be recognised and read back as a definition.
export const jsObjectDefinitionSchema = z
  .object({ constants: constants.optional(), functions })
  .strict()
  .superRefine((definition, ctx) => {
    if (
      new Set(definition.functions.map(({ name }) => name)).size !==
      definition.functions.length
    ) {
      ctx.addIssue({
        code: z.ZodIssueCode.custom,
        path: ["functions"],
        message: "function names must be unique",
      });
    }

    const constantNames = new Set(Object.keys(definition.constants ?? {}));
    const functionNames = new Set(definition.functions.map(({ name }) => name));

    // The compiler's own call-depth counter member may not be shadowed by a constant or a function.
    if (
      constantNames.has(CALL_DEPTH_MEMBER) ||
      functionNames.has(CALL_DEPTH_MEMBER)
    ) {
      ctx.addIssue({
        code: z.ZodIssueCode.custom,
        path: ["functions"],
        message: `"${CALL_DEPTH_MEMBER}" is reserved for the compiler's call-depth guard`,
      });
    }

    definition.functions.forEach((fn, index) => {
      const problem = functionProblem(fn, constantNames, functionNames);

      if (problem) {
        ctx.addIssue({
          code: z.ZodIssueCode.custom,
          path: ["functions", index],
          message: `${fn.name}: ${problem}`,
        });
      }
    });
  });

export type JsObjectDefinition = z.infer<typeof jsObjectDefinitionSchema>;

function isLegacyReturns(
  returns: FunctionSpec["returns"],
): returns is Record<string, z.infer<typeof literalSchema>> {
  if (
    returns === null ||
    typeof returns !== "object" ||
    Array.isArray(returns)
  ) {
    return false;
  }

  // An Expr node is a single-purpose strict object; a legacy record is any other plain object of literals.
  const keys = Object.keys(returns);
  const exprKeys = [
    "param",
    "var",
    "item",
    "widget",
    "query",
    "constant",
    "store",
    "op",
    "fn",
    "if",
    "object",
    "array",
    // Leaves added after the legacy record shape: a `{ table, column }` read (M3) and a `{ call }` (M4). Without
    // them here a `returns: { call: "helper" }` compiled to the literal record `{ call: "helper" }`.
    "table",
    "call",
  ];

  if (keys.some((key) => exprKeys.includes(key))) return false;

  // `{ errorStatus: true }` is the error-status leaf. It is valid only inside onError, so here it is refused by
  // the expression check. Any other record with that key is still a literal record, as before.
  if (
    keys.length === 1 &&
    keys[0] === "errorStatus" &&
    (returns as Record<string, unknown>).errorStatus === true
  ) {
    return false;
  }

  // The `{ user }` leaf (APP-16381) is recognised only in its exact shape, so an older literal record that merely
  // has a `user` key still compiles as before and keeps its marker.
  if (
    keys.length === 1 &&
    keys[0] === "user" &&
    (USER_FIELDS as readonly unknown[]).includes(
      (returns as Record<string, unknown>).user,
    )
  ) {
    return false;
  }

  return Object.values(returns).every(
    (value) =>
      value === null || ["string", "number", "boolean"].includes(typeof value),
  );
}

// Scoping/arity/bounds validation for one function; the schema alone cannot see across statements.
function functionProblem(
  fn: FunctionSpec,
  constantNames: Set<string>,
  functionNames: Set<string>,
): string | undefined {
  const params = new Set(fn.params ?? []);
  const ctx: ExprContext = {
    params,
    vars: new Set(),
    constants: constantNames,
    functions: functionNames,
    self: fn.name,
    allowItem: false,
  };
  const declared = new Set<string>();

  if (fn.steps) {
    const problem = stepsProblem(fn.steps, ctx, 1, { count: 0 }, declared);

    if (problem) return problem;
  }

  if (fn.returns !== undefined && !isLegacyReturns(fn.returns)) {
    return validateExpr(fn.returns as Expr, { ...ctx, vars: declared });
  }

  return undefined;
}

const definitionFields = {
  constants: constants.optional(),
  functions,
};

const createFields = {
  applicationId: entityId,
  pageId: entityId,
  workspaceId: entityId,
  pluginId: entityId,
  revision,
  name: collectionName,
};

function attachDefinitionIssues(
  spec: {
    constants?: JsObjectDefinition["constants"];
    functions?: FunctionSpec[];
  },
  ctx: z.RefinementCtx,
): void {
  if (spec.functions === undefined) return;

  const parsed = jsObjectDefinitionSchema.safeParse({
    constants: spec.constants,
    functions: spec.functions,
  });

  if (!parsed.success) {
    for (const issue of parsed.error.issues) ctx.addIssue(issue);
  }
}

export const createJsObjectSpecSchema = z
  .object({
    ...createFields,
    ...definitionFields,
  })
  .strict()
  .superRefine(attachDefinitionIssues);

export const updateJsObjectSpecSchema = z
  .object({
    applicationId: entityId,
    collectionId: entityId,
    revision,
    name: collectionName.optional(),
    constants: constants.optional(),
    functions: z.array(functionSpecSchema).min(1).max(50).optional(),
  })
  .strict()
  .superRefine((spec, context) => {
    if (
      spec.name === undefined &&
      spec.constants === undefined &&
      spec.functions === undefined
    ) {
      context.addIssue({
        code: z.ZodIssueCode.custom,
        message: "must update a name or declarative JS-object definition",
      });
    }

    if (spec.constants !== undefined && spec.functions === undefined) {
      context.addIssue({
        code: z.ZodIssueCode.custom,
        path: ["functions"],
        message: "must provide a complete function definition with constants",
      });
    }

    attachDefinitionIssues(spec, context);
  });

export const deleteJsObjectSpecSchema = z
  .object({
    applicationId: entityId,
    collectionId: entityId,
    revision,
  })
  .strict();

export type CreateJsObjectSpec = z.infer<typeof createJsObjectSpecSchema>;
export type UpdateJsObjectSpec = z.infer<typeof updateJsObjectSpecSchema>;
export type DeleteJsObjectSpec = z.infer<typeof deleteJsObjectSpecSchema>;

// One JSAction per compiled function — the shape the Appsmith web client sends (JSPaneUtils
// createDummyJSCollectionActions): the server creates a NewAction per entry so the function is listed, runnable
// and settable in the editor. Without these, a collection carries a body that declares functions the editor
// cannot see. `actionConfiguration.body` is the compiler-emitted function source, never caller text.
export interface JsActionDto extends Record<string, unknown> {
  id?: string;
  name: string;
  workspaceId?: string;
  runBehaviour: string;
  confirmBeforeExecute?: boolean;
  clientSideExecution: true;
  actionConfiguration: {
    body: string;
    timeoutInMillisecond: 0;
    jsArguments: { name: string; value: "" }[];
  };
}

export interface ActionCollectionDto extends Record<string, unknown> {
  name?: string;
  pageId?: string;
  applicationId?: string;
  workspaceId?: string;
  pluginId?: string;
  pluginType: "JS";
  body?: string;
  variables?: [];
  actions?: JsActionDto[];
}

export interface ActionCollectionMutationRequest {
  applicationId: string;
  revision: string;
  method: "POST" | "PATCH";
  path: string;
  body: Record<string, unknown>;
  // PATCH only: the compiled body to write through `PUT /collections/actions/{id}/body` BEFORE the PATCH. The server
  // nulls `body` on the PATCH route ("a different endpoint updates the body"), so an update that only PATCHed never
  // changed the code — the bug behind "update_js_object leaves the functions as they were".
  jsBody?: string;
  destructive: false;
}

// The subset of an existing collection the update builder needs to diff functions by name: each JSAction's id and
// name. Everything else on the collection is ignored.
export interface ExistingJsObject {
  actions?: {
    id?: unknown;
    name?: unknown;
    runBehaviour?: unknown;
    confirmBeforeExecute?: unknown;
  }[];
}

export interface DeleteJsObjectRequest {
  applicationId: string;
  collectionId: string;
  revision: string;
  method: "DELETE";
  path: string;
  destructive: true;
  confirmation: {
    operation: "delete_js_object";
    entityKey: string;
  };
}

function renderObject(entries: Record<string, ConstantValue>): string {
  return Object.entries(entries)
    .map(([key, value]) => `${key}: ${renderConstant(value)}`)
    .join(", ");
}

// The function's source without its name — the same text goes into the collection body (as `name: <source>`) and
// into the per-function JSAction's actionConfiguration.body, so the editor's per-function view matches the object.
function renderFunctionSource(spec: FunctionSpec): string {
  const statements = (spec.run ?? []).map(
    ({ query }) => `await ${query}.run();`,
  );

  if (spec.steps) statements.push(...compileSteps(spec.steps as Step[]));

  if (spec.returns !== undefined) {
    statements.push(
      isLegacyReturns(spec.returns)
        ? `return { ${renderObject(spec.returns)} };`
        : `return ${compileExpr(spec.returns as Expr)};`,
    );
  }

  const params = (spec.params ?? []).join(", ");

  // A function EXPRESSION, never an arrow: the eval worker resolves each member from its source and invokes it with
  // `.apply(THIS_CONTEXT, args)` (evaluate.ts), so `this.<constant>` only resolves when `this` is bound at call time.
  // An arrow would freeze `this` at resolution time. This is also the JSAction body shape the web editor sends
  // (`async function () {}` in JSPaneUtils).
  return `async function (${params}) { ${statements.join(" ")} }`;
}

function renderFunction(spec: FunctionSpec): string {
  return `${spec.name}: ${renderFunctionSource(spec)}`;
}

// The readable layout of renderFunctionSource: the same statements, one per line. The function sits one tab deep in
// the object, so its statements are two tabs deep and its closing brace one tab deep. The JSAction body uses exactly
// this text too, as the editor does (it keeps each function's text as written in the object).
function renderReadableFunctionSource(spec: FunctionSpec): string {
  return withReadableExpressions(() => readableFunctionSource(spec));
}

function readableFunctionSource(spec: FunctionSpec): string {
  const indent = "\t\t";
  const statements = (spec.run ?? []).map(
    ({ query }) => `${indent}await ${query}.run();`,
  );

  if (spec.steps) {
    statements.push(...compileStepsBlock(spec.steps as Step[], indent));
  }

  if (spec.returns !== undefined) {
    statements.push(
      isLegacyReturns(spec.returns)
        ? `${indent}return { ${renderObject(spec.returns)} };`
        : `${indent}return ${stripOuterParens(compileExpr(spec.returns as Expr))};`,
    );
  }

  const params = (spec.params ?? []).join(", ");

  // A function expression, never an arrow (see renderFunctionSource).
  return statements.length === 0
    ? `async function (${params}) {\n\t}`
    : `async function (${params}) {\n${statements.join("\n")}\n\t}`;
}

// Which layout the compiler writes:
// - readable: one statement per line, indented, with no definition marker. The caller must keep the definition
//   somewhere else (the governance store; see rememberJsDefinition), or the object reads back as editor-authored.
// - the default (one line plus the base64 definition marker) is the original layout. Bodies written in it stay
//   recognisable from the body alone, which callers without a definition store (EE workflows) rely on.
export interface JsCompileOptions {
  readable?: boolean;
}

function toJsActionDto(
  spec: FunctionSpec,
  workspaceId?: string,
  options: JsCompileOptions = {},
): JsActionDto {
  const source = options.readable
    ? renderReadableFunctionSource(spec)
    : renderFunctionSource(spec);

  if (RAW_EXPRESSION.test(source)) {
    throw new Error("compiled JS function contains forbidden template syntax");
  }

  return {
    name: spec.name,
    ...(workspaceId !== undefined ? { workspaceId } : {}),
    runBehaviour: "MANUAL",
    clientSideExecution: true,
    actionConfiguration: {
      body: source,
      timeoutInMillisecond: 0,
      jsArguments: (spec.params ?? []).map((name) => ({ name, value: "" })),
    },
  };
}

// The code part of the body: everything the object's JavaScript is. Kept separate from the definition marker so
// the classifier can recompile a decoded definition and compare it against exactly this text.
export function compileJsObjectCode(definition: JsObjectDefinition): string {
  const constantsSource = definition.constants
    ? renderObject(definition.constants)
    : "";
  const functionsSource = definition.functions.map(renderFunction).join(", ");
  const source = `export default { ${[constantsSource, functionsSource].filter(Boolean).join(", ")} };`;

  if (RAW_EXPRESSION.test(source)) {
    throw new Error("compiled JS object contains forbidden template syntax");
  }

  return source;
}

// The readable layout of the whole object: one member per line, a blank line before each function, a trailing
// comma after every member (as the editor's own template writes them).
export function formatJsObjectCode(definition: JsObjectDefinition): string {
  const members = [
    ...Object.entries(definition.constants ?? {}).map(
      ([key, value]) => `\t${key}: ${renderConstant(value)},`,
    ),
    ...definition.functions.map(
      (fn) => `\n\t${fn.name}: ${renderReadableFunctionSource(fn)},`,
    ),
  ];
  const source = `export default {\n${members.join("\n").replace(/^\n/, "")}\n};\n`;

  if (RAW_EXPRESSION.test(source)) {
    throw new Error("compiled JS object contains forbidden template syntax");
  }

  return source;
}

// The definition is embedded after the code as a base64 JSON block comment. Base64 cannot contain `*/`, `{{`,
// backticks or line separators, so the marker can neither end the comment early nor become a binding. It lets
// read_js_object hand the definition back (so an agent edits functions structurally instead of guessing at
// source) and lets isCompilerAuthoredJsBody recognise the object EXACTLY: the decoded definition must recompile
// to the code part byte for byte.
//
// The marker is located with lastIndexOf / endsWith — never a regex over the whole body — because a 256 KB body of
// whitespace made the earlier `\s*…$` pattern take ~37 s and read_js_object classifies EVERY collection in the app
// [COUNCIL: APP-16052 M2 security, availability].
//
// The payload carries `v`: the compiler's output text is the recognition contract, so when a template changes,
// bump SPEC_VERSION and add an upgrade path for older markers instead of silently demoting every object.
const SPEC_VERSION = 2;
const MARKER_PREFIX = " /* mcp-spec:";
const MARKER_SUFFIX = " */";
const BASE64 = /^[A-Za-z0-9+/=]+$/;

// Every `{ call: { object, function } }` a definition makes into ANOTHER JS object. The schema validates the
// shape; the tool handlers check each pair exists in the application (the same check wire_event's `call` does)
// before writing, so a definition can never emit a call to something that is not there.
export function crossObjectCalls(
  definition: JsObjectDefinition,
): { object: string; function: string }[] {
  const found = new Map<string, { object: string; function: string }>();
  const stack: unknown[] = [definition.functions];

  while (stack.length > 0) {
    const node = stack.pop();

    if (node === null || typeof node !== "object") continue;

    if (!Array.isArray(node) && "call" in node) {
      const call = (node as { call: unknown }).call;

      if (call !== null && typeof call === "object") {
        const ref = call as { object: string; function: string };

        // An object/with key that merely happens to be named `call` (its value is then an Expr, not a target)
        // is skipped; a real cross-object target always carries two strings.
        if (
          typeof ref.object === "string" &&
          typeof ref.function === "string"
        ) {
          found.set(`${ref.object}.${ref.function}`, ref);
        }
      }
    }

    stack.push(...(Array.isArray(node) ? node : Object.values(node)));
  }

  return [...found.values()];
}

// Call cycles (a sibling pair a → b → a, or a chain closed through another object) are refused by the create /
// update handlers (app.ts callCycleProblem) rather than by this schema: the marker decoder parses stored bodies
// through the same schema, and a stored object that already carries a cycle must keep decoding so it can be
// repaired through update_js_object and so its edges stay visible to the cross-object check.
// The call graph a definition contributes: one edge per `call` from the function that contains it to its target,
// with nodes written as `Object.function` (`selfName` names this object; sibling calls resolve against it). Walks
// each function separately so an edge is attributed to the right caller. Record positions (`object` literals and
// `with` parameters) are walked by value only, so a record key that happens to be named `call` is never mistaken
// for a call node.
export function callEdges(
  definition: { functions: readonly { name: string }[] },
  selfName: string,
): { from: string; to: string }[] {
  const edges: { from: string; to: string }[] = [];

  for (const fn of definition.functions) {
    const from = `${selfName}.${fn.name}`;
    const stack: unknown[] = [fn];

    while (stack.length > 0) {
      const node = stack.pop();

      if (node === null || typeof node !== "object") continue;

      if (!Array.isArray(node) && "call" in node) {
        const call = (node as { call: unknown }).call;

        if (typeof call === "string") {
          edges.push({ from, to: `${selfName}.${call}` });
        } else if (call !== null && typeof call === "object") {
          const ref = call as { object: unknown; function: unknown };

          if (
            typeof ref.object === "string" &&
            typeof ref.function === "string"
          ) {
            edges.push({ from, to: `${ref.object}.${ref.function}` });
          }
        }
      }

      if (Array.isArray(node)) {
        stack.push(...node);
        continue;
      }

      // `object: { … }` (an object-literal expression) and `with: { … }` (run parameters) are RECORDS whose keys
      // are agent-chosen names: a key that happens to be `call` is data, not a call node, so only their values
      // are walked. Every other child is a grammar node and is inspected as one.
      for (const [key, child] of Object.entries(node)) {
        if (
          (key === "object" || key === "with") &&
          child !== null &&
          typeof child === "object" &&
          !Array.isArray(child)
        ) {
          stack.push(...Object.values(child as Record<string, unknown>));
        } else {
          stack.push(child);
        }
      }
    }
  }

  return edges;
}

// Depth-first search from each start node; returns the first cycle found as the closed path of node names
// (`a → b → a`), or undefined. Nodes with no outgoing edges (functions of editor-authored or drifted objects, whose
// code the compiler cannot see) are leaves: a cycle through such code cannot be detected here, which is why the
// handlers also refuse a call into an object that is not on the same page.
export function findCallCycle(
  edges: readonly { from: string; to: string }[],
  startNodes: readonly string[],
): string[] | undefined {
  const adjacency = new Map<string, string[]>();

  for (const { from, to } of edges) {
    const targets = adjacency.get(from);

    if (targets) targets.push(to);
    else adjacency.set(from, [to]);
  }

  // Iterative DFS with an explicit stack (a 10,000-function chain overflowed the recursive form, which turned the
  // check into a stack-overflow refusal of every write on the page).
  const done = new Set<string>();
  const path: string[] = [];
  const onPath = new Set<string>();

  for (const start of startNodes) {
    if (done.has(start)) continue;

    const frames: { node: string; next: number }[] = [{ node: start, next: 0 }];

    onPath.add(start);
    path.push(start);

    while (frames.length > 0) {
      const frame = frames[frames.length - 1];
      const targets = adjacency.get(frame.node) ?? [];

      if (frame.next < targets.length) {
        const target = targets[frame.next];

        frame.next += 1;

        if (onPath.has(target)) {
          return [...path.slice(path.indexOf(target)), target];
        }

        if (!done.has(target)) {
          onPath.add(target);
          path.push(target);
          frames.push({ node: target, next: 0 });
        }
      } else {
        frames.pop();
        path.pop();
        onPath.delete(frame.node);
        done.add(frame.node);
      }
    }
  }

  return undefined;
}

export function compileJsObject(
  definition: JsObjectDefinition,
  options: JsCompileOptions = {},
): string {
  // Embed ONLY the definition fields: a caller may pass a whole create/update spec (ids, revision, name), and the
  // strict definition schema must accept the decoded marker for the object to be recognised as compiler-authored.
  const pure: JsObjectDefinition = {
    ...(definition.constants !== undefined
      ? { constants: definition.constants }
      : {}),
    functions: definition.functions,
  };

  if (options.readable) return formatJsObjectCode(pure);

  const code = compileJsObjectCode(pure);
  const encoded = Buffer.from(
    JSON.stringify({ v: SPEC_VERSION, ...pure }),
    "utf8",
  ).toString("base64");

  return `${code}${MARKER_PREFIX}${encoded}${MARKER_SUFFIX}`;
}

// Splits a body into its code part and the marker's base64 payload, or undefined when no well-formed marker
// terminates the body. Linear time: no regex touches the code part. The split is NOT a security boundary — an
// editor-authored code part may itself contain " /* mcp-spec:" text; only the byte-equality recompile in
// jsObjectDefinitionFromBody decides whether a body is compiler-authored.
function splitSpecMarker(
  body: string,
): { code: string; encoded: string } | undefined {
  if (!body.endsWith(MARKER_SUFFIX)) return undefined;

  const start = body.lastIndexOf(MARKER_PREFIX);

  if (start < 0) return undefined;

  const encoded = body.slice(
    start + MARKER_PREFIX.length,
    body.length - MARKER_SUFFIX.length,
  );

  return BASE64.test(encoded)
    ? { code: body.slice(0, start), encoded }
    : undefined;
}

// Whether a body ends in a marker at all (well-formed or not). Distinguishes "the compiler never wrote this" from
// "the compiler wrote this and the code part was edited afterwards" for jsObjectView's definitionState.
export function hasSpecMarker(body: string): boolean {
  return (
    Buffer.byteLength(body, "utf8") <= MAX_CLASSIFIED_BODY_BYTES &&
    splitSpecMarker(body) !== undefined
  );
}

// Compiles a create/update spec's definition fields (ids, revision and name are not part of the code). The emitted
// text is produced by jsExpr.ts's templates and this file's member layout; see the RECEIVER and COMPATIBILITY rules
// at the top of jsExpr.ts's compiler section.
export function compileJsObjectFromSpec(
  spec: Pick<CreateJsObjectSpec, "constants" | "functions">,
  options: JsCompileOptions = {},
): string {
  return compileJsObject(
    {
      constants: spec.constants,
      functions: spec.functions,
    },
    options,
  );
}

// A readable body carries no marker: its definition lives in the governance store, keyed by this hash of the
// exact body text (see McpGovernanceCoordinator.saveJsDefinition), and app.ts attaches it to the listed collection.
export function jsBodyHash(body: string): string {
  return createHash("sha256").update(body).digest("hex");
}

// Parses a stored definition (the governance store keeps it as JSON text) through the same guards as a marker:
// depth first, then the strict schema. Returns undefined for anything that does not parse.
export function parseStoredJsDefinition(
  json: string,
): JsObjectDefinition | undefined {
  let decoded: unknown;

  try {
    decoded = JSON.parse(json);
  } catch {
    return undefined;
  }

  if (
    decoded === null ||
    typeof decoded !== "object" ||
    exceedsJsonDepth(decoded, MAX_DEFINITION_JSON_DEPTH)
  ) {
    return undefined;
  }

  const parsed = jsObjectDefinitionSchema.safeParse(decoded);

  return parsed.success ? parsed.data : undefined;
}

// Legacy shape (objects written before the definition marker existed): `export default { <member>, ... };` where
// a member is a JSON-literal constant or `name: async () => { await Q.run(); ... return { k: <literal> }; }`.
const LITERAL_SOURCE = String.raw`(?:"(?:[^"\\]|\\.)*"|-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?|true|false|null)`;
const CONSTANT_SOURCE = `${JS_IDENTIFIER_SOURCE}: ${LITERAL_SOURCE}`;
const RETURNS_SOURCE = String.raw`return \{ ?(?:${CONSTANT_SOURCE}(?:, ${CONSTANT_SOURCE})*)? \}; `;
const FUNCTION_SOURCE = String.raw`${JS_IDENTIFIER_SOURCE}: async \(\) => \{ (?:await ${JS_IDENTIFIER_SOURCE}\.run\(\); )*(?:${RETURNS_SOURCE})? ?\}`;
const MEMBER_SOURCE = `(?:${CONSTANT_SOURCE}|${FUNCTION_SOURCE})`;
const LEGACY_COMPILED_JS_BODY = new RegExp(
  String.raw`^export default \{ ?(?:${MEMBER_SOURCE}(?:, ${MEMBER_SOURCE})*)? \};$`,
);

// The largest body ever recognised as compiler-authored. The governance store and the listing loader use the same
// cap, so a definition is never saved for a body that could not be recognised.
export const MAX_CLASSIFIED_BODY_BYTES = 256 * 1024;
const MAX_LEGACY_CLASSIFIED_BODY_BYTES = 64 * 1024;

// The definition a compiler-authored body carries, or undefined when the body is editor-authored (no marker, an
// undecodable/invalid marker, or a marker whose definition does not recompile to the code part — i.e. someone
// edited the code by hand after the compiler wrote it, which makes it hand-written code again).
// Decoding a stored body (marker parse, schema parse, recompile-and-compare) is pure in the body text, and the
// cross-object call-cycle check decodes every compiler-authored object on a page for every JS write, so the result
// is memoised in a small LRU keyed by the body's hash. Entries are treated as immutable by every caller.
const DEFINITION_CACHE_MAX = 128;
const definitionCache = new Map<string, JsObjectDefinition | undefined>();

export function jsObjectDefinitionFromBody(
  body: string,
): JsObjectDefinition | undefined {
  // Oversized bodies are never compiler-authored and are not cached (they would pin megabytes per entry).
  if (Buffer.byteLength(body, "utf8") > MAX_CLASSIFIED_BODY_BYTES) {
    return undefined;
  }

  // Keyed by content hash so the cache holds 128 digests, not 128 bodies.
  const key = jsBodyHash(body);

  if (definitionCache.has(key)) {
    const cached = definitionCache.get(key);

    // Refresh recency.
    definitionCache.delete(key);
    definitionCache.set(key, cached);

    return cached;
  }

  const decoded = decodeDefinitionFromBody(body);

  definitionCache.set(key, decoded);

  if (definitionCache.size > DEFINITION_CACHE_MAX) {
    const oldest = definitionCache.keys().next().value;

    if (oldest !== undefined) definitionCache.delete(oldest);
  }

  return decoded;
}

// Test seam: the cache's current size.
export function definitionCacheSize(): number {
  return definitionCache.size;
}

function decodeDefinitionFromBody(
  body: string,
): JsObjectDefinition | undefined {
  if (Buffer.byteLength(body, "utf8") > MAX_CLASSIFIED_BODY_BYTES) {
    return undefined;
  }

  const marker = splitSpecMarker(body);

  if (!marker) return undefined;

  let decoded: unknown;

  try {
    decoded = JSON.parse(
      Buffer.from(marker.encoded, "base64").toString("utf8"),
    );
  } catch {
    return undefined;
  }

  // A stored marker is untrusted too (an editor can paste any body): guard the recursive schema exactly as the
  // create/update handlers do, or a deeply nested marker would make read_js_object throw for the whole app.
  if (
    decoded === null ||
    typeof decoded !== "object" ||
    ![1, SPEC_VERSION].includes((decoded as { v?: unknown }).v as number) ||
    exceedsJsonDepth(decoded, MAX_DEFINITION_JSON_DEPTH)
  ) {
    return undefined;
  }

  const definition: Record<string, unknown> = {
    ...(decoded as Record<string, unknown>),
  };

  const version = definition.v;

  delete definition.v;

  // Version 1 predates the user leaf. Make its ambiguous literal record explicit before recompiling.
  // Byte equality below still proves that the stored body matches the decoded definition.
  if (version === 1 && Array.isArray(definition.functions)) {
    definition.functions = definition.functions.map((fn: unknown) => {
      if (fn === null || typeof fn !== "object") return fn;

      const spec = fn as Record<string, unknown>;
      const returns = spec.returns;

      if (
        returns !== null &&
        typeof returns === "object" &&
        !Array.isArray(returns) &&
        Object.keys(returns).length === 1 &&
        "user" in returns &&
        (USER_FIELDS as readonly unknown[]).includes(returns.user)
      ) {
        return { ...spec, returns: { object: returns } };
      }

      return fn;
    });
  }

  const parsed = jsObjectDefinitionSchema.safeParse(definition);

  if (!parsed.success) return undefined;

  try {
    return compileJsObjectCode(parsed.data) === marker.code
      ? parsed.data
      : undefined;
  } catch {
    return undefined;
  }
}

export function isCompilerAuthoredJsBody(body: string): boolean {
  if (jsObjectDefinitionFromBody(body) !== undefined) return true;

  // The legacy shape is a nested-quantifier regex; keep it on the cap it was measured at.
  return (
    Buffer.byteLength(body, "utf8") <= MAX_LEGACY_CLASSIFIED_BODY_BYTES &&
    LEGACY_COMPILED_JS_BODY.test(body)
  );
}

export function buildCreateJsObjectRequest(
  spec: CreateJsObjectSpec,
  options: JsCompileOptions = {},
): ActionCollectionMutationRequest {
  // applicationId is REQUIRED by the server (LayoutCollectionServiceCEImpl answers INVALID_PARAMETER / 400 without
  // it, before any other check) — its absence was the "Appsmith API request failed (400)" on every create.
  const dto: ActionCollectionDto = {
    name: spec.name,
    pageId: spec.pageId,
    applicationId: spec.applicationId,
    workspaceId: spec.workspaceId,
    pluginId: spec.pluginId,
    pluginType: "JS",
    body: compileJsObjectFromSpec(spec, options),
    variables: [],
    actions: spec.functions.map((fn) =>
      toJsActionDto(fn, spec.workspaceId, options),
    ),
  };

  return {
    applicationId: spec.applicationId,
    revision: spec.revision,
    method: "POST",
    path: "v1/collections/actions",
    body: dto,
    destructive: false,
  };
}

// `manual` names the functions to write as manual. Without it, a function that keeps its name keeps its stored run
// behaviour.
export function buildUpdateJsObjectRequest(
  spec: UpdateJsObjectSpec,
  current: ExistingJsObject = {},
  options: JsCompileOptions = {},
  manual: ReadonlySet<string> = new Set(),
): ActionCollectionMutationRequest {
  const actionCollection: ActionCollectionDto & { id: string } = {
    id: spec.collectionId,
    pluginType: "JS",
  };
  const actions: {
    added: JsActionDto[];
    updated: JsActionDto[];
    deleted: { id: string; name: string }[];
  } = { added: [], updated: [], deleted: [] };
  let jsBody: string | undefined;

  if (spec.name !== undefined) actionCollection.name = spec.name;

  if (spec.functions !== undefined) {
    jsBody = compileJsObjectFromSpec(
      {
        constants: spec.constants,
        functions: spec.functions,
      },
      options,
    );

    // Diff the new function set against the collection's existing JSActions by name: a matching name is an
    // update (keeps its id and settings), a new name is an add, a name no longer present is a delete. The server
    // creates/updates/deletes one NewAction per entry; the body is written separately (jsBody).
    // A function that keeps its name also keeps the settings a user gave it in the editor: when it runs (for example
    // on page load) and whether it asks for confirmation first. Only the code changes.
    const existing = new Map<
      string,
      { id: string; runBehaviour?: string; confirmBeforeExecute?: boolean }
    >();

    for (const action of current.actions ?? []) {
      if (typeof action.id === "string" && typeof action.name === "string") {
        existing.set(action.name, {
          id: action.id,
          ...(typeof action.runBehaviour === "string"
            ? { runBehaviour: action.runBehaviour }
            : {}),
          ...(typeof action.confirmBeforeExecute === "boolean"
            ? { confirmBeforeExecute: action.confirmBeforeExecute }
            : {}),
        });
      }
    }

    const wanted = new Set<string>();

    for (const fn of spec.functions) {
      wanted.add(fn.name);

      const kept = existing.get(fn.name);
      // No workspaceId on update: the server fills it from the collection (populateActionFieldsFromCollection).
      const dto = toJsActionDto(fn, undefined, options);

      if (kept === undefined) {
        actions.added.push(dto);
      } else {
        actions.updated.push({
          ...dto,
          ...kept,
          ...(manual.has(fn.name) ? { runBehaviour: "MANUAL" } : {}),
        });
      }
    }

    for (const [name, { id }] of existing) {
      if (!wanted.has(name)) actions.deleted.push({ id, name });
    }
  }

  return {
    applicationId: spec.applicationId,
    revision: spec.revision,
    method: "PATCH",
    path: `v1/collections/actions/${spec.collectionId}`,
    body: { actionCollection, actions },
    ...(jsBody !== undefined ? { jsBody } : {}),
    destructive: false,
  };
}

export function buildDeleteJsObjectRequest(
  spec: DeleteJsObjectSpec,
): DeleteJsObjectRequest {
  return {
    applicationId: spec.applicationId,
    collectionId: spec.collectionId,
    revision: spec.revision,
    method: "DELETE",
    path: `v1/collections/actions/${spec.collectionId}`,
    destructive: true,
    confirmation: {
      operation: "delete_js_object",
      entityKey: `js_object:${spec.collectionId}`,
    },
  };
}
