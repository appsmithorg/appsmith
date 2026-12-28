import { AsyncLocalStorage } from "node:async_hooks";

// An app with no `evaluationVersion`, or a version below 2, runs in legacy evaluation. Before the client runs any
// JavaScript in such an app, it rewrites each backslash escape (`sanitizeScript` in the client's evaluation worker).
// The MCP embeds caller text as escaped string literals, so in a legacy app:
// - a text value with a double quote can end its string, and the rest of the text then runs as code.
// - a compiled regular expression with `\r` or `\n` becomes a syntax error.
//
// The MCP cannot set the version on an existing app. So it refuses a write that carries such an escape, unless this
// tool call read the target and saw the current version.

// The escapes legacy evaluation rewrites. This is the pattern of the client's `unescape-js` dependency. A test
// compares it with that library.
const LEGACY_ESCAPE =
  /\\(u\{([0-9A-Fa-f]+)\}|u([0-9A-Fa-f]{4})|x([0-9A-Fa-f]{2})|([1-7][0-7]{0,2}|[0-7]{2,3})|(['"tbrnfv0\\]))|\\U([0-9A-Fa-f]{8})/;

export function hasLegacyEscape(text: string): boolean {
  return LEGACY_ESCAPE.test(text);
}

// True when the entity, an application or another container of code, runs in current evaluation.
export function isCurrentEvaluation(entity: unknown): boolean {
  const version = (entity as { evaluationVersion?: unknown } | null | undefined)
    ?.evaluationVersion;

  return typeof version === "number" && version >= 2;
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

// The path of the first text value that holds an escape legacy evaluation rewrites, or undefined when none does.
// Every text value counts, not only one that looks like code. That refuses some harmless text, and it leaves no
// route or property to classify.
export function findLegacyEscape(
  value: unknown,
  path = "",
): string | undefined {
  const pending: { value: unknown; path: string }[] = [{ value, path }];

  while (pending.length > 0) {
    const next = pending.pop() as { value: unknown; path: string };

    if (typeof next.value === "string") {
      if (hasLegacyEscape(next.value)) return next.path || "(body)";
    } else if (Array.isArray(next.value)) {
      for (let index = next.value.length - 1; index >= 0; index -= 1) {
        pending.push({
          value: next.value[index],
          path: `${next.path}[${index}]`,
        });
      }
    } else if (isRecord(next.value)) {
      const entries = Object.entries(next.value);

      for (let index = entries.length - 1; index >= 0; index -= 1) {
        const [key, child] = entries[index];

        pending.push({
          value: child,
          path: next.path ? `${next.path}.${key}` : key,
        });
      }
    }
  }

  return undefined;
}

// What one tool call learned about the evaluation mode of what it read.
interface EvaluationScope {
  // True when a read showed the current version.
  current: boolean;
  // True when a read showed an app with no current version.
  legacy: boolean;
  // The path of the value that made a write fail, once one did.
  refusedAt?: string;
}

const evaluationScope = new AsyncLocalStorage<EvaluationScope>();

export const LEGACY_EVALUATION_CODE = "legacy_evaluation";

export class LegacyEvaluationError extends Error {
  readonly code = LEGACY_EVALUATION_CODE;

  constructor(readonly path: string) {
    super(legacyEvaluationMessage(path));
    this.name = "LegacyEvaluationError";
  }
}

// The path reported for a body that is not JSON text, so no value could be read.
export const UNREADABLE_BODY = "(unreadable body)";

// The text an agent gets. It names the place of the value and never the value.
export function legacyEvaluationMessage(path: string): string {
  const reason =
    "This write was refused. The target runs in legacy evaluation, or its evaluation version could not be confirmed.";

  if (path === UNREADABLE_BODY) {
    return `${reason} The request is not JSON text, so it could not be checked. This tool cannot write to such a target.`;
  }

  return [
    reason,
    "Legacy evaluation rewrites each backslash escape in code before the code runs, which can change what the code does.",
    `The value at "${path}" holds such an escape. The path is in the request the server builds, not in the tool input.`,
    "Causes: a text value with a double quote, backslash, tab or line break. A single quote in a call argument. A brace in a query text value. split with newline or commaOrNewline. A widget reference in an email query, which cannot be written to such a target.",
    "Remove the cause and retry. A value that is already stored on a page also blocks each later write of that page, until one call replaces it.",
    "An application created now does not have this limit.",
  ].join(" ");
}

// Runs one tool call with its own record of what it read. `refusal` builds the tool result for a refused write.
// A tool may catch the error of a refused write and return its own text, so the result is replaced here. `refusal`
// gets what the tool answered, when it answered, because an earlier write of the same call may have succeeded.
export async function withEvaluationScope<T>(
  run: () => Promise<T> | T,
  refusal: (path: string, outcome?: T) => T,
): Promise<T> {
  const scope: EvaluationScope = { current: false, legacy: false };

  return evaluationScope.run(scope, async () => {
    try {
      const outcome = await run();

      return scope.refusedAt === undefined
        ? outcome
        : refusal(scope.refusedAt, outcome);
    } catch (error) {
      if (scope.refusedAt !== undefined) return refusal(scope.refusedAt);

      throw error;
    }
  });
}

// Records the evaluation mode of an app this tool call targets.
export function noteEvaluation(current: boolean): void {
  const scope = evaluationScope.getStore();

  if (scope === undefined) return;

  if (current) scope.current = true;
  else scope.legacy = true;
}

const APPLICATION_PAGES_ROUTE = /^\/api\/v1\/pages\?applicationId=/;

// Records the evaluation mode from the answer to an upstream read.
// - The pages route carries the application. Its mode counts whether or not it has a version.
// - Any other answer counts only when it states a version itself.
export function noteEvaluationFromRead(path: string, data: unknown): void {
  if (!isRecord(data)) return;

  if (APPLICATION_PAGES_ROUTE.test(path)) {
    if (isRecord(data.application)) {
      noteEvaluation(isCurrentEvaluation(data.application));
    }

    return;
  }

  if (Object.hasOwn(data, "evaluationVersion")) {
    noteEvaluation(isCurrentEvaluation(data));
  }
}

// Writes that store no code in an existing application:
// - the import of a new application. The artifact sets the current version, and build_application reads the
//   application back and warns when the server did not keep it.
// - the run of a stored action. Its body holds run-time parameter values, not code that is stored.
// - a datasource trigger. The server hands the body to the plugin and stores nothing.
//
// A new datasource stays checked. The client runs a binding in a datasource header as code.
const UNCHECKED_WRITES = [
  /^\/api\/v1\/applications\/import\/[^/?]+$/,
  /^\/api\/v1\/actions\/execute(\?|$)/,
  /^\/api\/v1\/datasources\/[A-Za-z0-9_-]+\/trigger$/,
];

function refuse(path: string): never {
  const scope = evaluationScope.getStore();

  if (scope !== undefined) scope.refusedAt ??= path;

  throw new LegacyEvaluationError(path);
}

// Called before every upstream request. Throws when a write could change meaning under legacy evaluation.
//
// The check is skipped only when this tool call proved the current version and saw no legacy app. With no tool
// call, or no such proof, the check applies. A body that cannot be read as JSON is refused.
export function assertSafeForLegacyEvaluation(
  path: string,
  init: { method?: string; body?: unknown } | undefined,
): void {
  const method = (init?.method ?? "GET").toUpperCase();

  if (method === "GET" || method === "HEAD") return;

  const scope = evaluationScope.getStore();

  if (scope !== undefined && scope.current && !scope.legacy) return;

  if (UNCHECKED_WRITES.some((route) => route.test(path))) return;

  const body = init?.body;

  if (body === undefined || body === null) return;

  if (typeof body !== "string") refuse(UNREADABLE_BODY);

  let parsed: unknown;

  try {
    parsed = JSON.parse(body);
  } catch {
    refuse(UNREADABLE_BODY);
  }

  const found = findLegacyEscape(parsed);

  if (found !== undefined) refuse(found);
}
