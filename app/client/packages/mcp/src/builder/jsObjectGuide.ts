import {
  EXPR_MAX_DEPTH,
  EXPR_MAX_NODES,
  FN_ARITY,
  type Fn,
  GROUP_BY_MAX_GROUPS,
  ITEM_FNS,
  LITERAL_TAIL,
  type Op,
  OP_ARITY,
  OPS,
  PARAMS_MAX,
  SEPARATOR_NAMES,
  type SeparatorName,
  REPEAT_MAX,
  STEP_MAX_DEPTH,
  STEPS_MAX,
  WAIT_MAX_MS,
} from "./jsExpr.js";
import type { JsObjectDefinition } from "./jsObject.js";

// The `js-objects` guide (get_guide slug / appsmith://guide/js-objects). The vocabulary tables are RENDERED from the
// grammar's own exports (FN_ARITY, OPS, SEPARATOR_NAMES, ITEM_FNS, LITERAL_TAIL, the bounds), and the per-name
// descriptions below are typed as Record<Fn | Op | SeparatorName, string>, so adding a function without describing
// it fails type-checking and the guide can never list something the compiler does not accept. The worked examples
// are real definitions that jsObjectGuide.test.ts parses and compiles.
//
// The "everyday Appsmith JavaScript" section maps the idioms the Ask AI assistant teaches (server resources
// ai-references/javascript-reference.md and common-issues.md: Query.run with params, storeValue / appsmith.store,
// showAlert, navigateTo, try/catch, new Date, parseInt, optional chaining, .map) onto grammar shapes, so an agent
// that learned Appsmith from those documents lands on the right structure. Keep the two in step when either changes.

const FN_DESCRIPTIONS: Record<Fn, string> = {
  trim: "String(x).trim(), empty for null",
  lower: "lower-case the string",
  upper: "upper-case the string",
  length: "length of a string or array (0 for null)",
  concat: "join 2–8 values as strings",
  startsWith: "string starts with the second value",
  endsWith: "string ends with the second value",
  includes: "array contains the second value",
  split:
    "split a string; second arg is `{ sep }` (named) or a literal of at most 10 characters",
  stripPrefix: "remove a literal prefix if present",
  stripSuffix: "remove a literal suffix if present",
  replaceAll: "replace every literal occurrence with a literal",
  number: "Number(x)",
  string: "String(x), empty for null",
  boolean: "Boolean(x)",
  isEmpty: "true for null, undefined, empty string, or empty array",
  round:
    "round to the nearest integer, or to a literal number of decimals (0–20)",
  abs: "absolute value",
  min: "smallest of 2–8 numbers",
  max: "largest of 2–8 numbers",
  date: "new Date(x)",
  now: "the current date-time",
  isoString: "ISO 8601 text of a date value",
  isValidDate: "whether x parses as a date",
  unique: "array with duplicates removed",
  join: "join an array with a literal separator",
  first: "first element of an array",
  last: "last element of an array",
  map: "array of the per-item expression",
  filter: "elements whose per-item expression is truthy",
  some: "whether any per-item expression is truthy",
  every: "whether every per-item expression is truthy",
  find: "first element whose per-item expression is truthy",
  get: "read a literal key of an object (`x?.[key]`); the key is a plain identifier, never a prototype name",
  coalesce: "first non-null of 2–4 values",
  sortBy:
    'a sorted copy of a list of rows by a literal key (a plain identifier, never a prototype name), `"asc"` or `"desc"`: numbers, then dates, then text in the viewer\'s locale order, with empty and other values last either way. Text that looks like a number (`"10"`, common for numeric SQL columns) sorts as text, so `map` it through `number` first. For a large query, bind a widget to `slice` or `groupBy` output, not the whole sorted copy',
  slice:
    "part of a list, from a start index to an optional end index (cut to whole numbers; negative counts from the end)",
  sum: 'total of a list\'s numbers; numeric text counts, and null, empty text, booleans and objects are skipped (0 for an empty list). To total one column, `sum` a `map` of `{ "fn": "get", "args": [{ "item": true }, "amount"] }`',
  avg: "average of a list's numbers, skipping values as `sum` does (null for an empty list)",
  groupBy: `one \`{ key, value }\` row per distinct value of a literal key (a plain identifier, never a prototype name), in first-seen order; the third arg is \`{ "count": true }\`, \`{ "sum": "field" }\` or \`{ "avg": "field" }\` (a literal, plain field); at most ${GROUP_BY_MAX_GROUPS.toLocaleString("en-US")} groups, after which it throws`,
  dateBucket:
    'the start of a date\'s UTC `"day"`, ISO `"week"` (Monday) or `"month"`, as `YYYY-MM-DD` text (null for a missing or invalid date). Text without a time zone is read in the viewer\'s local time, so send ISO text with `Z` or an offset',
  addDays:
    "a date plus a whole number of days (negative goes back), in the viewer's local time; null for a missing or invalid date",
  addMonths:
    "a date plus whole months; the day is cut to the month's last day (31 January + 1 month is the last day of February)",
  addYears:
    "a date plus whole years, cut the same way (29 February + 1 year is 28 February)",
  startOfDay: "local midnight of a date",
  diffDays:
    "whole calendar days from the first date to the second (negative when the second is earlier)",
  isoDate:
    "a date as local `YYYY-MM-DD` text, for display or a date column; null for a missing or invalid date",
  concatArrays:
    "two to eight lists joined into one, in order; a value that is not a list counts as empty. Use it to add a page of results to the rows so far",
  flatten:
    "a list with one level of nesting removed (`[[1, 2], 3]` gives `[1, 2, 3]`); a value that is not a list gives an empty list",
  replaceTokens:
    "text with `[[name]]` or `[[name|fallback]]` placeholders, filled from the keys of an object given second. The name becomes a key the way parseCsv names its columns (lower case, other characters than a-z and 0-9 as `_`), so `[[First name|there]]` reads the key `first_name`, and a row of parseCsv fills the placeholders of its own columns. A missing, null or empty value gives the fallback, or nothing",
  parseCsv:
    'CSV text as a list of rows, one object for each row, keyed by the header row. Each header becomes a key in lower case with other characters than a-z and 0-9 as `_`, so the columns `Email` and `First name` give `[{ "email": "a@x.io", "first_name": "Ada" }]` and `get` can read them. Quoted cells may hold commas, line breaks and doubled quotes; empty rows are skipped; every value is text. Two headers that give the same key throw, and so does text over 5,000,000 characters',
  contains: "text contains the second text (`includes` is for lists)",
  isEmail:
    "the value is text with the shape of one email address (`name@domain.tld`, no spaces, at most 254 characters). It does not prove that the address exists",
  toJson:
    'a value as JSON text (`{"a":1}`), for a request value that an API reads as JSON; a missing value gives `"null"`',
  formatDate:
    'a date as display text from a literal pattern, in UTC unless a literal IANA time zone is given third (`"America/New_York"`). Tokens: `yyyy` `yy` (year), `MMMM` `MMM` `MM` `M` (month: November, Nov, 11, 11), `dd` `d` (day), `EEEE` `EEE` (weekday: Monday, Mon), `HH` `H` (24-hour), `hh` `h` (12-hour), `mm` (minutes), `ss` (seconds), `a` (AM or PM), `z` (zone name such as UTC or EST). Spaces and `, . : / ( ) -` print as they are; quote other text, as in `"MMM d, yyyy \'at\' h:mm a"`. `YYYY-MM-DD` text prints as that calendar day in any zone. Null for a missing or invalid date. Each call costs about 40 microseconds, so for a large table prefer the table column\'s own date format over formatDate inside map',
};

const OP_DESCRIPTIONS: Record<Op, string> = {
  add: "a + b + … (numbers add, strings concatenate)",
  sub: "a - b",
  mul: "a * b * …",
  div: "a / b",
  mod: "a % b",
  neg: "-a",
  eq: "a === b",
  ne: "a !== b",
  gt: "a > b",
  gte: "a >= b",
  lt: "a < b",
  lte: "a <= b",
  and: "a && b && …",
  or: "a || b || …",
  not: "!a",
};

const SEPARATOR_DESCRIPTIONS: Record<SeparatorName, string> = {
  comma: "a comma (trim each item afterwards)",
  newline: "a line break",
  commaOrNewline: "any run of commas and line breaks (pasted lists)",
  whitespace: "any run of whitespace",
  semicolon: "a semicolon",
  pipe: "a vertical bar",
};

export const FN_GROUPS: { title: string; names: Fn[] }[] = [
  {
    title: "Strings",
    names: [
      "trim",
      "lower",
      "upper",
      "length",
      "concat",
      "startsWith",
      "endsWith",
      "split",
      "stripPrefix",
      "stripSuffix",
      "replaceAll",
      "contains",
      "isEmail",
      "replaceTokens",
      "parseCsv",
    ],
  },
  {
    title: "Conversions and checks",
    names: [
      "number",
      "string",
      "boolean",
      "isEmpty",
      "coalesce",
      "get",
      "toJson",
    ],
  },
  { title: "Numbers", names: ["round", "abs", "min", "max"] },
  {
    title: "Dates",
    names: [
      "date",
      "now",
      "isoString",
      "isValidDate",
      "dateBucket",
      "addDays",
      "addMonths",
      "addYears",
      "startOfDay",
      "diffDays",
      "isoDate",
      "formatDate",
    ],
  },
  {
    title: "Arrays",
    names: [
      "includes",
      "unique",
      "concatArrays",
      "flatten",
      "join",
      "first",
      "last",
      "map",
      "filter",
      "some",
      "every",
      "find",
    ],
  },
  {
    title: "Sorting and summarising rows",
    names: ["sortBy", "slice", "sum", "avg", "groupBy"],
  },
];

// Every worked example is a complete, valid definition; the test suite parses and compiles each one.
export const JS_OBJECT_GUIDE_EXAMPLES: {
  title: string;
  what: string;
  definition: JsObjectDefinition;
}[] = [
  {
    title: "Refresh a table (the original run-only form)",
    what: "A function with no logic: run a query, then run another. Still accepted unchanged.",
    definition: {
      functions: [
        {
          name: "refresh",
          run: [{ query: "GetOrders" }],
          returns: { finished: true },
        },
      ],
    },
  },
  {
    title: "A weekly count for a chart",
    what: 'Counts the rows of the `Tickets` query per ISO week (UTC, starting Monday), oldest week first. Bind a chart to `{{ Stats.weekly() }}`: each row is `{ key: "2026-10-26", value: 12 }`. A row whose date is missing or invalid lands in a `null` week, sorted last.',
    definition: {
      functions: [
        {
          name: "weekly",
          returns: {
            fn: "sortBy",
            args: [
              {
                fn: "groupBy",
                args: [
                  {
                    fn: "map",
                    args: [
                      { query: "Tickets" },
                      {
                        object: {
                          week: {
                            fn: "dateBucket",
                            args: [
                              {
                                fn: "get",
                                args: [{ item: true }, "created_at"],
                              },
                              "week",
                            ],
                          },
                        },
                      },
                    ],
                  },
                  "week",
                  { count: true },
                ],
              },
              "key",
              "asc",
            ],
          },
        },
      ],
    },
  },
  {
    title: "Split a pasted list: trim, drop blanks, dedupe",
    what: "Equivalent to `[...new Set(value.split(/[\\r\\n,]+/).map(s => s.trim()).filter(Boolean))]`. Note `not` is an op, `isEmpty` is a fn, and `{ item: true }` is the per-element value inside map / filter.",
    definition: {
      functions: [
        {
          name: "splitLines",
          params: ["value"],
          returns: {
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
                        args: [{ param: "value" }, { sep: "commaOrNewline" }],
                      },
                      { fn: "trim", args: [{ item: true }] },
                    ],
                  },
                  {
                    op: "not",
                    args: [{ fn: "isEmpty", args: [{ item: true }] }],
                  },
                ],
              },
            ],
          },
        },
      ],
    },
  },
  {
    title: "Normalise domains: strip a leading @, lower-case, dedupe",
    what: '`"@Acme.com, acme.com"` becomes `["acme.com"]`. Deduplication happens after normalisation because `unique` is the outermost call.',
    definition: {
      functions: [
        {
          name: "splitDomains",
          params: ["value"],
          returns: {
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
                        args: [{ param: "value" }, { sep: "commaOrNewline" }],
                      },
                      {
                        fn: "lower",
                        args: [
                          {
                            fn: "stripPrefix",
                            args: [{ fn: "trim", args: [{ item: true }] }, "@"],
                          },
                        ],
                      },
                    ],
                  },
                  {
                    op: "not",
                    args: [{ fn: "isEmpty", args: [{ item: true }] }],
                  },
                ],
              },
            ],
          },
        },
      ],
    },
  },
  {
    title: "Validate related fields and a date range, then throw",
    what: "Two widgets must be both filled or both blank; an end date must be later than a start date. `throw` takes a literal message only.",
    definition: {
      functions: [
        {
          name: "validate",
          steps: [
            {
              if: {
                op: "ne",
                args: [
                  {
                    fn: "isEmpty",
                    args: [
                      {
                        fn: "trim",
                        args: [{ widget: "inpLinkLabel", property: "text" }],
                      },
                    ],
                  },
                  {
                    fn: "isEmpty",
                    args: [
                      {
                        fn: "trim",
                        args: [{ widget: "inpLinkUrl", property: "text" }],
                      },
                    ],
                  },
                ],
              },
              then: [
                { throw: "Provide both link fields or leave both blank." },
              ],
            },
            {
              let: "startsAt",
              value: { widget: "dtStartsAt", property: "selectedDate" },
            },
            {
              let: "endsAt",
              value: { widget: "dtEndsAt", property: "selectedDate" },
            },
            {
              if: {
                op: "and",
                args: [
                  {
                    op: "not",
                    args: [{ fn: "isEmpty", args: [{ var: "startsAt" }] }],
                  },
                  {
                    op: "not",
                    args: [{ fn: "isEmpty", args: [{ var: "endsAt" }] }],
                  },
                  {
                    op: "lte",
                    args: [
                      { fn: "date", args: [{ var: "endsAt" }] },
                      { fn: "date", args: [{ var: "startsAt" }] },
                    ],
                  },
                ],
              },
              then: [{ throw: "End time must be later than start time." }],
            },
            { return: true },
          ],
        },
      ],
    },
  },
  {
    title: "Save: validate, build a document, insert or update, refresh, alert",
    what: "The orchestration a form's Save button needs. `run … with` passes computed values to the query, which reads them as `{ param }` values in create_mongo_query; `into` captures the result; the selected row decides insert vs update.",
    definition: {
      constants: { maxTags: 50 },
      functions: [
        {
          name: "save",
          steps: [
            {
              let: "title",
              value: {
                fn: "trim",
                args: [{ widget: "inpTitle", property: "text" }],
              },
            },
            {
              if: { fn: "isEmpty", args: [{ var: "title" }] },
              then: [{ throw: "Title is required." }],
            },
            {
              let: "ids",
              value: {
                fn: "unique",
                args: [
                  {
                    fn: "split",
                    args: [
                      { widget: "inpTags", property: "text" },
                      { sep: "commaOrNewline" },
                    ],
                  },
                ],
              },
            },
            {
              if: {
                op: "gt",
                args: [
                  { fn: "length", args: [{ var: "ids" }] },
                  { constant: "maxTags" },
                ],
              },
              then: [{ throw: "Too many tags." }],
            },
            {
              let: "doc",
              value: {
                object: {
                  title: { var: "title" },
                  priority: {
                    fn: "number",
                    args: [{ widget: "inpPriority", property: "text" }],
                  },
                  category: {
                    widget: "msCategory",
                    property: "selectedOptionValues",
                  },
                  tagIds: { var: "ids" },
                  startsAt: {
                    fn: "isoString",
                    args: [{ widget: "dtStartsAt", property: "selectedDate" }],
                  },
                  updatedBy: { store: "currentUser" },
                  updatedAt: {
                    fn: "isoString",
                    args: [{ fn: "now", args: [] }],
                  },
                },
              },
            },
            {
              let: "selectedId",
              value: { widget: "tblOrders", property: "selectedRow.id" },
            },
            {
              if: { fn: "isEmpty", args: [{ var: "selectedId" }] },
              then: [{ run: "InsertOrder", with: { doc: { var: "doc" } } }],
              else: [
                {
                  run: "UpdateOrder",
                  with: { id: { var: "selectedId" }, doc: { var: "doc" } },
                  into: "updated",
                },
              ],
            },
            { run: "GetOrders" },
            { showAlert: "Saved", style: "success" },
            { return: { object: { saved: true, id: { var: "selectedId" } } } },
          ],
        },
      ],
    },
  },
  {
    title: "Summarise a query result with a ternary and an array",
    what: "`{ query, field }` reads a query's response (or a dotted field of it); `{ if, then, else }` inside a value is a ternary; `{ array }` builds a list.",
    definition: {
      functions: [
        {
          name: "summary",
          steps: [
            {
              let: "count",
              value: {
                fn: "length",
                args: [{ query: "GetOrders", field: "items" }],
              },
            },
          ],
          returns: {
            object: {
              count: { var: "count" },
              status: {
                if: { op: "gt", args: [{ var: "count" }, 0] },
                then: "ready",
                else: "empty",
              },
              tags: {
                array: ["orders", { fn: "string", args: [{ var: "count" }] }],
              },
            },
          },
        },
      ],
    },
  },
  {
    title: "Recover from a failed write, then open a modal or leave the page",
    what: "`run … onError` is the failure branch; `{ table, column }` reads a selected-row column with a space in its name; `showModal` / `closeModal` / `navigate` are statements.",
    definition: {
      functions: [
        {
          name: "archiveSelected",
          steps: [
            {
              let: "ids",
              value: { table: "tblOrders", column: "instance ids" },
            },
            {
              if: { fn: "isEmpty", args: [{ var: "ids" }] },
              then: [
                { showAlert: "Select an order first", style: "warning" },
                { return: false },
              ],
            },
            {
              run: "ArchiveOrder",
              with: { ids: { var: "ids" } },
              into: "result",
              onError: [
                {
                  showAlert: "Archiving failed; nothing was changed",
                  style: "error",
                },
                { showModal: "mdlRetry" },
                { return: false },
              ],
            },
            { closeModal: "mdlConfirm" },
            { navigate: "Orders" },
            { return: true },
          ],
        },
      ],
    },
  },
  {
    title: "Compose functions: a sibling helper and another object's function",
    what: "`{ call }` invokes a sibling function of this object by name (`await this.normalise(...)`) or a function of another JS object (`await Utils.count()`); both are awaited, so a call cannot appear inside map / filter. The other object and function must already exist on the same page. A `showAlert` message can be an expression.",
    definition: {
      functions: [
        {
          name: "normalise",
          params: ["value"],
          returns: {
            fn: "lower",
            args: [{ fn: "trim", args: [{ param: "value" }] }],
          },
        },
        {
          name: "saveTag",
          steps: [
            {
              let: "tag",
              value: {
                call: "normalise",
                args: [{ widget: "inpTag", property: "text" }],
              },
            },
            {
              call: { object: "Utils", function: "count" },
              args: [{ var: "tag" }],
              into: "existing",
            },
            {
              if: { op: "gt", args: [{ var: "existing" }, 0] },
              then: [
                {
                  showAlert: {
                    fn: "concat",
                    args: ["Tag ", { var: "tag" }, " already exists"],
                  },
                  style: "warning",
                },
                { return: false },
              ],
            },
            { run: "InsertTag", with: { tag: { var: "tag" } } },
            { return: true },
          ],
        },
      ],
    },
  },
  {
    title: "Loop over selected rows and keep a running total",
    what: "`forEach` binds a name per element; `set` reassigns a `let`; `storeValue` writes `appsmith.store`; `resetWidget` clears a widget by name.",
    definition: {
      functions: [
        {
          name: "totalSelected",
          steps: [
            { let: "total", value: 0 },
            {
              forEach: { widget: "tblOrders", property: "selectedRows" },
              as: "row",
              do: [
                {
                  set: "total",
                  value: {
                    op: "add",
                    args: [
                      { var: "total" },
                      { fn: "get", args: [{ var: "row" }, "amount"] },
                    ],
                  },
                },
              ],
            },
            { storeValue: "lastTotal", value: { var: "total" } },
            { resetWidget: "inpAmount" },
            { return: { var: "total" } },
          ],
        },
      ],
    },
  },
  {
    title: "Load every page of a list into one array",
    what: 'A bounded `repeat` loop for a cursor-based API. The REST API `ListContacts` reads its cursor from the caller: create it with the query parameter `{ key: "after", value: { param: "after" } }`. The loop stops when the API says there is no more, or after 100 pages. On HTTP 429 it waits and tries the page again; on any other failure it stops.',
    definition: {
      functions: [
        {
          name: "loadAllContacts",
          steps: [
            { let: "all", value: { array: [] } },
            { let: "after", value: "" },
            { let: "more", value: true },
            {
              repeat: 100,
              while: { var: "more" },
              do: [
                { let: "page", value: null },
                {
                  run: "ListContacts",
                  with: { after: { var: "after" } },
                  into: "result",
                  onError: [
                    {
                      if: { op: "eq", args: [{ errorStatus: true }, 429] },
                      then: [{ wait: 2000 }],
                      else: [{ throw: "The contacts could not be loaded" }],
                    },
                  ],
                },
                { set: "page", value: { var: "result" } },
                {
                  if: { fn: "isEmpty", args: [{ var: "page" }] },
                  then: [{ log: "rate limited, trying the page again" }],
                  else: [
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
                      value: {
                        op: "eq",
                        args: [
                          { fn: "get", args: [{ var: "page" }, "has_more"] },
                          true,
                        ],
                      },
                    },
                    {
                      set: "after",
                      value: {
                        fn: "coalesce",
                        args: [
                          {
                            fn: "get",
                            args: [
                              {
                                fn: "last",
                                args: [
                                  {
                                    fn: "get",
                                    args: [{ var: "page" }, "data"],
                                  },
                                ],
                              },
                              "id",
                            ],
                          },
                          "",
                        ],
                      },
                    },
                  ],
                },
              ],
            },
            { storeValue: "contacts", value: { var: "all" } },
            { return: { var: "all" } },
          ],
        },
      ],
    },
  },
  {
    title: "Read a CSV, clean pasted emails, and fill placeholders",
    what: "`parseCsv` gives one object for each row, with a key for each column (`First name` becomes `first_name`). `isEmail` keeps text with the shape of an address. `replaceTokens` fills `[[first name|there]]` from an object, so a row of the CSV fills the placeholders of its own columns.",
    definition: {
      functions: [
        {
          name: "rowsFromCsv",
          params: ["text"],
          returns: { fn: "parseCsv", args: [{ param: "text" }] },
        },
        {
          name: "emailsFromText",
          params: ["text"],
          returns: {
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
        },
        {
          name: "previewFor",
          params: ["html", "contact"],
          returns: {
            fn: "replaceTokens",
            args: [{ param: "html" }, { param: "contact" }],
          },
        },
      ],
    },
  },
];

const json = (value: unknown): string => JSON.stringify(value, null, 2);

function fnRow(name: Fn): string {
  const [min, max] = FN_ARITY[name];
  const arity = min === max ? `${min}` : `${min}–${max}`;
  const notes: string[] = [];

  if (ITEM_FNS.has(name))
    notes.push("second arg is evaluated per element with `{ item: true }`");

  const tail = LITERAL_TAIL[name];

  if (tail)
    notes.push(
      `last ${tail === 1 ? "arg" : `${tail} args`} must be string literal${tail === 1 ? "" : "s"}`,
    );

  return `| \`${name}\` | ${arity} | ${FN_DESCRIPTIONS[name]}${notes.length ? ` — ${notes.join("; ")}` : ""} |`;
}

export function renderJsObjectsGuide(): string {
  const lines: string[] = [];
  const push = (...text: string[]) => lines.push(...text);

  push(
    "# JS objects guide",
    "",
    "`create_js_object` and `update_js_object` take a **definition**, never JavaScript. The server compiles the",
    "definition into the object's code; every emitted character is compiler template text, a JSON-encoded literal,",
    "or an identifier validated against a fixed charset and deny-list, so a definition can",
    "express everyday form logic (split and normalise a pasted list, compare two dates, refuse a half-filled pair",
    "of fields, choose insert vs update, pass computed values to a query) without any agent-authored code.",
    "Anything outside the vocabulary below is refused, not passed through: the error's `path` is",
    "`functions.<index>` and its message names the function and statement (`save: steps[3].then[1]: …`).",
    "",
    "## The definition",
    "",
    "```text",
    json({
      constants: { maxTags: 50 },
      functions: [
        {
          name: "fnName",
          params: ["value"],
          steps: ["…statements…"],
          returns: "…expression…",
        },
      ],
    }),
    "```",
    "",
    '- `constants`: JSON on the object, read inside functions as `{ constant: "maxTags" }`. A constant is a literal, or lists and objects of literals up to 8 deep and 16 KB (`{ "sizes": [1, 2], "labels": { "first name": "Name" } }`); read a field of one with `get`.',
    `- \`functions[].params\`: up to ${PARAMS_MAX} names, read as \`{ param: \"value\" }\`. Reserved words, host globals`,
    "  (`window`, `eval`, `navigateTo`, …) and prototype names are refused.",
    `- \`functions[].steps\`: an ordered list of statements (at most ${STEPS_MAX} in a function, nested at most`,
    `  ${STEP_MAX_DEPTH} deep; an onError branch counts as a level). \`functions[].returns\`: an expression evaluated after the steps (top-level \`let\`s are`,
    "  in scope). A function may have either, both, and/or the original `run: [{ query }]` list (emitted before the steps).",
    "- Names are plain identifiers. Widget and query names are checked for shape only, not against the page, and",
    "  resolve at run time in the end user's browser: a misspelled widget or query NAME throws when the function",
    "  runs (the create still succeeds); a misspelled PROPERTY reads as `undefined`. Read the page first.",
    "",
    "## Statements",
    "",
    "| Statement | Shape | Meaning |",
    "| --- | --- | --- |",
    '| let | `{ "let": "name", "value": expr }` | declare a local (must be new) |',
    '| set | `{ "set": "name", "value": expr }` | reassign a local declared with `let`, `into`, or `forEach … as` |',
    '| run | `{ "run": "QueryName", "with": { "key": expr }, "into": "result" }` | `await QueryName.run({ key })`; `with` values become `this.params.key` inside the query; `into` declares a local holding the result. Both optional |',
    '| if | `{ "if": expr, "then": [steps], "else": [steps] }` | branch; `else` optional |',
    '| forEach | `{ "forEach": expr, "as": "item", "do": [steps] }` | loop over an array, one local per element |',
    `| repeat | \`{ "repeat": 100, "while": expr, "do": [steps] }\` | a bounded loop: run the steps up to \`repeat\` times (1 to ${REPEAT_MAX}), and stop early when \`while\` is false at the start of a pass. \`while\` is optional. A repeat cannot be inside another repeat or inside a forEach, and its steps cannot \`call\` another function: run the queries in the loop, and call functions before or after it. Use it to load a list page by page: keep a \`more\` local, and set it from the response at the end of each pass |`,
    `| wait | \`{ "wait": 1500 }\` | pause for that many milliseconds (1 to ${WAIT_MAX_MS}), for example between two requests to a rate-limited API |`,
    '| throw | `{ "throw": "message" }` | stop with `Error(message)`; the message is a literal |',
    '| return | `{ "return": expr }` | return a value |',
    '| showAlert | `{ "showAlert": "message", "style": "info" }` | toast; style info (default), success, warning, or error; the message may also be an expression, rendered as text |',
    '| storeValue | `{ "storeValue": "key", "value": expr }` | write `appsmith.store.key` (session only) |',
    '| log | `{ "log": expr }` | `console.log(value)`. The output is stored in a workflow\'s run history, and goes to the browser console for an app. The end user never sees it. Never log secrets, tokens or personal data |',
    '| resetWidget | `{ "resetWidget": "WidgetName" }` | reset a widget to its default |',
    '| showModal / closeModal | `{ "showModal": "mdlEdit" }`, `{ "closeModal": "mdlEdit" }` | open or close a modal by name |',
    '| navigate | `{ "navigate": "Order Details", "params": { "id": { "table": "tblOrders", "column": "order id" } } }` | go to a page of this app (same window); `params` (optional, up to 10) become URL query parameters, each value an expression |',
    '| run … onError | `{ "run": "Q", "with": { … }, "into": "r", "onError": [steps] }` | the failure branch runs when the query rejects; the error itself is never exposed, and `r` is not readable inside it |',
    '| call | `{ "call": "helper", "args": [expr], "into": "r" }` or `{ "call": { "object": "Utils", "function": "count" }, "args": [expr] }` | `await this.helper(...)` on a sibling function of this object, or `await Utils.count(...)` on a function of another JS object on the same page (checked to exist before writing; a function may not call itself directly); `into` keeps the result |',
    "",
    "A local declared inside a `then`, `else` or `do` block is not visible after that block.",
    "Locals are declared before use, in order; a name cannot be declared twice, cannot be a query or widget you",
    "reference, and cannot be a name the compiler itself uses (`showAlert`, `String`, `Math`, …).",
    "",
    "## Expressions",
    "",
    "Every value is a tree. Leaves:",
    "",
    "| Leaf | Shape | Reads |",
    "| --- | --- | --- |",
    '| literal | `"text"`, `42`, `true`, `null` | itself (strings are JSON-encoded; `{{ }}`, `${`, backticks refused) |',
    '| param | `{ "param": "value" }` | a function parameter |',
    '| var | `{ "var": "total" }` | a local from `let`, `into`, or `forEach … as` |',
    '| item | `{ "item": true }` | the current element inside map / filter / some / every / find |',
    '| widget | `{ "widget": "inpTitle", "property": "text" }` | a widget property; dotted paths such as `selectedRow.id` are allowed, prototype segments are not |',
    '| query | `{ "query": "GetUsers", "field": "items" }` | `GetUsers.data` or a dotted field of it |',
    '| constant | `{ "constant": "maxTags" }` | a constant of this object |',
    '| store | `{ "store": "currentUser" }` | `appsmith.store.currentUser` |',
    '| table | `{ "table": "tblOrders", "column": "instance ids" }` | a column of the table\'s selected row, for names that are not identifiers (`tblOrders.selectedRow["instance ids"]`). Add `"row": "triggered"` for the row whose button column was clicked |',
    '| user | `{ "user": "name" }` | the signed-in viewer: `"name"`, `"email"` or `"username"` (`appsmith.user.name`) |',
    '| errorStatus | `{ "errorStatus": true }` | only inside the `onError` steps of a run: the HTTP status of the failed query as a number (429, 404), or null when there is none. It is the status of the call that failed, also after the handler runs the query again. Nothing else about the error is exposed |',
    "",
    "The calendar helpers (addDays, addMonths, addYears, startOfDay, diffDays, isoDate) read YYYY-MM-DD at local midnight, preserve years 0000–0099, and return null for invalid calendar dates such as 2026-02-29.",
    "To compare dates with `lt` or `gt`, wrap each side in `date`: a date picker's `selectedDate` is ISO text, and text compared with a date is always false.",
    "",
    'Nodes: `{ "op": name, "args": [...] }`, `{ "fn": name, "args": [...] }`,',
    '`{ "if": expr, "then": expr, "else": expr }`, `{ "object": { key: expr } }`, `{ "array": [expr] }`.',
    `A tree has at most ${EXPR_MAX_NODES} nodes and nests at most ${EXPR_MAX_DEPTH} deep.`,
    "",
    "### Operators (`op`)",
    "",
    "| op | args | Meaning |",
    "| --- | --- | --- |",
    ...OPS.map((op) => {
      const [min, max] = OP_ARITY[op];

      return `| \`${op}\` | ${min === max ? min : `${min}–${max}`} | ${OP_DESCRIPTIONS[op]} |`;
    }),
    "",
    "### Functions (`fn`)",
    "",
  );

  for (const group of FN_GROUPS) {
    push(
      `#### ${group.title}`,
      "",
      "| fn | args | Meaning |",
      "| --- | --- | --- |",
    );
    push(...group.names.map(fnRow));
    push("");
  }

  push(
    "### Named separators for `split`",
    "",
    "| sep | Splits on |",
    "| --- | --- |",
    ...SEPARATOR_NAMES.map(
      (name) => `| \`${name}\` | ${SEPARATOR_DESCRIPTIONS[name]} |`,
    ),
    "",
    "Separators are compiler-owned patterns; the agent never supplies a regular expression.",
    "",
    "### Applications that run in legacy evaluation",
    "",
    "An application created before the MCP set an evaluation version runs in legacy evaluation. It rewrites backslash escapes in code before the code runs. A write that carries such an escape to one of these applications fails with code `legacy_evaluation`, and the error names the place of the value.",
    "",
    "In such an application:",
    "",
    "- Use text with no double quote, backslash, tab or line break.",
    "- Do not put a single quote in a `call` argument.",
    "- Do not use `split` with `newline` or `commaOrNewline`. The other separators work.",
    "",
    "The path in the error is in the request the server builds, not in the tool input. A value that is already stored on a page also blocks each later write of that page, until one call replaces it.",
    "",
    "An application created now does not have this limit.",
    "",
    "## Everyday Appsmith JavaScript, expressed as a definition",
    "",
    "If you learned Appsmith from its JavaScript documentation, this is where each idiom lands:",
    "",
    "| You would write in the editor | In a definition |",
    "| --- | --- |",
    '| `await GetUser.run({ id: Input1.text })` | `{ "run": "GetUser", "with": { "id": { "widget": "Input1", "property": "text" } }, "into": "user" }`; the Mongo query reads it as `{ "param": "id" }` |',
    '| `const data = await Query1.run()` then use `data` | `{ "run": "Query1", "into": "data" }` then `{ "var": "data" }` |',
    '| `Query1.data` | `{ "query": "Query1" }`; a field: `{ "query": "Query1", "field": "items" }` |',
    '| `storeValue(\'userName\', Input1.text)` | `{ "storeValue": "userName", "value": { "widget": "Input1", "property": "text" } }` |',
    '| `appsmith.store.userName` | `{ "store": "userName" }` |',
    '| `showAlert("Saved", "success")` | `{ "showAlert": "Saved", "style": "success" }` |',
    '| `resetWidget(\'Input1\')` | `{ "resetWidget": "Input1" }` |',
    '| `await this.helper(x)` | `{ "call": "helper", "args": [x] }` (as a value) or `{ "call": "helper", "args": [x], "into": "r" }` (as a statement) |',
    '| `await Utils.count(x)` (another JS object) | `{ "call": { "object": "Utils", "function": "count" }, "args": [x] }` |',
    '| `showAlert(`Saved ${n} rows`)` | `{ "showAlert": { "fn": "concat", "args": ["Saved ", n, " rows"] }, "style": "success" }` |',
    '| `showModal(\'mdlEdit\')`, `closeModal(\'mdlEdit\')` | `{ "showModal": "mdlEdit" }`, `{ "closeModal": "mdlEdit" }` |',
    '| `navigateTo(\'Orders\')` | `{ "navigate": "Orders" }` |',
    '| `navigateTo(\'Order Details\', { id: tblOrders.selectedRow.id })` | `{ "navigate": "Order Details", "params": { "id": { "widget": "tblOrders", "property": "selectedRow.id" } } }` |',
    '| `try { await Q.run() } catch (e) { … }` | `{ "run": "Q", "onError": [...] }` (no `e`) |',
    '| `throw new Error("Title is required.")` | `{ "throw": "Title is required." }` |',
    '| `if (a && !b) { … } else { … }` | `{ "if": { "op": "and", "args": [a, { "op": "not", "args": [b] }] }, "then": [...], "else": [...] }` |',
    '| `cond ? x : y` inside a value | `{ "if": cond, "then": x, "else": y }` |',
    '| `parseInt(Input1.text)` / `Number(x)` | `{ "fn": "number", "args": [x] }` (Number semantics: `"12px"` is NaN) |',
    '| `new Date(x)`, `new Date()` | `{ "fn": "date", "args": [x] }`, `{ "fn": "now", "args": [] }`; compare with `gt` / `lte` on the date values |',
    '| `x.toISOString()` | `{ "fn": "isoString", "args": [x] }` (an ISO timestamp; for display text use `formatDate`. `moment` is not available) |',
    '| `user?.profile?.name` | `{ "fn": "get", "args": [{ "fn": "get", "args": [user, "profile"] }, "name"] }` |',
    '| `x ?? "Guest"` | `{ "fn": "coalesce", "args": [x, "Guest"] }` |',
    '| `arr.length === 0`, `value == null || value === ""` | `{ "fn": "isEmpty", "args": [arr] }` |',
    '| `arr.map(u => u.name)` | `{ "fn": "map", "args": [arr, { "fn": "get", "args": [{ "item": true }, "name"] }] }` |',
    '| `arr.filter(Boolean)` | `{ "fn": "filter", "args": [arr, { "op": "not", "args": [{ "fn": "isEmpty", "args": [{ "item": true }] }] }] }` |',
    '| `` `${a} ${b}` `` | `{ "fn": "concat", "args": [a, " ", b] }` |',
    '| `s.split(/[\\r\\n,]+/)` | `{ "fn": "split", "args": [s, { "sep": "commaOrNewline" }] }` |',
    '| `for (const row of rows) { … }` | `{ "forEach": rows, "as": "row", "do": [...] }` |',
    '| `this.maxTags` | `{ "constant": "maxTags" }` |',
    '| `while (more && n < 100) { … }` | `{ "repeat": 100, "while": more, "do": [...] }` (`while` is checked before every pass, also the first) |',
    '| `await new Promise(r => setTimeout(r, 1500))` | `{ "wait": 1500 }` |',
    '| `rows.concat(page)`, `[...rows, ...page]` | `{ "fn": "concatArrays", "args": [rows, page] }` |',
    '| `s.includes("@")` | `{ "fn": "contains", "args": [s, "@"] }` |',
    '| `html.replace(/\\[\\[(.+?)\\]\\]/g, …)` | `{ "fn": "replaceTokens", "args": [html, values] }` |',
    '| `catch (e) { if (e.status === 429) … }` | inside `onError`: `{ "op": "eq", "args": [{ "errorStatus": true }, 429] }` |',
    "",
    "Not available inside a function, and what to do instead:",
    "",
    "- `try { … } catch (e) { showAlert(…) }`: put the recovery steps in the run's `onError` list. The caught error",
    "  is never exposed (no `e`); a run without `onError` rejects the whole function.",
    "- `await Q.run({ id })` where `id` might be undefined: a `with` value that is `undefined` throws",
    "  `missing query parameter` before the query runs, because a missing value would reach MongoDB as `null` and",
    "  broaden a filter. Check with `isEmpty` first, or pass an explicit `null` if that is what you mean.",
    "- `navigateTo(page)`, `showModal(name)`, `closeModal(name)`: the `navigate`, `showModal` and `closeModal`",
    "  statements; `navigate` takes optional `params` for URL query parameters. Opening a new window is not supported.",
    '- `removeValue(key)`: not inside a function; use the `wire_event` action `{ "clearStoreKey": { "key": "…" } }`.',
    "- `clearStore`, `download`, `copyToClipboard`: not available through MCP; write the function in the editor.",
    "- `console.log`: use the `log` statement.",
    "- An unbounded `while` loop: use `repeat` with a count that covers the largest case.",
    "- `setInterval`, `fetch`, your own regular expressions, `moment`, `_` (lodash), string",
    "  formatting beyond the functions above, and any member access not listed: write that function in the",
    "  Appsmith editor. An event can still `call` it, and `read_js_object` lists it as editor-authored.",
    "",
    "## Worked examples",
    "",
    "Each example is a complete `functions` definition that the compiler accepts as written.",
    "",
  );

  for (const example of JS_OBJECT_GUIDE_EXAMPLES) {
    push(
      `### ${example.title}`,
      "",
      example.what,
      "",
      "```json",
      json(example.definition),
      "```",
      "",
    );
  }

  push(
    "## Calling, reading back, and updating",
    "",
    '- Wire an event to a function with `wire_event`: `{ "call": { "object": "FormUtils", "function": "save" } }`;',
    '  up to five `args`, each a scalar literal or `{ "widget", "property" }`, arrive as the function\'s `params`.',
    '- A Mongo query that a function runs `with` values reads them as `{ "param": "name" }` values in',
    "  `create_mongo_query`; nothing else in the query changes.",
    "- `read_js_object` returns each MCP-authored object's `definition` (this same shape) and `definitionState`:",
    "  `current` (edit it and send it back), `drifted` (someone edited the code in the editor afterwards; it is now",
    "  editor-authored, so recreate it rather than update it), or `none` (never written by the compiler).",
    "- `update_js_object` replaces the whole function set: start from the returned `definition`, change what you",
    "  need, and send every function back. Editor-authored JavaScript is never returned and never overwritten.",
    "- When a function runs: `read_js_object` returns each function's `runBehavior` (`manual`, `onPageLoad` or",
    "  `automatic`) in `signatures`. It is not part of the `definition`.",
    '  - To keep a function from running on page load, add `"runBehavior": "manual"` to that function in',
    "    `create_js_object` or `update_js_object`. It also stops the server from putting the function on page load",
    "    when a widget reads its data.",
    "  - `onPageLoad` and `automatic` are refused (`run_behavior_not_allowed`). A user sets them in the editor.",
    "  - A function with no `runBehavior` keeps its setting when it keeps its name. A new function is manual.",
    "  - The replace tools (`prepare_replace_js_object`, `confirm_replace_js_object`) do not take `runBehavior`.",
    "    Replace the object first, then set `manual` with `update_js_object`.",
    "",
  );

  return lines.join("\n");
}
