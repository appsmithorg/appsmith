import { z } from "zod";

// The agent-facing "page spec" — a high-level description of what to build. The compiler turns this into a valid
// Appsmith import artifact; the agent never authors raw widget DSL.

export const WIDGET_TYPES = [
  "text",
  "input",
  "select",
  "button",
  "image",
  "table",
  "container",
  "form",
  "modal",
  "datepicker",
  "chart",
  "tabs",
  "list",
  "checkbox",
  "switch",
  "radio",
  "multiselect",
  "filepicker",
  "divider",
  "progress",
  "circularprogress",
  "rate",
  "iconbutton",
  "currencyinput",
  "phoneinput",
  "numberslider",
  "categoryslider",
  "rangeslider",
  "checkboxgroup",
  "switchgroup",
  "menubutton",
  "buttongroup",
  "camera",
  "audiorecorder",
  "codescanner",
  "map",
  "mapchart",
  "singleselecttree",
  "multiselecttree",
  "iframe",
  "video",
  "audio",
  "documentviewer",
  "richtext",
  "jsonform",
  "statbox",
] as const;

export type WidgetType = (typeof WIDGET_TYPES)[number];

// Best-effort placement. Omitted → append below existing content. `after` → below a named widget. `inside` → into a
// named container's inner canvas. A miss falls back to append and is reported.
export const placementSchema = z
  .object({
    after: z.string().min(1).optional(),
    inside: z.string().min(1).optional(),
  })
  .strict()
  // `after` and `inside` are mutually exclusive — they resolve to different canvases, so accepting both would let
  // one silently win. Either alone, or neither, is still valid.
  .refine(
    (placement) =>
      !(placement.after !== undefined && placement.inside !== undefined),
    {
      message: "placement cannot set both 'after' and 'inside'",
    },
  );

export type Placement = z.infer<typeof placementSchema>;

const nameField = z
  .string()
  .trim()
  .min(1)
  .max(64)
  .regex(/^[A-Za-z0-9_]+$/, "name must be alphanumeric/underscore")
  .optional();

// A Blueprint icon name (kebab-case, e.g. "plus", "arrow-right"). Emitted as a literal prop value; the strict
// charset admits no quote/brace/backtick so it cannot break out. An unknown icon renders as nothing (safe).
const iconName = z
  .string()
  .min(1)
  .max(40)
  .regex(/^[a-z0-9-]+$/, "icon must be a kebab-case icon name (e.g. 'plus')");

// Security invariant (Security Reviewer ruling): agents NEVER author raw expressions. Every free-text field an agent
// supplies is rejected if it contains binding/interpolation/template syntax, so nothing agent-authored can become an
// evaluated `{{ }}` expression in a viewer's eval worker. Dynamic data arrives only via the compiler's closed
// binding vocabulary (structured refs -> `{{ query.data }}`), never as passthrough text.
// Also reject U+2028/U+2029 (line/paragraph separators): JSON.stringify does not escape them, and on a pre-ES2019
// JS engine they terminate a string literal — closing a defense-in-depth gap across every safeText sink (e.g. the
// select's JS-evaluated sourceData), not just the ones that emit into a binding.
export const RAW_EXPRESSION =
  /\u007b\u007b|\u007d\u007d|\$\u007b|`|\u2028|\u2029/;

function safeText(max: number) {
  return z
    .string()
    .max(max)
    .refine((value) => !RAW_EXPRESSION.test(value), {
      message:
        "must not contain binding/template syntax ({{ }}, ${ }, or backticks)",
    });
}

// A stored Appsmith identifier (applicationId, pageId, datasourceId, actionId, collectionId, workspaceId,
// pluginId). The canonical schema — reach for this in any new builder, rather than writing another local regex.
//
// It is not yet the package's ONLY id schema, and the difference is deliberate rather than drift:
//   - `pages.ts`'s APP_OR_PAGE_ID adds a 24-50 length bound on top of this charset. Stricter, kept as-is.
//   - `app.ts`'s idSchema also allows `_` and `-` and trims, because it guards the tool boundary where ids arrive
//     from server responses, not from an agent-authored spec.
// The three guard disjoint entry paths and never chain, so the looser one cannot be used to bypass this one.
// Converging them is tracked as follow-up; until then, prefer this schema and do not add a fourth.
//
// These values are interpolated into URL path segments by the API wrappers. encodeURIComponent does not touch "."
// (it is unreserved), so a bare ".." arrived at the wrapper intact and the WHATWG URL parser then normalized
// /api/v1/actions/.. down to /api/v1/ — an agent-chosen id silently retargeting the request at a different
// endpoint. Real Appsmith ids are alphanumeric (Mongo ObjectId hex), so pinning the charset rejects dot segments,
// "/", "\", and "%" outright. It also subsumes the RAW_EXPRESSION check these fields used to carry, since `{`, `}`,
// `$`, and backtick all fall outside it. The length bound stays loose (matching the charset of pages.ts's
// APP_OR_PAGE_ID without its 24-50 length rule) so existing callers are unaffected.
export const storedId = z
  .string()
  .min(1)
  .max(128)
  .regex(/^[A-Za-z0-9]+$/, "must be an alphanumeric Appsmith identifier");

// A literal CSS color for widget style props (text color, backgrounds), emitted raw into the widget config the viewer
// renders. This is a COLOR-GRAMMAR allowlist, NOT a loose charset: hex, an rgb/rgba/hsl/hsla function with a
// numeric-only argument list, or a bare named-color token. Crucially it cannot spell `url(...)` (letters are forbidden
// inside the function parens) so it admits no CSS egress primitive, and it can carry no binding/expression. Shared with
// editPatch's style-prop path so the build and patch surfaces validate colors identically.
export const cssColor = z
  .string()
  .min(1)
  .max(64)
  .regex(
    /^(?:#[0-9A-Fa-f]{3,8}|(?:rgb|rgba|hsl|hsla)\(\s*[0-9.,%/ ]+\s*\)|[A-Za-z]+)$/,
    "color must be a literal color: hex (#rgb/#rrggbb), rgb()/rgba()/hsl()/hsla(), or a named color",
  );

// A validated external URL for the media/embed widgets (iframe/video/audio/documentviewer). The URL is emitted as a
// literal widget prop that the viewer's browser loads directly (iframe src, <video>/<audio> src, PDF viewer). It is
// NEVER fetched server-side, so there is no SSRF surface here — the risk is a non-http scheme becoming executable in
// the app origin. So the gate is strict and allowlist-based:
//   - must parse as an absolute URL;
//   - scheme MUST be http/https (blocks javascript:, data:, vbscript:, file:, blob:, about: — i.e. no code/URI
//     execution and no inline payloads);
//   - no embedded credentials (user:pass@) — those would leak into the DSL and the request;
//   - still runs the RAW_EXPRESSION gate so a URL can never carry `{{ }}`/backtick binding syntax.
// Raw HTML authoring (iframe srcDoc) is intentionally NOT exposed — agents never author markup.
function safeUrl(max = 2000) {
  return z
    .string()
    .min(1)
    .max(max)
    .superRefine((value, ctx) => {
      if (RAW_EXPRESSION.test(value)) {
        ctx.addIssue({
          code: z.ZodIssueCode.custom,
          message: "URL must not contain binding/template syntax",
        });

        return;
      }

      let url: URL;

      try {
        url = new URL(value);
      } catch {
        ctx.addIssue({
          code: z.ZodIssueCode.custom,
          message: "must be an absolute http(s) URL",
        });

        return;
      }

      if (url.protocol !== "http:" && url.protocol !== "https:") {
        ctx.addIssue({
          code: z.ZodIssueCode.custom,
          message: "URL scheme must be http or https",
        });
      }

      if (url.username !== "" || url.password !== "") {
        ctx.addIssue({
          code: z.ZodIssueCode.custom,
          message: "URL must not embed credentials",
        });
      }
    });
}

// An Image widget's src (`image`, `defaultImage`). The client interpolates it raw into a styled-components rule
// (`background-image: url("<value>")`), and the eval worker's IMAGE_URL validator only checks that the string
// CONTAINS an image URL, so free text here would be a CSS breakout (`"` closes the url(), `}` closes the rule, and
// the rest is stylesheet text in the viewer: url() egress, overlays). So: the safeUrl gate (absolute http(s), no
// credentials, no bindings), then the WHATWG-normalised href (percent-encodes `"`, space, `<`, `>`), then a refusal
// of every character that could still end a CSS string or function: quotes, backslash, parentheses, whitespace.
// Base64 `data:` images are deliberately not admitted (safeUrl is http(s)-only). [Security review, APP-16052 M5]
export const imageUrl = safeUrl(2000)
  .transform((value) => new URL(value).href)
  .refine(
    (href) => !/["'\\()\s]/.test(href),
    "image URL must not contain quotes, backslashes, parentheses or whitespace",
  )
  // Percent-encoding can grow the href far past the 2000-character input bound (2000 CJK characters → ~18,000).
  .refine(
    (href) => href.length <= 2000,
    "image URL is too long once normalised",
  );

const scalarCell = z.union([safeText(1000), z.number(), z.boolean(), z.null()]);

// Column keys are agent-supplied strings that the TableWidgetV2 client embeds into a generated `{{ }}` column
// binding, where the downstream escape does NOT neutralize `}}`/`${`/backtick/backslash/quote. So keys need a
// STRICTER gate than values: a conservative identifier charset that admits none of those characters.
const columnKey = z
  .string()
  .min(1)
  .max(100)
  .regex(
    /^[A-Za-z0-9_ ]+$/,
    "table column names must be alphanumeric, underscore, or space",
  );

// A literal table row: a flat object of scalar cells keyed by safe column names. Static data only — never
// registered as a dynamic binding.
const tableRow = z.record(columnKey, scalarCell);

// M4 closed binding vocabulary. The agent supplies a structured reference to a named query — never raw expression
// text. The name is a strict identifier so the compiler-emitted `{{ <name>.data }}` / `{{ <name>.run() }}` cannot be
// broken out of. This is the ONLY way agent input becomes a dynamic binding.
const bindingIdentifier = z
  .string()
  .min(1)
  .max(64)
  .regex(/^[A-Za-z0-9_]+$/, "must be a query name (alphanumeric/underscore)");

// An optional dotted field path into a query's response, so a table can bind to a nested array (e.g. a REST API
// that returns `{ places: [...] }` -> field "places" -> `{{ Query.data.places }}`). Strict identifier path so the
// emitted binding cannot be broken out of.
export const responseFieldPath = z
  .string()
  .min(1)
  .max(128)
  .regex(
    // Dot-SEPARATED identifiers only: a trailing or doubled dot would compile to a JS syntax error in the
    // eval worker (broken widget), so the shape is validated here, not just the charset [COUNCIL: B1 security].
    /^[A-Za-z_][A-Za-z0-9_]*(\.[A-Za-z_][A-Za-z0-9_]*)*$/,
    "field must be a dotted identifier path (e.g. 'places' or 'data.items')",
  );

// An optional guard: the name of an input widget whose emptiness clears the table. When set, the compiled table
// binding shows the query's data only while that input holds a value — so a Clear button that resets the input also
// empties the table (resetWidget alone can't clear a query-bound table; the bound data re-evaluates and persists).
// At BUILD time the referenced input's existence is not checked (a missing `Input.text` is falsy → empty table, a
// safe fail, not a crash). The EDIT path (editPatch.ts applyTableDataBinding) has the widget map and does verify
// both that the guard exists and that it is an input.
const guardWidget = z
  .string()
  .min(1)
  .max(64)
  .regex(/^[A-Za-z0-9_]+$/, "must be a widget name (alphanumeric/underscore)");

// The ONE table-data reference schema, shared by the build-time table `source` (below) and the edit-time
// patch_widgets `tableData` (editPatch.ts imports this), so the two entry points can never drift apart.
export const tableDataRefSchema = z
  .object({
    query: bindingIdentifier,
    field: responseFieldPath.optional(),
    clearWhenEmpty: guardWidget.optional(),
  })
  .strict();
const runRef = z.object({ run: bindingIdentifier }).strict();

export interface TableDataRef {
  query: string;
  field?: string;
  clearWhenEmpty?: string;
}

// M5 store keys — the closed vocabulary for accumulating rows in the Appsmith store (wire_event's appendToStore /
// clearStoreKey, and the table's `{ store }` binding form). Two rules beyond the usual identifier charset:
// - No leading digit: the compiler emits a DOT-access read (`appsmith.store.<key>`), where `store.1abc` is a syntax
//   error.
// - A denylist of prototype-polluting names: StoreActionSaga assigns `currentStore[key] = value` on a plain object,
//   so `storeValue('__proto__', ...)` would rewrite the store object's prototype; `{ __proto__: ... }` in the
//   compiled fields projection would do the same to the row literal. The denylist covers every Object.prototype own
//   property name plus 'prototype' (not an Object.prototype own prop, but the other classic pollution key).
const STORE_KEY_DENYLIST = new Set([
  ...Object.getOwnPropertyNames(Object.prototype),
  "prototype",
]);

// --- Short forms of a request or query value -----------------------------------------------------------------------
//
// A value of a query or a request is `{ literal }` or `{ widget, property }`. Two short forms are accepted
// everywhere such a value is taken, so an agent does not have to learn a shape per tool:
// - plain text, a number or a boolean means `{ literal: <it> }`;
// - `{ store: "key" }` means the key of the Appsmith store. It becomes `{ widget: "appsmith", property:
//   "store.key" }`, which every builder already compiles to the checked binding `{{ appsmith.store.key }}`.
// The result is parsed by the builder's own schema, so a short form cannot carry anything the long form refuses.
export const VALUE_SHAPES =
  "{ literal: <text, number, true, false or null> }, { widget: <name>, property: <path> } or { store: <key> }";

export function expandValueShorthand(value: unknown): unknown {
  if (
    typeof value === "string" ||
    typeof value === "number" ||
    typeof value === "boolean"
  ) {
    return { literal: value };
  }

  if (
    typeof value === "object" &&
    value !== null &&
    !Array.isArray(value) &&
    Object.keys(value).length === 1 &&
    "store" in value &&
    storeKeySchema.safeParse((value as { store: unknown }).store).success
  ) {
    return {
      widget: "appsmith",
      property: `store.${(value as { store: string }).store}`,
    };
  }

  return value;
}

// The zod error map of a value union: one message that names the shapes, in place of "Invalid input".
export function expectedShapes(shapes: string): { errorMap: z.ZodErrorMap } {
  return {
    errorMap: (issue, ctx) => ({
      message:
        issue.code === z.ZodIssueCode.invalid_union
          ? `expected one of: ${shapes}`
          : ctx.defaultError,
    }),
  };
}

// Wraps a value schema so that it also takes the short forms.
export function withValueShorthand<T extends z.ZodTypeAny>(
  schema: T,
): z.ZodEffects<T, z.output<T>, unknown> {
  return z.preprocess(expandValueShorthand, schema);
}

export const storeKeySchema = z
  .string()
  .min(1)
  .max(64)
  .regex(
    /^[A-Za-z_][A-Za-z0-9_]*$/,
    "store keys must be an identifier: a letter or underscore, then letters, digits, or underscores",
  )
  .refine((key) => !STORE_KEY_DENYLIST.has(key), {
    message: "store key collides with an Object.prototype property name",
  });

// The same denylist, exported for every other place an agent-supplied name becomes an object key or a member
// segment in emitted code (jsExpr object/with/get keys, JS-object member names, widget property paths).
export const PROTOTYPE_PROPERTY_NAMES: ReadonlySet<string> = STORE_KEY_DENYLIST;

// An ISO 8601 date or date-time (calendar date, optional time with Z or a numeric offset). The charset is digits,
// `-` `:` `.` `T` `Z` `+` only, so a date literal can never carry quotes, braces, or `$`. The calendar fields are
// range-checked explicitly (V8's Date.parse silently rolls 2026-02-30 forward to March), so an impossible date is
// rejected up front rather than stored as a different day. Shared by the Mongo builder (`{ date }` values) and the
// widget patch (a date picker's defaultDate / minDate / maxDate).
export const ISO_DATE =
  /^(\d{4})-(\d{2})-(\d{2})(?:T(\d{2}):(\d{2})(?::(\d{2})(?:\.\d{1,3})?)?(?:Z|[+-](\d{2}):(\d{2}))?)?$/;

export function isRealIsoDate(value: string): boolean {
  const match = ISO_DATE.exec(value);

  if (!match) return false;

  const [, y, mo, d, h, mi, s, oh, om] = match;
  const year = Number(y);
  const month = Number(mo);
  const day = Number(d);
  const daysInMonth = new Date(Date.UTC(year, month, 0)).getUTCDate();

  return (
    month >= 1 &&
    month <= 12 &&
    day >= 1 &&
    day <= daysInMonth &&
    (h === undefined || Number(h) <= 23) &&
    (mi === undefined || Number(mi) <= 59) &&
    (s === undefined || Number(s) <= 59) &&
    (oh === undefined || Number(oh) <= 14) &&
    (om === undefined || Number(om) <= 59)
  );
}

export const isoDateLiteral = z
  .string()
  .max(40)
  .regex(ISO_DATE, "must be an ISO 8601 date or date-time")
  .refine(isRealIsoDate, "must be a real calendar date");

// Names that must never be accepted where the compiler emits a bare entity reference (`<name>.<path>`,
// `<name>.run()`): the worker's own globals, JS builtins whose members are callable, and Appsmith's platform
// action functions. A widget or query can never legitimately carry one of these names, so refusing them costs
// nothing and closes the `{ widget: "globalThis", property: "eval" }` route [COUNCIL: APP-16052 M2 security].
export const HOST_NAMES: ReadonlySet<string> = new Set([
  "this",
  "arguments",
  "globalThis",
  "window",
  "self",
  "top",
  "parent",
  "frames",
  "document",
  "location",
  "navigator",
  "eval",
  "Function",
  "AsyncFunction",
  "GeneratorFunction",
  "Reflect",
  "Proxy",
  "Symbol",
  "Object",
  "Array",
  "String",
  "Number",
  "Boolean",
  "BigInt",
  "Date",
  "Math",
  "JSON",
  "Promise",
  "Error",
  "Set",
  "Map",
  "WeakMap",
  "WeakSet",
  "WeakRef",
  "RegExp",
  "Intl",
  "Atomics",
  "SharedArrayBuffer",
  "ArrayBuffer",
  "DataView",
  "fetch",
  "XMLHttpRequest",
  "WebSocket",
  "Worker",
  "importScripts",
  "postMessage",
  "setTimeout",
  "setInterval",
  "clearTimeout",
  "clearInterval",
  "queueMicrotask",
  "structuredClone",
  "require",
  "module",
  "exports",
  "process",
  "console",
  "navigateTo",
  "showAlert",
  "storeValue",
  "removeValue",
  "clearStore",
  "resetWidget",
  "download",
  "copyToClipboard",
  "showModal",
  "closeModal",
  "postWindowMessage",
  "geolocation",
  "logoutUser",
  "unlistenWindowMessage",
  "windowMessageListener",
  "item",
]);

// A dotted property path into a widget or entity, as it is emitted verbatim in a member position: segments are
// DOT-SEPARATED identifiers (a doubled or trailing dot is a JS syntax error that breaks the whole binding), and
// no segment may be an Object.prototype property or `prototype` — `text.constructor.constructor` would otherwise
// walk from a string value to `Function` [COUNCIL: APP-16052 M2 security]. `run` and `clear` are refused too so a
// path can never name a query's or store's action method.
const PATH_SEGMENT_DENYLIST: ReadonlySet<string> = new Set([
  ...STORE_KEY_DENYLIST,
  "run",
  "clear",
]);

// A page name as emitted inside a quoted navigateTo(...) argument (events.ts and the JS-object grammar share it).
// Whether a page name reads as a numeric IP host, such as "1572395042" or "0x5db8d822" (both 93.184.216.34).
// navigateTo falls back to treating its target as a URL when no page has that name, and adds https://. With a
// navigate param that holds a dot, such a name would send the viewer to an IP host the name encodes. "localhost" is
// refused too: if that page later disappeared, the same fallback would open the viewer's own machine. So these names
// are refused for pages and navigate targets.
export function pageNameIsIpHost(name: string): boolean {
  let host: string;

  try {
    host = new URL(`https://${name}`).hostname;
  } catch {
    return false;
  }

  return (
    /^\d{1,3}(\.\d{1,3}){3}$/.test(host) ||
    host.startsWith("[") ||
    host === "localhost"
  );
}

export const pageNameSchema = z
  .string()
  .min(1)
  .max(64)
  .regex(/^[A-Za-z0-9_ -]+$/, "must be a safe page name")
  .refine(
    (name) => !pageNameIsIpHost(name),
    "a page name cannot read as an IP address (such as all digits or 0x...); add a letter",
  );

// A table column name as emitted inside `Table.selectedRow[<JSON string>]`: JSON encoding makes any text safe in
// the member position, so the charset only keeps names readable (letters, digits, space, _ - . # / ( )).
export const tableColumnName = z
  .string()
  .min(1)
  .max(64)
  .regex(/^[A-Za-z0-9_ .\-#/()]+$/, "must be a plain column name")
  .refine(
    (column) => !PROTOTYPE_PROPERTY_NAMES.has(column) && column !== "prototype",
    "collides with an Object.prototype property name",
  );

export const entityPropertyPath = z
  .string()
  .min(1)
  .max(128)
  .regex(
    /^[A-Za-z_][A-Za-z0-9_]*(\.[A-Za-z_][A-Za-z0-9_]*)*$/,
    "must be a dotted identifier path (e.g. 'text' or 'selectedRow.id')",
  )
  .refine(
    (path) => path.split(".").every((seg) => !PATH_SEGMENT_DENYLIST.has(seg)),
    "property path must not contain a prototype or method segment",
  );

// M5 store binding form: bind a table's rows to a store key that wire_event's appendToStore accumulates into.
// TABLE-ONLY by design — the list/card widget keeps the query-only tableDataRefSchema (store-bound card grids are
// out of scope in v1), which is why this union is a SEPARATE schema instead of widening tableDataRefSchema.
export const storeDataRefSchema = z
  .object({
    store: storeKeySchema,
  })
  .strict();

export interface StoreDataRef {
  store: string;
}

export const tableDataBindingSchema = z.union([
  tableDataRefSchema,
  storeDataRefSchema,
]);

export type TableDataBinding = TableDataRef | StoreDataRef;

// The single emitter for a table's data binding. All parts are schema-validated identifier paths, so the emitted
// expression cannot be broken out of. Optional chaining + `?? []` keeps the table valid before the query has run.
// With `clearWhenEmpty`, the data is gated on the guard input holding text: `{{ In.text ? (Q.data ?? []) : [] }}`.
// The store form reads the accumulated rows: `{{ appsmith.store.<key> ?? [] }}` (`?? []` keeps the table valid
// before the first appendToStore write, and after clearStoreKey resets the key to []).
export function compileTableDataBinding(ref: TableDataBinding): string {
  if ("store" in ref) return `{{ appsmith.store.${ref.store} ?? [] }}`;

  const dataPath = ref.field
    ? `${ref.query}.data?.${ref.field}`
    : `${ref.query}.data`;
  const base = `${dataPath} ?? []`;

  return ref.clearWhenEmpty
    ? `{{ ${ref.clearWhenEmpty}.text ? (${base}) : [] }}`
    : `{{ ${base} }}`;
}

// Named input-validation formats -> a vetted LITERAL regex + default error message. Agents pick a format and never
// author a regex: an input's `regex`/`errorMessage` props are bind-evaluated, so a raw agent regex could smuggle a
// `{{ }}` expression. Every regex below is a static string with no binding syntax (single-brace quantifiers like
// `{5}` are not Appsmith bindings, which require `{{ }}`).
export const INPUT_VALIDATION_FORMATS = {
  zipcode: { regex: "^\\d{5}$", message: "Please enter a 5-digit zip code" },
  // Local/domain parts are bounded to cap worst-case regex work: the adjacent `[^\s@]+` classes share the `.`
  // delimiter, which is polynomial (not catastrophic) backtracking, but bounding keeps it strictly linear-ish.
  email: {
    regex: "^[^\\s@]{1,64}@[^\\s@]{1,255}\\.[^\\s@]{1,63}$",
    message: "Please enter a valid email address",
  },
  number: { regex: "^-?\\d*\\.?\\d+$", message: "Please enter a number" },
  integer: { regex: "^-?\\d+$", message: "Please enter a whole number" },
  usPhone: {
    regex: "^\\d{10}$",
    message: "Please enter a 10-digit phone number",
  },
  // Letters only (A to Z, either case), and letters or digits. One character class each, so the match is linear.
  alpha: { regex: "^[A-Za-z]+$", message: "Please use letters only" },
  alphanumeric: {
    regex: "^[A-Za-z0-9]+$",
    message: "Please use letters and numbers only",
  },
  // A person's initials: 2 to 4 letters.
  initials: {
    regex: "^[A-Za-z]{2,4}$",
    message: "Please enter 2 to 4 letters",
  },
} as const;

export type InputValidationFormat = keyof typeof INPUT_VALIDATION_FORMATS;

// The enum is derived from the format map so the two can never drift: adding a format is a one-line map edit.
const INPUT_VALIDATION_FORMAT_NAMES = Object.keys(INPUT_VALIDATION_FORMATS) as [
  InputValidationFormat,
  ...InputValidationFormat[],
];

// The longest length rule. The emitted regex is a single `[\s\S]{min,max}` class, so it matches in linear time.
export const INPUT_VALIDATION_MAX_LENGTH = 10_000;

const lengthBound = z.number().int().min(0).max(INPUT_VALIDATION_MAX_LENGTH);

export const inputValidationSchema = z
  .object({
    // A named format, or a length rule (minLength and/or maxLength) — not both: a length rule is its own regex.
    format: z.enum(INPUT_VALIDATION_FORMAT_NAMES).optional(),
    minLength: lengthBound.optional(),
    maxLength: lengthBound.optional(),
    // Optional override of the default error message. Safe text (no binding/template syntax), emitted as a literal
    // into the input's `errorMessage`.
    message: safeText(200).optional(),
  })
  .strict()
  .superRefine((ref, ctx) => {
    const hasLength =
      ref.minLength !== undefined || ref.maxLength !== undefined;

    if (ref.format === undefined && !hasLength) {
      ctx.addIssue({
        code: z.ZodIssueCode.custom,
        message: "set a format, or minLength and/or maxLength",
      });
    }

    if (ref.format !== undefined && hasLength) {
      ctx.addIssue({
        code: z.ZodIssueCode.custom,
        message:
          "set a format or a length rule, not both (use validWhen for a combined rule)",
      });
    }

    if (
      ref.minLength !== undefined &&
      ref.maxLength !== undefined &&
      ref.minLength > ref.maxLength
    ) {
      ctx.addIssue({
        code: z.ZodIssueCode.custom,
        message: "minLength must not be greater than maxLength",
      });
    }
  });

export interface InputValidationRef {
  format?: InputValidationFormat;
  minLength?: number;
  maxLength?: number;
  message?: string;
}

// The default message of a length rule.
function lengthMessage(min: number | undefined, max: number | undefined) {
  if (min !== undefined && max !== undefined) {
    return min === max
      ? `Please enter exactly ${min} characters`
      : `Please enter ${min} to ${max} characters`;
  }

  return min !== undefined
    ? `Please enter at least ${min} characters`
    : `Please enter at most ${max} characters`;
}

// Emits the two literal input props for a validation rule: the vetted regex and the (overridable) message. A length
// rule's regex is built from two validated integers only.
export function compileInputValidation(ref: InputValidationRef): {
  regex: string;
  errorMessage: string;
} {
  if (ref.format !== undefined) {
    const preset = INPUT_VALIDATION_FORMATS[ref.format];

    return {
      regex: preset.regex,
      errorMessage: ref.message ?? preset.message,
    };
  }

  const min = ref.minLength ?? 0;
  const max = ref.maxLength === undefined ? "" : String(ref.maxLength);

  return {
    regex: `^[\\s\\S]{${min},${max}}$`,
    errorMessage: ref.message ?? lengthMessage(ref.minLength, ref.maxLength),
  };
}

// A structured "disable this widget while the named input is invalid" wire — emits `{{ !<input>.isValid }}` onto the
// target's `isDisabled`, so e.g. a submit button greys out until the input passes its validation. The input name is
// a strict identifier, so the emitted expression cannot be broken out of. This is a cross-widget wire (a button
// referencing an input by name), so it is exposed only on the EDIT path (editPatch.ts), where the widget map exists
// to verify the referenced input's existence and type — not on the build-time widget spec.
export function compileDisableWhenInvalid(input: string): string {
  return `{{ !${input}.isValid }}`;
}

// A structured reference binding one field of a query's response to a SCALAR display slot (a text's content, an
// image's src) — the single-value sibling of tableDataRefSchema. Same strict identifier charsets, same emitter
// discipline: `{{ <query>.data?.<field> ?? "" }}`, blank until the query has run.
export const queryFieldRefSchema = z
  .object({ query: bindingIdentifier, field: responseFieldPath.optional() })
  .strict();

export type QueryFieldRef = z.infer<typeof queryFieldRefSchema>;

// The single emitter for scalar query-field display bindings. Both parts are schema-validated identifier paths, so
// the emitted expression cannot be broken out of. `?? ""` keeps the widget blank before the query has run.
export function compileQueryFieldBinding(ref: QueryFieldRef): string {
  const dataPath = ref.field
    ? `${ref.query}.data?.${ref.field}`
    : `${ref.query}.data`;

  return `{{ ${dataPath} ?? "" }}`;
}

// A structured reference to one column of a table's selected row — the display-binding half of the CRUD loop
// (detail views, edit-form prefill). Same charset as table column keys; the compiler emits bracket access with
// double quotes (`{{ Table1.selectedRow["col name"] }}`), and the charset admits no quote/backslash/brace, so the
// emitted expression cannot be broken out of.
const selectedRowColumn = z
  .string()
  .min(1)
  .max(100)
  .regex(
    /^[A-Za-z0-9_ ]+$/,
    "column names must be alphanumeric, underscore, or space",
  );

export const selectedRowRefSchema = z
  .object({ table: bindingIdentifier, column: selectedRowColumn })
  .strict();

export type SelectedRowRef = z.infer<typeof selectedRowRefSchema>;

// The single emitter for selected-row display bindings. Both parts are schema-validated charsets.
export function compileSelectedRowBinding(ref: SelectedRowRef): string {
  return `{{ ${ref.table}.selectedRow["${ref.column}"] }}`;
}

// --- Computed display values (B2). Closed vocabulary of tokens a text widget can show WITHOUT any query: the
// current date/time (named formats — the agent picks a NAME, the compiler owns the moment format literal), a
// count of a query's rows, or a concatenation of inert literals and structured refs. Every emitted part is either
// a compiler-owned literal, a JSON-escaped agent literal, or a strict-charset identifier path — the same
// injection guarantees as every other emitter.
export const COMPUTED_NOW_FORMATS = {
  dayOfWeek: "dddd",
  date: "LL",
  dateShort: "L",
  time: "LT",
  dateTime: "LLL",
  isoDate: "YYYY-MM-DD",
  monthYear: "MMMM YYYY",
} as const;

export type ComputedNowFormat = keyof typeof COMPUTED_NOW_FORMATS;

const COMPUTED_NOW_FORMAT_NAMES = Object.keys(COMPUTED_NOW_FORMATS) as [
  ComputedNowFormat,
  ...ComputedNowFormat[],
];

// --- Formula AST (C1). A closed, recursive expression vocabulary for numeric computation: literals, numeric
// coercions of the existing validated refs, and a whitelisted operator set. The agent supplies STRUCTURE, never
// expression text; the compiler owns every emitted character, so the no-raw-expressions invariant holds even
// though real arithmetic is now expressible ("temperature in Fahrenheit" without a workaround).
export const FORMULA_MAX_NODES = 25;
export const FORMULA_MAX_DEPTH = 6;
const FORMULA_OPS = [
  "add",
  "sub",
  "mul",
  "div",
  "round",
  "abs",
  "min",
  "max",
] as const;

export type FormulaOp = (typeof FORMULA_OPS)[number];
// A per-row cell reference — ONLY valid inside a computed table column, where the compiler evaluates the formula in
// a `.map((currentRow) => ...)` context. `{ cell: "price" }` compiles to `Number(currentRow["price"])`. Rejected in
// the text-widget value formula (no currentRow there) by validateFormula's default allowCell=false.
export interface CellRef {
  cell: string;
}
export type FormulaExpr =
  | number
  | QueryFieldRef
  | SelectedRowRef
  | CellRef
  | { op: FormulaOp; args: FormulaExpr[] };

export const formulaExprSchema: z.ZodType<FormulaExpr> = z.lazy(() =>
  z.union([
    // finite() rejects Infinity/NaN — JSON's 1e999 parses to Infinity and must not reach the emitter.
    z.number().finite(),
    queryFieldRefSchema,
    selectedRowRefSchema,
    z.object({ cell: columnKey }).strict(),
    z
      .object({
        op: z.enum(FORMULA_OPS),
        args: z.array(formulaExprSchema).min(1).max(8),
      })
      .strict(),
  ]),
);

// Arity/shape rules the recursive schema cannot express, plus the depth bound. `allowCell` gates the per-row cell
// leaf: only a computed table column supplies a currentRow context, so every other formula sink rejects it.
function formulaProblem(
  expr: FormulaExpr,
  depth: number,
  allowCell: boolean,
): string | undefined {
  if (depth > FORMULA_MAX_DEPTH) {
    return `formula nests deeper than ${FORMULA_MAX_DEPTH} levels`;
  }

  if (typeof expr === "object" && "cell" in expr && !allowCell) {
    return "a { cell } reference is only valid in a computed table column";
  }

  if (typeof expr === "number" || !("op" in expr)) return undefined;

  const arity = expr.args.length;

  if (
    (expr.op === "add" ||
      expr.op === "mul" ||
      expr.op === "min" ||
      expr.op === "max") &&
    arity < 2
  ) {
    return `'${expr.op}' needs at least 2 arguments`;
  }

  if ((expr.op === "sub" || expr.op === "div") && arity !== 2) {
    return `'${expr.op}' needs exactly 2 arguments`;
  }

  if (expr.op === "abs" && arity !== 1) return "'abs' needs exactly 1 argument";

  if (expr.op === "round") {
    if (arity > 2) return "'round' needs 1 or 2 arguments";

    const decimals = expr.args[1];

    if (
      arity === 2 &&
      (typeof decimals !== "number" ||
        !Number.isInteger(decimals) ||
        decimals < 0 ||
        decimals > 6)
    ) {
      return "'round' decimals must be an integer literal between 0 and 6";
    }
  }

  for (const arg of expr.args) {
    const problem = formulaProblem(arg, depth + 1, allowCell);

    if (problem !== undefined) return problem;
  }

  return undefined;
}

function formulaNodeCount(expr: FormulaExpr): number {
  if (typeof expr === "number" || !("op" in expr)) return 1;

  return (
    1 + expr.args.reduce((sum: number, arg) => sum + formulaNodeCount(arg), 0)
  );
}

export function validateFormula(
  expr: FormulaExpr,
  allowCell = false,
): string | undefined {
  if (formulaNodeCount(expr) > FORMULA_MAX_NODES) {
    return `formula exceeds ${FORMULA_MAX_NODES} nodes`;
  }

  return formulaProblem(expr, 1, allowCell);
}

// Emits the raw (unwrapped) expression. Refs are coerced through Number() so string cells/fields behave; every
// compound is parenthesized; round's operand is parenthesized so a bare literal never produces `1.toFixed(...)`.
function compileFormulaExpr(expr: FormulaExpr): string {
  if (typeof expr === "number") return String(expr);

  if ("query" in expr) {
    return `Number(${expr.query}.data${expr.field ? `?.${expr.field}` : ""})`;
  }

  if ("table" in expr) {
    return `Number(${expr.table}.selectedRow["${expr.column}"])`;
  }

  if ("cell" in expr) {
    // Per-row: valid only inside a computed column's `.map((currentRow) => ...)`. columnKey's charset admits no
    // quote/brace/backtick, so the bracket access cannot be broken out of.
    return `Number(currentRow["${expr.cell}"])`;
  }

  const args = expr.args.map(compileFormulaExpr);

  switch (expr.op) {
    case "add":
      return `(${args.join(" + ")})`;
    case "mul":
      return `(${args.join(" * ")})`;
    case "sub":
      return `(${args[0]} - ${args[1]})`;
    case "div":
      return `(${args[0]} / ${args[1]})`;
    case "abs":
      return `Math.abs(${args[0]})`;
    case "min":
      return `Math.min(${args.join(", ")})`;
    case "max":
      return `Math.max(${args.join(", ")})`;
    case "round": {
      const decimals = expr.args.length === 2 ? expr.args[1] : 0;

      // Defense-in-depth [COUNCIL: C1 security]: validateFormula guarantees this, but the emitter must
      // never trust a cast — a future caller skipping schema parse would otherwise emit "[object Object]".
      if (typeof decimals !== "number") {
        throw new Error("formula 'round' decimals must be a number literal");
      }

      return decimals === 0
        ? `Math.round(${args[0]})`
        : `Number((${args[0]}).toFixed(${decimals}))`;
    }
  }
}

// Every { table, column } ref inside a computed value (concat parts or formula leaves), so the edit path can run
// its dangling-table guard uniformly across token kinds.
export function computedValueTableRefs(value: ComputedValue): string[] {
  if ("concat" in value) {
    return value.concat.flatMap((part) =>
      "table" in part ? [part.table] : [],
    );
  }

  if ("formula" in value) {
    const walk = (expr: FormulaExpr): string[] => {
      if (typeof expr === "number") return [];

      if ("table" in expr) return [expr.table];

      if ("op" in expr) return expr.args.flatMap(walk);

      return [];
    };

    return walk(value.formula);
  }

  return [];
}

export const computedValueSchema = z.union([
  z
    .object({ formula: formulaExprSchema })
    .strict()
    .superRefine((value, ctx) => {
      const problem = validateFormula(value.formula);

      if (problem !== undefined) {
        ctx.addIssue({ code: z.ZodIssueCode.custom, message: problem });
      }
    }),
  z
    .object({
      now: z.object({ format: z.enum(COMPUTED_NOW_FORMAT_NAMES) }).strict(),
    })
    .strict(),
  z
    .object({
      count: z
        .object({
          query: bindingIdentifier,
          field: responseFieldPath.optional(),
        })
        .strict(),
    })
    .strict(),
  z
    .object({
      concat: z
        .array(
          z.union([
            z.object({ literal: safeText(200) }).strict(),
            selectedRowRefSchema,
            queryFieldRefSchema,
          ]),
        )
        .min(2)
        .max(5),
    })
    .strict(),
]);

export type ComputedValue = z.infer<typeof computedValueSchema>;

// The single emitter for computed text values. now: compiler-owned moment format literal; count: the guarded
// array-length read; concat: JSON.stringify makes agent literals inert (escapes quotes/backslashes), and the
// ref parts reuse the identifier-charset emission of their sibling emitters.
export function compileComputedValue(ref: ComputedValue): string {
  if ("now" in ref) {
    return `{{ moment().format('${COMPUTED_NOW_FORMATS[ref.now.format]}') }}`;
  }

  if ("formula" in ref) {
    // Finite-guarded: a not-yet-run query or a non-numeric cell renders blank, never NaN/Infinity.
    return `{{ ((v) => Number.isFinite(v) ? v : "")(${compileFormulaExpr(ref.formula)}) }}`;
  }

  if ("count" in ref) {
    const dataPath = ref.count.field
      ? `${ref.count.query}.data?.${ref.count.field}`
      : `${ref.count.query}.data`;

    return `{{ (${dataPath} ?? []).length }}`;
  }

  const parts = ref.concat.map((part) => {
    if ("literal" in part) return JSON.stringify(part.literal);

    if ("table" in part) return `${part.table}.selectedRow["${part.column}"]`;

    return part.field
      ? `${part.query}.data?.${part.field}`
      : `${part.query}.data`;
  });

  return `{{ [${parts.join(", ")}].join("") }}`;
}

// A reference to one field of the current list item, for a card-grid (List Widget V2) template slot. The card widget
// repeats a fixed template (image + title + subtitle) over a data source; each slot binds to
// `{{ currentItem["<field>"] }}`. Same charset as table columns (letters/digits/underscore/space) — admits no
// quote/brace/backtick, so the compiler-emitted bracket-access binding cannot be broken out of. The compiler authors
// the binding; the agent only names the field.
const itemField = z
  .string()
  .min(1)
  .max(100)
  .regex(
    /^[A-Za-z0-9_ ]+$/,
    "item field names must be alphanumeric, underscore, or space",
  );

// Emits `{{ currentItem["<field>"] }}` — the per-item binding for one card-template slot.
export function compileCurrentItemBinding(field: string): string {
  return `{{ currentItem["${field}"] }}`;
}

// Emits the list's `primaryKeys` binding. List Widget V2 requires a per-row key expression; we key by row index
// (`currentIndex`), which is always unique and assumes nothing about the data's shape. Only the widget's own name is
// interpolated (strict identifier), so the compiler-authored expression cannot be broken out of.
export function compilePrimaryKeys(listName: string): string {
  return `{{ ${listName}.listData.map((currentItem, currentIndex) => currentIndex) }}`;
}

// A value a widget's visibility can be gated on — e.g. a table shown only when a view toggle equals "Table" and a
// detail panel when it equals "Details", so one control switches between views. The control is a widget
// name; `equals` is a safe literal (no quotes/braces/backticks) emitted inside single quotes.
const controlValue = z
  .string()
  .min(1)
  .max(120)
  .regex(
    /^[A-Za-z0-9_ .-]+$/,
    "value may contain letters, numbers, spaces, and _ . -",
  );

// Three predicate forms, discriminated by their (disjoint, strict) keys: gate on a control's value, on a
// table having a selected row (detail panels/action buttons), or on an input holding text.
export const visibleWhenRefSchema = z.union([
  z.object({ control: bindingIdentifier, equals: controlValue }).strict(),
  z.object({ rowSelected: bindingIdentifier }).strict(),
  z.object({ notEmpty: bindingIdentifier }).strict(),
]);

export type VisibleWhenRef = z.infer<typeof visibleWhenRefSchema>;

// Emits `{{ <table>.selectedRowIndex !== -1 }}` — true only while a row is selected (the widget's own
// no-selection sentinel). Only a validated identifier is interpolated.
export function compileRowSelectedBinding(table: string): string {
  return `{{ ${table}.selectedRowIndex !== -1 }}`;
}

// Emits `{{ !!<input>.text }}` — true only while the input holds text. Only a validated identifier is
// interpolated.
export function compileNotEmptyBinding(input: string): string {
  return `{{ !!${input}.text }}`;
}

// Emits `{{ <control>.<valueProp> === '<equals>' }}`. valueProp is chosen by the compiler from the control's widget
// type (never agent-supplied), so only a validated identifier and a safe literal are interpolated.
export function compileVisibleWhenBinding(
  control: string,
  valueProp: string,
  equals: string,
): string {
  return `{{ ${control}.${valueProp} === '${equals}' }}`;
}

// Chart series: a named series of {x,y} points. Static data (x label is safe text, y is a number).
const chartPoint = z
  .object({ x: z.union([safeText(200), z.number()]), y: z.number() })
  .strict();
const chartSeries = z
  .object({
    name: safeText(200).optional(),
    points: z.array(chartPoint).max(1000).optional(),
  })
  .strict();

// M4 chart query source: bind a chart's single series to a named query's rows, mapping column `x`
// (category/label) and column `y` (numeric value) to {x,y} points. `x`/`y` are COLUMN-NAME refs — the exact same
// charset as itemField/selectedRowColumn (letters/digits/underscore/space) — NOT raw expressions. The compiler
// emits `row["<x>"]`/`row["<y>"]` bracket access with double quotes, and the charset admits no
// quote/bracket/brace/backtick/`$`/backslash, so the compiler-authored map expression cannot be broken out of.
const chartAxisColumn = z
  .string()
  .min(1)
  .max(100)
  .regex(
    /^[A-Za-z0-9_ ]+$/,
    "chart axis column names must be alphanumeric, underscore, or space",
  );

export const chartSourceRefSchema = z
  .object({
    query: bindingIdentifier,
    field: responseFieldPath.optional(),
    x: chartAxisColumn,
    y: chartAxisColumn,
    // Ch1: an optional series name when several query sources are combined into one chart (multi-series).
    name: safeText(200).optional(),
  })
  .strict();

export type ChartSourceRef = z.infer<typeof chartSourceRefSchema>;

// Ch1: a chart's query binding is either one source (one series) or an array of sources (multi-series).
export const chartSourceSchema = z.union([
  chartSourceRefSchema,
  z.array(chartSourceRefSchema).min(1).max(10),
]);

// The single emitter for a chart's data binding. Every interpolated part is a schema-validated identifier/column
// charset, so the expression cannot be broken out of. Optional chaining (`.data?.` ... `?.map(...) ?? []`) keeps the
// chart valid before the query has run (data undefined -> `[]`, no "undefined is not a function" throw), mirroring
// compileTableDataBinding's `?? []` guard. The leading head is the query identifier, so the linter resolves it
// against knownDataNames; `row` is an arrow-local, not a binding head.
export function compileChartDataBinding(ref: ChartSourceRef): string {
  const dataPath = ref.field
    ? `${ref.query}.data?.${ref.field}`
    : `${ref.query}.data`;

  return `{{ ${dataPath}?.map((row) => ({ x: row["${ref.x}"], y: row["${ref.y}"] })) ?? [] }}`;
}

const selectOption = z.object({
  label: safeText(200).pipe(z.string().min(1)),
  value: z.union([safeText(200), z.number()]),
});

// A recursive {label, value, children?} node for the tree-select widgets. Same safe label/value gate as
// selectOption; children nest the same shape. Depth is bounded implicitly by JSON payload limits.
export interface TreeOption {
  label: string;
  value: string | number;
  children?: TreeOption[];
}

const treeOption: z.ZodType<TreeOption> = z.lazy(() =>
  z
    .object({
      label: safeText(200).pipe(z.string().min(1)),
      value: z.union([safeText(200), z.number()]),
      children: z.array(treeOption).max(200).optional(),
    })
    .strict(),
);

// M4 select query source: bind a select's dropdown to a named query. SELECT_WIDGET derives its options from
// `sourceData` (a JS-evaluated array) keyed by `optionLabel`/`optionValue`. For a query source the compiler emits
// `sourceData: {{ <query>.data ?? [] }}` (reusing the table-data emitter) registered as a dynamic binding, plus
// `optionLabel`/`optionValue` as validated column-name LITERALS (not bindings). `label`/`value` use the same
// column-name charset as chart axes/card fields — no quote/brace/backtick — so nothing agent-supplied is
// eval-reachable. Query/field validation is shared with tableDataRefSchema so the two entry points cannot drift.
const optionColumn = z
  .string()
  .min(1)
  .max(100)
  .regex(
    /^[A-Za-z0-9_ ]+$/,
    "option label/value column names must be alphanumeric, underscore, or space",
  );

export const optionsSourceRefSchema = z
  .object({
    query: bindingIdentifier,
    field: responseFieldPath.optional(),
    label: optionColumn,
    value: optionColumn,
  })
  .strict();

export type OptionsSourceRef = z.infer<typeof optionsSourceRefSchema>;

// --- T1 table columns. A closed vocabulary for TableWidgetV2's primaryColumns: pick/label/type a data column, or
// add a per-row computed column. Every emitted character is compiler-owned; the agent supplies structure only.
// Safe display column types (a subset of the client's ColumnTypes) — all inert renderings of a cell value. Action
// columns (button/menuButton/iconButton/editActions) and inline-edit types are excluded: they need event wiring and
// are a separate effort.
export const TABLE_COLUMN_TYPES = [
  "text",
  "number",
  "date",
  "image",
  "video",
  "url",
  "boolean",
] as const;
export type TableColumnType = (typeof TABLE_COLUMN_TYPES)[number];

// Maps the safe spec type to the client's ColumnTypes literal.
const TABLE_COLUMN_TYPE_MAP: Record<TableColumnType, string> = {
  text: "text",
  number: "number",
  date: "date",
  image: "image",
  video: "video",
  url: "url",
  boolean: "checkbox",
};

export const tableColumnSchema = z
  .object({
    // The data field this column reads (also the derived column's id when `computed` is set).
    key: columnKey,
    // Header label; defaults to the key.
    label: safeText(200).optional(),
    // How the cell renders. Defaults to text (or number for a computed column).
    type: z.enum(TABLE_COLUMN_TYPES).optional(),
    // Hide the column (still present in data). Defaults visible.
    hidden: z.boolean().optional(),
    // A per-row numeric formula (uses { cell } leaves). Present ⇒ this is a DERIVED column, not a data column.
    computed: formulaExprSchema.optional(),
  })
  .strict()
  .superRefine((col, ctx) => {
    if (col.computed !== undefined) {
      const problem = validateFormula(col.computed, true);

      if (problem !== undefined) {
        ctx.addIssue({ code: z.ZodIssueCode.custom, message: problem });
      }
    }
  });

export type TableColumnSpec = z.infer<typeof tableColumnSchema>;

// Appsmith's column-id sanitizer (mirrors client sanitizeKey): non-word chars → "_", empty → "_", leading digit
// gets a "_" prefix. Duplicates within one table are disambiguated with a numeric suffix.
function sanitizeColumnId(key: string, taken: Set<string>): string {
  let id = key.replace(/[^\w]/g, "_");

  if (id.length === 0) id = "_";

  if (/\d/.test(id[0])) id = `_${id}`;

  let candidate = id;
  let n = 1;

  while (taken.has(candidate)) {
    candidate = `${id}${n}`;
    n += 1;
  }

  return candidate;
}

// SECURITY INVARIANT [council]: `widgetName` is emitted UNESCAPED into these bindings, so its injection-safety rests
// entirely on nameField's charset (`^[A-Za-z0-9_]+$`) validating spec.name before compile — the NameAllocator only
// de-dups, it does not sanitize. If nameField is ever loosened (e.g. spaces/punctuation for display names) these
// emitters would become a JS-injection sink in the viewer's eval worker. The "rejects a table name with
// metacharacters" test locks this invariant.

// The DSL binding for a DATA column: read currentRow[field] across the table's processed rows (self-name
// reference), mirroring the client's getDefaultColumnProperties computedValue.
function dataColumnComputedValue(
  widgetName: string,
  originalId: string,
): string {
  return `{{(() => { const tableData = ${widgetName}.processedTableData || []; return tableData.length > 0 ? tableData.map((currentRow, currentIndex) => (currentRow["${originalId}"])) : ${JSON.stringify(
    originalId,
  )} })()}}`;
}

// The DSL binding for a COMPUTED column: evaluate the finite-guarded formula per row.
function computedColumnComputedValue(
  widgetName: string,
  formula: FormulaExpr,
): string {
  return `{{(() => { const tableData = ${widgetName}.processedTableData || []; return tableData.map((currentRow, currentIndex) => (((v) => Number.isFinite(v) ? v : "")(${compileFormulaExpr(
    formula,
  )}))) })()}}`;
}

export interface BuiltTableColumns {
  primaryColumns: Record<string, unknown>;
  columnOrder: string[];
  // dynamicBindingPathList keys for every column's computedValue binding.
  bindingPaths: string[];
}

// One column's properties, the shape of the client's getDefaultColumnProperties (TableWidgetV2/widget/utilities.ts).
function columnProperties(column: {
  id: string;
  key: string;
  index: number;
  columnType: string;
  label: string;
  hidden: boolean;
  isDerived: boolean;
  computedValue: string;
}): Record<string, unknown> {
  return {
    allowCellWrapping: false,
    allowHeaderWrapping: false,
    allowSameOptionsInNewRow: true,
    index: column.index,
    width: 150,
    originalId: column.key,
    id: column.id,
    alias: column.key,
    horizontalAlignment: "LEFT",
    verticalAlignment: "CENTER",
    columnType: column.columnType,
    textColor: "#231F20",
    textSize: "0.875rem",
    fontStyle: "REGULAR",
    enableFilter: true,
    enableSort: true,
    isVisible: !column.hidden,
    isDisabled: false,
    isCellEditable: false,
    isEditable: false,
    isCellVisible: !column.hidden,
    isDerived: column.isDerived,
    label: column.label,
    isSaveVisible: true,
    isDiscardVisible: true,
    computedValue: column.computedValue,
    sticky: "",
    validation: {},
    currencyCode: "USD",
    decimals: 0,
    thousandSeparator: true,
    notation: "standard",
  };
}

// Button columns for patch_widgets addColumn (APP-16381). Their onClick is wired with wire_event `column`.
export const ACTION_COLUMN_TYPES = ["button", "iconButton"] as const;
export type ActionColumnType = (typeof ACTION_COLUMN_TYPES)[number];

export interface PatchColumnSpec {
  key: string;
  label?: string;
  type?: TableColumnType | ActionColumnType;
  hidden?: boolean;
  buttonLabel?: string;
  iconName?: string;
}

// One column added to an existing table. `existing` holds the table's column ids: the new id must not collide
// (refused rather than renamed, so the agent knows the id it wires), and it takes the next free index.
//   - A data column reads `currentRow[key]` like a built one.
//   - A button or icon-button column is DERIVED with an empty computedValue: the table deletes a non-derived column
//     whose key is missing from its data, and a button has no data of its own.
export function buildPatchColumn(
  col: PatchColumnSpec,
  widgetName: string,
  existing: { ids: ReadonlySet<string>; nextIndex: number },
): { id: string; properties: Record<string, unknown>; bindingPath?: string } {
  // The table name is emitted unescaped into computedValue: re-check it here (see the SECURITY INVARIANT above).
  if (!/^[A-Za-z0-9_]+$/.test(widgetName)) {
    throw new Error(`"${widgetName}" is not a valid table name`);
  }

  const id = sanitizeColumnId(col.key, new Set());

  if (
    PROTOTYPE_PROPERTY_NAMES.has(id) ||
    PROTOTYPE_PROPERTY_NAMES.has(col.key)
  ) {
    throw new Error(
      `column "${col.key}" collides with an Object.prototype property name`,
    );
  }

  if (existing.ids.has(id)) {
    throw new Error(
      `column "${id}" already exists on "${widgetName}"; use updateColumn`,
    );
  }

  const action = col.type === "button" || col.type === "iconButton";
  const properties = columnProperties({
    id,
    key: col.key,
    index: existing.nextIndex,
    columnType: action
      ? (col.type as string)
      : TABLE_COLUMN_TYPE_MAP[(col.type as TableColumnType) ?? "text"],
    label: col.label ?? col.key,
    hidden: col.hidden === true,
    isDerived: action,
    computedValue: action ? "" : dataColumnComputedValue(widgetName, col.key),
  });

  if (col.type === "button") {
    properties.buttonLabel = col.buttonLabel ?? col.label ?? col.key;
    properties.buttonVariant = "PRIMARY";
  }

  if (col.type === "iconButton") {
    properties.iconName = col.iconName ?? "add";
    properties.buttonVariant = "PRIMARY";
  }

  return action
    ? { id, properties }
    : { id, properties, bindingPath: `primaryColumns.${id}.computedValue` };
}

// Compile a table's column specs into primaryColumns/columnOrder + the binding paths. Called from compile.ts once
// the table's widgetName is allocated (computedValue self-references it), mirroring the list-widget precedent.
export function buildTableColumns(
  columns: TableColumnSpec[],
  widgetName: string,
): BuiltTableColumns {
  const primaryColumns: Record<string, unknown> = {};
  const columnOrder: string[] = [];
  const bindingPaths: string[] = [];
  const taken = new Set<string>();

  columns.forEach((col, index) => {
    const id = sanitizeColumnId(col.key, taken);

    taken.add(id);
    columnOrder.push(id);
    bindingPaths.push(`primaryColumns.${id}.computedValue`);

    const isDerived = col.computed !== undefined;
    const columnType = col.type
      ? TABLE_COLUMN_TYPE_MAP[col.type]
      : isDerived
        ? "number"
        : "text";

    primaryColumns[id] = columnProperties({
      id,
      key: col.key,
      index,
      columnType,
      label: col.label ?? col.key,
      hidden: col.hidden === true,
      isDerived,
      computedValue: isDerived
        ? computedColumnComputedValue(widgetName, col.computed as FormulaExpr)
        : dataColumnComputedValue(widgetName, col.key),
    });
  });

  return { primaryColumns, columnOrder, bindingPaths };
}

// Recursive: a container can hold child widgets. z.lazy handles the self-reference.
// The union is built by a function with an inferred return type, so widgetSpecDrift.test.ts can compare its
// fields with the hand-written WidgetSpec type. The exported schema keeps the WidgetSpec annotation.
export const widgetSpecVariants = () =>
  z.discriminatedUnion("type", [
    z
      .object({
        type: z.literal("text"),
        name: nameField,
        text: safeText(10000).optional(),
        // Display binding: one column of a table's selected row (detail views) OR one field of a query's
        // response (scalar readouts — "show the temperature from this API"). Both compiler-emitted; mutually
        // exclusive with static `text` (enforced in the template — a .refine here would break the discriminated
        // union, same as table data/source). The strict object shapes discriminate the union by key.
        source: z.union([selectedRowRefSchema, queryFieldRefSchema]).optional(),
        // Computed display value (no query needed): current date/time, a row count, or a concat of safe parts.
        // Compiler-emitted; mutually exclusive with `text` and `source` (enforced in the template).
        value: computedValueSchema.optional(),
        // Optional literal colors for badge/pill styling (validated grammar — hex/rgb/hsl/named only, no url()/binding).
        // textColor sets the font color; backgroundColor fills the widget (a solid pill).
        textColor: cssColor.optional(),
        backgroundColor: cssColor.optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("input"),
        name: nameField,
        label: safeText(200).optional(),
        inputType: z.enum(["TEXT", "NUMBER", "EMAIL", "PASSWORD"]).optional(),
        // Display binding: prefill the input from a table's selected row (edit forms). Compiler-emitted.
        defaultValue: selectedRowRefSchema.optional(),
        // Input validation from a named format (e.g. zipcode) — compiler emits a vetted regex + error message.
        validation: inputValidationSchema.optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("select"),
        name: nameField,
        label: safeText(200).optional(),
        options: z.array(selectOption).max(200).optional(),
        // M4: bind the dropdown to a named query instead of static options. Compiler emits a `sourceData` binding +
        // literal optionLabel/optionValue. Mutually exclusive with `options` (enforced in the template — a `.refine`
        // here would turn the arm into a ZodEffects, which z.discriminatedUnion rejects).
        optionsSource: optionsSourceRefSchema.optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("button"),
        name: nameField,
        text: safeText(200).optional(),
        // M4: run a named query on click. Compiler emits `{{ <query>.run() }}`; nothing raw is accepted.
        onClick: runRef.optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("image"),
        name: nameField,
        image: imageUrl.optional(),
        // Display binding: the image src from one field of a query's response. Compiler-emitted; mutually
        // exclusive with the static `image` (enforced in the template, like text's text/source).
        source: queryFieldRefSchema.optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("table"),
        name: nameField,
        // Static, literal rows only — never a free string registered as a dynamic binding (that was a live
        // injection hole).
        data: z.array(tableRow).max(1000).optional(),
        // M4: bind the table to a named query instead of static rows (compiler emits the query-data binding).
        // M5: OR to a store key accumulated by wire_event's appendToStore ({ store: '<key>' }).
        source: tableDataBindingSchema.optional(),
        // T1: explicit column config (type/label/visibility, or a per-row computed column). Omit to let the table
        // auto-derive columns from the data at runtime (the prior behaviour).
        columns: z.array(tableColumnSchema).max(100).optional(),
        placement: placementSchema.optional(),
      })
      // NOTE: `data` and `source` are mutually exclusive; enforced in the compiler (a `.refine` here would turn the
      // arm into a ZodEffects, which z.discriminatedUnion rejects).
      .strict(),
    z
      .object({
        type: z.literal("container"),
        name: nameField,
        children: z.array(widgetSpecSchema).max(50).optional(),
        // Optional literal fill for the container (validated color grammar — no url()/binding). Lets a group of
        // widgets sit on a colored card.
        backgroundColor: cssColor.optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("form"),
        name: nameField,
        // A form groups inputs with a submit button; children are the fields inside it.
        submitLabel: safeText(200).optional(),
        children: z.array(widgetSpecSchema).max(50).optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("modal"),
        name: nameField,
        title: safeText(200).optional(),
        children: z.array(widgetSpecSchema).max(50).optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("datepicker"),
        name: nameField,
        label: safeText(200).optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("chart"),
        name: nameField,
        title: safeText(200).optional(),
        // The fixed chart types — exactly the CHART_WIDGET's runtime allowedValues (propertyConfig.ts). SCATTER_CHART
        // is NOT here: it is an ECharts sub-type only reachable through CUSTOM_ECHART, and the widget rejects it as a
        // standalone chartType ("Disallowed value" — confirmed on live DP). CUSTOM_ECHART / CUSTOM_FUSION_CHART are
        // excluded as agent-authored raw chart config (the gated raw-code class), not the closed vocabulary.
        chartType: z
          .enum([
            "LINE_CHART",
            "BAR_CHART",
            "PIE_CHART",
            "COLUMN_CHART",
            "AREA_CHART",
          ])
          .optional(),
        series: z.array(chartSeries).max(10).optional(),
        // M4/Ch1: bind the chart to a named query's rows instead of static series — one source (single series) or
        // an array of sources (multi-series). Compiler emits mapped chartData bindings. Mutually exclusive with
        // `series` (enforced in the template — a `.refine` here would turn the arm into a ZodEffects, which
        // z.discriminatedUnion rejects).
        source: chartSourceSchema.optional(),
        // Ch1: axis/label config from a closed option set (all inert literal props).
        xAxisLabel: safeText(200).optional(),
        yAxisLabel: safeText(200).optional(),
        labelOrientation: z
          .enum(["auto", "slant", "rotate", "stagger"])
          .optional(),
        showDataLabels: z.boolean().optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("tabs"),
        name: nameField,
        // Each tab has a label and its own inner canvas of children.
        tabs: z
          .array(
            z
              .object({
                label: safeText(120),
                children: z.array(widgetSpecSchema).max(50).optional(),
              })
              .strict(),
          )
          .min(1)
          .max(10)
          .optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("list"),
        name: nameField,
        // A card grid (List Widget V2): a fixed template — image + title + subtitle — repeated over a data source.
        // Binding `source` to the SAME query as a table gives a shared table/cards view. The compiler emits the full
        // 4-level List-Widget-V2 DSL and every per-item binding; the agent only names the source query and which item
        // fields fill each slot.
        source: tableDataRefSchema,
        image: itemField.optional(),
        title: itemField,
        subtitle: itemField.optional(),
        pageSize: z.number().int().min(1).max(100).optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("checkbox"),
        name: nameField,
        label: safeText(200).optional(),
        // Initial checked state. A plain boolean literal — never a binding.
        defaultChecked: z.boolean().optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("switch"),
        name: nameField,
        label: safeText(200).optional(),
        // Initial on/off state. A plain boolean literal — never a binding.
        defaultChecked: z.boolean().optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("radio"),
        name: nameField,
        label: safeText(200).optional(),
        // Static single-select options, reusing the select's validated {label,value} shape (safe text / scalars).
        // RADIO_GROUP_WIDGET stores these in its plain `options` array — never a binding.
        options: z.array(selectOption).max(200).optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("multiselect"),
        name: nameField,
        label: safeText(200).optional(),
        // Static options, same validated {label,value} shape as select. Emitted as a literal `sourceData` array
        // (MULTI_SELECT_WIDGET_V2 defaults sourceData to a plain, non-JS array) — never a binding.
        options: z.array(selectOption).max(200).optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("filepicker"),
        name: nameField,
        label: safeText(200).optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("divider"),
        name: nameField,
        orientation: z.enum(["horizontal", "vertical"]).optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("progress"),
        name: nameField,
        // Percent complete (0-100). A plain literal — never a binding.
        value: z.number().min(0).max(100).optional(),
        // A busy/indeterminate bar with no fixed value.
        infinite: z.boolean().optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("circularprogress"),
        name: nameField,
        value: z.number().min(0).max(100).optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("rate"),
        name: nameField,
        max: z.number().int().min(1).max(10).optional(),
        defaultRate: z.number().min(0).optional(),
        allowHalf: z.boolean().optional(),
        readOnly: z.boolean().optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("iconbutton"),
        name: nameField,
        // A Blueprint icon name (kebab-case identifier); emitted as a literal prop, never a binding.
        icon: iconName.optional(),
        variant: z.enum(["PRIMARY", "SECONDARY", "TERTIARY"]).optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("currencyinput"),
        name: nameField,
        label: safeText(200).optional(),
        placeholder: safeText(200).optional(),
        // Plain numeric default; emitted as a literal defaultText string, never a binding.
        defaultValue: z.number().optional(),
        // Fractional digits shown (0-6). CURRENCY_INPUT_WIDGET clamps beyond that.
        decimals: z.number().int().min(0).max(6).optional(),
        // ISO 4217 currency code (e.g. "USD"). Charset-gated to letters only so it stays a literal prop.
        currencyCode: z
          .string()
          .length(3)
          .regex(/^[A-Za-z]{3}$/, "currencyCode must be a 3-letter ISO code")
          .optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("phoneinput"),
        name: nameField,
        label: safeText(200).optional(),
        placeholder: safeText(200).optional(),
        // Plain phone-string default; emitted as a literal defaultText, never a binding.
        defaultValue: safeText(40).optional(),
        // Auto-format the entered number to the dial code's national format.
        allowFormatting: z.boolean().optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("numberslider"),
        name: nameField,
        label: safeText(200).optional(),
        min: z.number().optional(),
        max: z.number().optional(),
        step: z.number().positive().optional(),
        defaultValue: z.number().optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("categoryslider"),
        name: nameField,
        label: safeText(200).optional(),
        // The ordered category stops; each {label,value} is emitted as a literal, never a binding.
        options: z.array(selectOption).min(2).max(50).optional(),
        // Must match one of the option values; validated at compile time.
        defaultValue: safeText(200).optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("rangeslider"),
        name: nameField,
        label: safeText(200).optional(),
        min: z.number().optional(),
        max: z.number().optional(),
        step: z.number().positive().optional(),
        defaultStart: z.number().optional(),
        defaultEnd: z.number().optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("checkboxgroup"),
        name: nameField,
        label: safeText(200).optional(),
        // Static {label,value} options, emitted as a literal array — never a binding.
        options: z.array(selectOption).min(1).max(200).optional(),
        // Values pre-checked on load; each must match an option value.
        defaultSelected: z.array(safeText(200)).max(200).optional(),
        // Lay the boxes out horizontally (true) or stacked (false).
        inline: z.boolean().optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("switchgroup"),
        name: nameField,
        label: safeText(200).optional(),
        options: z.array(selectOption).min(1).max(200).optional(),
        defaultSelected: z.array(safeText(200)).max(200).optional(),
        inline: z.boolean().optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("menubutton"),
        name: nameField,
        label: safeText(200).optional(),
        variant: z.enum(["PRIMARY", "SECONDARY", "TERTIARY"]).optional(),
        // The dropdown's menu items. Each label is a literal; per-item click actions are not wired here (a later
        // wire_event step targets them), so the menu is inert on creation.
        items: z
          .array(z.object({ label: safeText(200) }).strict())
          .min(1)
          .max(50)
          .optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("buttongroup"),
        name: nameField,
        orientation: z.enum(["horizontal", "vertical"]).optional(),
        variant: z.enum(["PRIMARY", "SECONDARY", "TERTIARY"]).optional(),
        // The buttons in the group. icon is a kebab-case Blueprint name (literal prop). Click actions are wired
        // later via wire_event, so the buttons are inert on creation.
        buttons: z
          .array(
            z
              .object({ label: safeText(200), icon: iconName.optional() })
              .strict(),
          )
          .min(1)
          .max(50)
          .optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("camera"),
        name: nameField,
        // Photo capture ("CAMERA") or video recording ("VIDEO").
        mode: z.enum(["CAMERA", "VIDEO"]).optional(),
        // Mirror the live preview (selfie view).
        mirrored: z.boolean().optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("audiorecorder"),
        name: nameField,
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("codescanner"),
        name: nameField,
        label: safeText(200).optional(),
        // ALWAYS_ON keeps the scanner live; CLICK_TO_SCAN opens it on a button press.
        scanMode: z.enum(["ALWAYS_ON", "CLICK_TO_SCAN"]).optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("map"),
        name: nameField,
        // Initial camera center. Plain numeric lat/long — never a binding. (Needs a tenant Google Maps API key
        // configured in admin settings to render; that is org config, not an authoring concern.)
        center: z
          .object({
            lat: z.number().min(-90).max(90),
            long: z.number().min(-180).max(180),
          })
          .strict()
          .optional(),
        // Appsmith's 0-100 zoom scale (not the raw Google zoom level).
        zoom: z.number().min(0).max(100).optional(),
        // Static pins; each title is a literal (safeText), coords are plain numbers.
        markers: z
          .array(
            z
              .object({
                lat: z.number().min(-90).max(90),
                long: z.number().min(-180).max(180),
                title: safeText(200).optional(),
              })
              .strict(),
          )
          .max(200)
          .optional(),
        enableSearch: z.boolean().optional(),
        allowZoom: z.boolean().optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("mapchart"),
        name: nameField,
        title: safeText(200).optional(),
        // The geographic region rendered.
        region: z
          .enum([
            "WORLD",
            "WORLD_WITH_ANTARCTICA",
            "EUROPE",
            "NORTH_AMERICA",
            "SOURTH_AMERICA",
            "ASIA",
            "OCEANIA",
            "AFRICA",
            "USA",
          ])
          .optional(),
        // Per-region values. `id` is a region code (e.g. "NA", "US-CA"); emitted as a literal, never a binding.
        data: z
          .array(
            z
              .object({
                id: z
                  .string()
                  .min(1)
                  .max(20)
                  .regex(
                    /^[A-Za-z0-9-]+$/,
                    "region id must be an alphanumeric code",
                  ),
                value: z.number(),
                label: safeText(200).optional(),
              })
              .strict(),
          )
          .max(500)
          .optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("singleselecttree"),
        name: nameField,
        label: safeText(200).optional(),
        // A nested {label,value,children?} tree; emitted as a literal array, never a binding.
        options: z.array(treeOption).min(1).max(200).optional(),
        // The value pre-selected on load; must match one option value.
        defaultValue: safeText(200).optional(),
        // Expand every branch on load.
        expandAll: z.boolean().optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("multiselecttree"),
        name: nameField,
        label: safeText(200).optional(),
        options: z.array(treeOption).min(1).max(200).optional(),
        // Values pre-selected on load; each must match an option value.
        defaultSelected: z.array(safeText(200)).max(200).optional(),
        expandAll: z.boolean().optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("iframe"),
        name: nameField,
        // The embedded page URL (http/https only; srcDoc/raw HTML is deliberately unsupported).
        source: safeUrl(),
        // A caption shown above the frame.
        title: safeText(200).optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("video"),
        name: nameField,
        url: safeUrl(),
        autoPlay: z.boolean().optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("audio"),
        name: nameField,
        url: safeUrl(),
        autoPlay: z.boolean().optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("documentviewer"),
        name: nameField,
        // A URL to a PDF/DOCX/etc. rendered by the viewer.
        url: safeUrl(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("richtext"),
        name: nameField,
        label: safeText(200).optional(),
        // Plain-text initial content. The RTE renders defaultText as HTML, so agent-authored markup is NOT
        // accepted — the value is gated to reject `<`/`>` (no tags) plus binding syntax. Users author rich content
        // at runtime; the agent only seeds plain text.
        defaultValue: safeText(5000)
          .refine((v) => !/[<>]/.test(v), {
            message: "richtext default must be plain text (no HTML tags)",
          })
          .optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("jsonform"),
        name: nameField,
        title: safeText(200).optional(),
        // The form's source data shape: a flat object of field → scalar. The client auto-generates a field per key
        // (autoGenerateForm). Emitted as a literal JSON sourceData string — never a binding.
        data: z.record(columnKey, scalarCell).optional(),
        submitLabel: safeText(120).optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
    z
      .object({
        type: z.literal("statbox"),
        name: nameField,
        // The KPI card's caption, headline value, and optional trend/subtext + corner icon. Composite blueprint —
        // the compiler emits the inner TEXT/TEXT/ICON_BUTTON/TEXT children.
        title: safeText(200).optional(),
        value: safeText(200).optional(),
        subtext: safeText(200).optional(),
        icon: iconName.optional(),
        placement: placementSchema.optional(),
      })
      .strict(),
  ]);

export const widgetSpecSchema: z.ZodType<WidgetSpec> =
  z.lazy(widgetSpecVariants);

export interface PlacementSpec {
  after?: string;
  inside?: string;
}

export type TableCell = string | number | boolean | null;
export type TableRow = Record<string, TableCell>;

export type WidgetSpec =
  | {
      type: "text";
      name?: string;
      text?: string;
      source?: SelectedRowRef | QueryFieldRef;
      value?: ComputedValue;
      textColor?: string;
      backgroundColor?: string;
      placement?: PlacementSpec;
    }
  | {
      type: "input";
      name?: string;
      label?: string;
      inputType?: "TEXT" | "NUMBER" | "EMAIL" | "PASSWORD";
      defaultValue?: SelectedRowRef;
      validation?: InputValidationRef;
      placement?: PlacementSpec;
    }
  | {
      type: "select";
      name?: string;
      label?: string;
      options?: { label: string; value: string | number }[];
      optionsSource?: OptionsSourceRef;
      placement?: PlacementSpec;
    }
  | {
      type: "button";
      name?: string;
      text?: string;
      onClick?: { run: string };
      placement?: PlacementSpec;
    }
  | {
      type: "image";
      name?: string;
      image?: string;
      source?: QueryFieldRef;
      placement?: PlacementSpec;
    }
  | {
      type: "table";
      name?: string;
      data?: TableRow[];
      source?: TableDataBinding;
      columns?: TableColumnSpec[];
      placement?: PlacementSpec;
    }
  | {
      type: "container";
      name?: string;
      children?: WidgetSpec[];
      backgroundColor?: string;
      placement?: PlacementSpec;
    }
  | {
      type: "form";
      name?: string;
      submitLabel?: string;
      children?: WidgetSpec[];
      placement?: PlacementSpec;
    }
  | {
      type: "modal";
      name?: string;
      title?: string;
      children?: WidgetSpec[];
      placement?: PlacementSpec;
    }
  | {
      type: "datepicker";
      name?: string;
      label?: string;
      placement?: PlacementSpec;
    }
  | {
      type: "chart";
      name?: string;
      title?: string;
      chartType?:
        | "LINE_CHART"
        | "BAR_CHART"
        | "PIE_CHART"
        | "COLUMN_CHART"
        | "AREA_CHART";
      series?: {
        name?: string;
        points?: { x: string | number; y: number }[];
      }[];
      source?: ChartSourceRef | ChartSourceRef[];
      xAxisLabel?: string;
      yAxisLabel?: string;
      labelOrientation?: "auto" | "slant" | "rotate" | "stagger";
      showDataLabels?: boolean;
      placement?: PlacementSpec;
    }
  | {
      type: "tabs";
      name?: string;
      tabs?: { label: string; children?: WidgetSpec[] }[];
      placement?: PlacementSpec;
    }
  | {
      type: "list";
      name?: string;
      source: TableDataRef;
      image?: string;
      title: string;
      subtitle?: string;
      pageSize?: number;
      placement?: PlacementSpec;
    }
  | {
      type: "checkbox";
      name?: string;
      label?: string;
      defaultChecked?: boolean;
      placement?: PlacementSpec;
    }
  | {
      type: "switch";
      name?: string;
      label?: string;
      defaultChecked?: boolean;
      placement?: PlacementSpec;
    }
  | {
      type: "radio";
      name?: string;
      label?: string;
      options?: { label: string; value: string | number }[];
      placement?: PlacementSpec;
    }
  | {
      type: "multiselect";
      name?: string;
      label?: string;
      options?: { label: string; value: string | number }[];
      placement?: PlacementSpec;
    }
  | {
      type: "filepicker";
      name?: string;
      label?: string;
      placement?: PlacementSpec;
    }
  | {
      type: "divider";
      name?: string;
      orientation?: string;
      placement?: PlacementSpec;
    }
  | {
      type: "progress";
      name?: string;
      value?: number;
      infinite?: boolean;
      placement?: PlacementSpec;
    }
  | {
      type: "circularprogress";
      name?: string;
      value?: number;
      placement?: PlacementSpec;
    }
  | {
      type: "rate";
      name?: string;
      max?: number;
      defaultRate?: number;
      allowHalf?: boolean;
      readOnly?: boolean;
      placement?: PlacementSpec;
    }
  | {
      type: "iconbutton";
      name?: string;
      icon?: string;
      variant?: string;
      placement?: PlacementSpec;
    }
  | {
      type: "currencyinput";
      name?: string;
      label?: string;
      placeholder?: string;
      defaultValue?: number;
      decimals?: number;
      currencyCode?: string;
      placement?: PlacementSpec;
    }
  | {
      type: "phoneinput";
      name?: string;
      label?: string;
      placeholder?: string;
      defaultValue?: string;
      allowFormatting?: boolean;
      placement?: PlacementSpec;
    }
  | {
      type: "numberslider";
      name?: string;
      label?: string;
      min?: number;
      max?: number;
      step?: number;
      defaultValue?: number;
      placement?: PlacementSpec;
    }
  | {
      type: "categoryslider";
      name?: string;
      label?: string;
      options?: { label: string; value: string | number }[];
      defaultValue?: string;
      placement?: PlacementSpec;
    }
  | {
      type: "rangeslider";
      name?: string;
      label?: string;
      min?: number;
      max?: number;
      step?: number;
      defaultStart?: number;
      defaultEnd?: number;
      placement?: PlacementSpec;
    }
  | {
      type: "checkboxgroup";
      name?: string;
      label?: string;
      options?: { label: string; value: string | number }[];
      defaultSelected?: string[];
      inline?: boolean;
      placement?: PlacementSpec;
    }
  | {
      type: "switchgroup";
      name?: string;
      label?: string;
      options?: { label: string; value: string | number }[];
      defaultSelected?: string[];
      inline?: boolean;
      placement?: PlacementSpec;
    }
  | {
      type: "menubutton";
      name?: string;
      label?: string;
      variant?: string;
      items?: { label: string }[];
      placement?: PlacementSpec;
    }
  | {
      type: "buttongroup";
      name?: string;
      orientation?: string;
      variant?: string;
      buttons?: { label: string; icon?: string }[];
      placement?: PlacementSpec;
    }
  | {
      type: "camera";
      name?: string;
      mode?: string;
      mirrored?: boolean;
      placement?: PlacementSpec;
    }
  | {
      type: "audiorecorder";
      name?: string;
      placement?: PlacementSpec;
    }
  | {
      type: "codescanner";
      name?: string;
      label?: string;
      scanMode?: string;
      placement?: PlacementSpec;
    }
  | {
      type: "map";
      name?: string;
      center?: { lat: number; long: number };
      zoom?: number;
      markers?: { lat: number; long: number; title?: string }[];
      enableSearch?: boolean;
      allowZoom?: boolean;
      placement?: PlacementSpec;
    }
  | {
      type: "mapchart";
      name?: string;
      title?: string;
      region?: string;
      data?: { id: string; value: number; label?: string }[];
      placement?: PlacementSpec;
    }
  | {
      type: "singleselecttree";
      name?: string;
      label?: string;
      options?: TreeOption[];
      defaultValue?: string;
      expandAll?: boolean;
      placement?: PlacementSpec;
    }
  | {
      type: "multiselecttree";
      name?: string;
      label?: string;
      options?: TreeOption[];
      defaultSelected?: string[];
      expandAll?: boolean;
      placement?: PlacementSpec;
    }
  | {
      type: "iframe";
      name?: string;
      source: string;
      title?: string;
      placement?: PlacementSpec;
    }
  | {
      type: "video";
      name?: string;
      url: string;
      autoPlay?: boolean;
      placement?: PlacementSpec;
    }
  | {
      type: "audio";
      name?: string;
      url: string;
      autoPlay?: boolean;
      placement?: PlacementSpec;
    }
  | {
      type: "documentviewer";
      name?: string;
      url: string;
      placement?: PlacementSpec;
    }
  | {
      type: "richtext";
      name?: string;
      label?: string;
      defaultValue?: string;
      placement?: PlacementSpec;
    }
  | {
      type: "jsonform";
      name?: string;
      title?: string;
      data?: Record<string, TableCell>;
      submitLabel?: string;
      placement?: PlacementSpec;
    }
  | {
      type: "statbox";
      name?: string;
      title?: string;
      value?: string;
      subtext?: string;
      icon?: string;
      placement?: PlacementSpec;
    };

export const pageSpecSchema = z
  .object({
    name: z
      .string()
      .trim()
      .min(1)
      .max(64)
      .regex(/^[A-Za-z0-9_ ]+$/, "page name must be alphanumeric"),
    widgets: z.array(widgetSpecSchema).min(1).max(100),
  })
  .strict();

export type PageSpec = z.infer<typeof pageSpecSchema>;

// App-level theme tokens. Strict formats (hex color, numeric+unit radius, a safe font-name charset) so no token can
// carry expression/injection syntax into widget style props.
export const themeSchema = z
  .object({
    primaryColor: z
      .string()
      .regex(/^#[0-9A-Fa-f]{3,8}$/, "primaryColor must be a hex color")
      .optional(),
    borderRadius: z
      .string()
      .regex(
        /^\d+(\.\d+)?(px|rem|em)$/,
        "borderRadius must be like 8px or 0.5rem",
      )
      .optional(),
    fontFamily: z
      .string()
      .max(60)
      .regex(/^[A-Za-z0-9 ,'-]+$/, "fontFamily has unexpected characters")
      .optional(),
  })
  .strict();

export type Theme = z.infer<typeof themeSchema>;

export const appSpecSchema = z
  .object({
    // Defense-in-depth: the app name isn't eval-reachable, but no agent string escapes the no-raw-expression rule.
    name: safeText(99).pipe(z.string().trim().min(1)),
    theme: themeSchema.optional(),
    pages: z.array(pageSpecSchema).min(1).max(20),
  })
  .strict();

export type AppSpec = z.infer<typeof appSpecSchema>;

// The edit contract: add widgets to an existing page.
export const editSpecSchema = z
  .object({
    add: z.array(widgetSpecSchema).min(1).max(50),
  })
  .strict();

export type EditSpec = z.infer<typeof editSpecSchema>;
