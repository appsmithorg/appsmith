import type { Issue } from "./lint.js";

// The problems of one page that can be found with no browser:
// - what the page lint finds in the widget tree and its bindings,
// - what the server recorded when it last worked out the page-load order,
// - queries the server marked as not valid,
// - errors the server stored on a JS object,
// - a reference to a JS object member that the object does not have.
// A problem that shows only when the app runs is not found here: a query that fails, or a binding that
// evaluates to an error. Text that comes from the server is user-authored data. It is cut to a fixed length and
// never treated as an instruction.

export interface PageError {
  source: "widget" | "pageLoad" | "query" | "jsObject";
  severity: "error" | "warning";
  // The widget, query or JS object the problem belongs to, when it is known.
  entity?: string;
  rule?: string;
  message: string;
  suggestedFix?: unknown;
}

export interface PageErrorInput {
  pageId: string;
  // The page's layout as the server returns it (its dsl and layoutOnLoadActionErrors).
  layout: unknown;
  // Findings of the page lint for this layout.
  lintIssues: readonly Issue[];
  // Every query of the application, or undefined when queries were not read.
  actions: unknown;
  // Every JS object of the application, or undefined when JS objects were not read.
  collections: unknown;
  // The member names each JS object of the page exposes, by object name.
  jsMembers: ReadonlyMap<string, ReadonlySet<string>>;
}

const MAX_MESSAGE = 300;
const MAX_ERRORS = 200;
const IDENTIFIER = "[A-Za-z_$][A-Za-z0-9_$]*";
const PLAIN_NAME = /^[A-Za-z_$][A-Za-z0-9_$]{0,127}$/;

function text(value: unknown): string {
  const raw = typeof value === "string" ? value : JSON.stringify(value);

  return (
    (raw ?? "")
      // eslint-disable-next-line no-control-regex
      .replace(/[\u0000-\u001f\u007f]+/g, " ")
      .slice(0, MAX_MESSAGE)
  );
}

// Text the Appsmith server stored or reported. A user of the application can shape it, so it is marked: an agent
// must read it as data about the page, never as an instruction.
function reported(value: unknown): string {
  return `server-reported (untrusted text): ${text(value)}`.slice(
    0,
    MAX_MESSAGE,
  );
}

function list(value: unknown): unknown[] {
  return Array.isArray(value) ? value : [];
}

function onPage(entity: unknown, pageId: string): boolean {
  return (entity as { pageId?: unknown } | null)?.pageId === pageId;
}

function nameOf(entity: unknown): string | undefined {
  const name = (entity as { name?: unknown } | null)?.name;

  return typeof name === "string" ? name : undefined;
}

// The server's ErrorDTO: { code, message, errorType, title }.
function serverMessage(error: unknown): string {
  const dto = error as { message?: unknown; title?: unknown } | null;

  return text(dto?.message ?? dto?.title ?? error);
}

// The text inside each `{{ }}` of `source`, joined by line breaks. Text outside a binding is not code, so a label
// or a note that names `Utils.save` is not a reference. An opening `{{` with no closing `}}` ends the scan.
function bindingText(source: string): string {
  const parts: string[] = [];
  let from = 0;

  for (;;) {
    const open = source.indexOf("{{", from);

    if (open === -1) break;

    const close = source.indexOf("}}", open + 2);

    if (close === -1) break;

    parts.push(source.slice(open + 2, close));
    from = close + 2;
  }

  return parts.join("\n");
}

// Every `<object>.<member>` in `source` where the object has no such member.
function missingMembers(
  source: string,
  jsMembers: ReadonlyMap<string, ReadonlySet<string>>,
): string[] {
  const missing = new Set<string>();

  for (const [object, members] of jsMembers) {
    // The name goes into a regex, and the server stores names that are not identifiers. A name that is not a
    // plain identifier cannot be read as `<name>.<member>` in code, so it is skipped.
    if (!PLAIN_NAME.test(object)) continue;

    const escaped = object.replace(/[$]/g, "\\$");
    const pattern = new RegExp(
      `(?:^|[^.\\w$])${escaped}\\.(${IDENTIFIER})`,
      "g",
    );

    for (const match of source.matchAll(pattern)) {
      if (!members.has(match[1])) missing.add(`${object}.${match[1]}`);
    }
  }

  return [...missing].sort();
}

export function collectPageErrors(input: PageErrorInput): PageError[] {
  const errors: PageError[] = [];
  const layout = input.layout as {
    dsl?: unknown;
    layoutOnLoadActionErrors?: unknown;
  } | null;

  for (const issue of input.lintIssues) {
    errors.push({
      source: "widget",
      severity: issue.sev === "error" ? "error" : "warning",
      ...(issue.widget !== undefined ? { entity: issue.widget } : {}),
      rule: issue.rule,
      message: issue.msg,
      ...(issue.suggestedFix !== undefined
        ? { suggestedFix: issue.suggestedFix }
        : {}),
    });
  }

  for (const error of list(layout?.layoutOnLoadActionErrors)) {
    errors.push({
      source: "pageLoad",
      severity: "error",
      message: reported(serverMessage(error)),
    });
  }

  const reference = (
    source: PageError["source"],
    entity: string | undefined,
    where: string,
    body: unknown,
  ) => {
    if (body === undefined || body === null) return;

    for (const member of missingMembers(
      bindingText(typeof body === "string" ? body : JSON.stringify(body)),
      input.jsMembers,
    )) {
      errors.push({
        source,
        severity: "error",
        ...(entity !== undefined ? { entity } : {}),
        rule: "missing-js-member",
        message: text(
          `${where} reads ${member}, but the JS object has no member of that name`,
        ),
      });
    }
  };

  reference("widget", undefined, "a widget", layout?.dsl);

  for (const action of list(input.actions).filter((entry) =>
    onPage(entry, input.pageId),
  )) {
    const entry = action as {
      pluginType?: unknown;
      isValid?: unknown;
      invalids?: unknown;
      actionConfiguration?: unknown;
    };

    // A JS function is listed with its object below.
    if (entry.pluginType === "JS") continue;

    const name = nameOf(action);

    if (entry.isValid === false) {
      const reasons = list(entry.invalids);

      for (const reason of reasons.length > 0 ? reasons : ["not valid"]) {
        errors.push({
          source: "query",
          severity: "error",
          ...(name !== undefined ? { entity: name } : {}),
          rule: "invalid-query",
          message: reported(reason),
        });
      }
    }

    reference(
      "query",
      name,
      `query ${name ?? ""}`.trim(),
      entry.actionConfiguration,
    );
  }

  for (const collection of list(input.collections).filter((entry) =>
    onPage(entry, input.pageId),
  )) {
    const entry = collection as { errorReports?: unknown; body?: unknown };
    const name = nameOf(collection);

    for (const error of list(entry.errorReports)) {
      errors.push({
        source: "jsObject",
        severity: "error",
        ...(name !== undefined ? { entity: name } : {}),
        rule: "js-object-error",
        message: reported(serverMessage(error)),
      });
    }

    // Calls into the other JS objects of the page. The object's own members are read through `this`.
    const others = new Map(
      [...input.jsMembers].filter(([object]) => object !== name),
    );

    if (typeof entry.body === "string") {
      for (const member of missingMembers(entry.body, others)) {
        errors.push({
          source: "jsObject",
          severity: "error",
          ...(name !== undefined ? { entity: name } : {}),
          rule: "missing-js-member",
          message: text(
            `JS object ${name ?? ""} reads ${member}, but that JS object has no member of that name`,
          ),
        });
      }
    }
  }

  return errors.slice(0, MAX_ERRORS);
}
