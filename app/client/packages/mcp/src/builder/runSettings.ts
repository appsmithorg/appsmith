import { z } from "zod";

// When an action runs, and how long it may run. The query tools and update_action share these two settings.
//
// - `runBehavior` names when the action runs. The server stores it as `runBehaviour`.
// - `timeoutMs` is the time the action may run. The server stores it as `actionConfiguration.timeoutInMillisecond`.

export const RUN_BEHAVIOR_TO_SERVER = {
  manual: "MANUAL",
  onPageLoad: "ON_PAGE_LOAD",
  automatic: "AUTOMATIC",
} as const;

export type RunBehavior = keyof typeof RUN_BEHAVIOR_TO_SERVER;
export type ServerRunBehaviour = (typeof RUN_BEHAVIOR_TO_SERVER)[RunBehavior];

// The server accepts 0 to 60000 (ActionConfiguration.MAX_TIMEOUT_VALUE) and reads 0 as its default of 10000.
export const MIN_TIMEOUT_MS = 100;
export const MAX_TIMEOUT_MS = 60000;
export const DEFAULT_TIMEOUT_MS = 10000;

export const runBehaviorSchema = z.enum(["manual", "onPageLoad", "automatic"], {
  errorMap: () => ({
    message: 'must be "manual", "onPageLoad" or "automatic"',
  }),
});

export const timeoutMsSchema = z
  .number({
    invalid_type_error: `must be a whole number of milliseconds from ${MIN_TIMEOUT_MS} to ${MAX_TIMEOUT_MS}`,
  })
  .int(
    `must be a whole number of milliseconds from ${MIN_TIMEOUT_MS} to ${MAX_TIMEOUT_MS}`,
  )
  .min(MIN_TIMEOUT_MS, `must be at least ${MIN_TIMEOUT_MS} milliseconds`)
  .max(MAX_TIMEOUT_MS, `must be at most ${MAX_TIMEOUT_MS} milliseconds`);

export const runSettingsShape = {
  runBehavior: runBehaviorSchema.optional(),
  timeoutMs: timeoutMsSchema.optional(),
};

const runSettingsSchema = z.object(runSettingsShape).strict();

export type RunSettings = z.infer<typeof runSettingsSchema>;

// Takes `runBehavior` and `timeoutMs` out of a raw tool spec. Each query tool has its own strict spec schema, so
// the two shared keys are read here and the rest goes to that schema unchanged.
export function takeRunSettings(
  raw: unknown,
):
  | { ok: true; spec: unknown; settings: RunSettings }
  | { ok: false; issues: z.ZodIssue[] } {
  if (raw === null || typeof raw !== "object" || Array.isArray(raw)) {
    return { ok: true, spec: raw, settings: {} };
  }

  const { runBehavior, timeoutMs, ...spec } = raw as Record<string, unknown>;
  const parsed = runSettingsSchema.safeParse({
    ...(runBehavior === undefined ? {} : { runBehavior }),
    ...(timeoutMs === undefined ? {} : { timeoutMs }),
  });

  if (!parsed.success) return { ok: false, issues: parsed.error.issues };

  return { ok: true, spec, settings: parsed.data };
}

// The MCP name of a stored run behaviour. A value the MCP has no name for, such as ON_PAGE_UNLOAD, gives undefined.
export function runBehaviorFromServer(value: unknown): RunBehavior | undefined {
  const names = Object.keys(RUN_BEHAVIOR_TO_SERVER) as RunBehavior[];

  return names.find((name) => RUN_BEHAVIOR_TO_SERVER[name] === value);
}

// The stored timeout, read as the server reads it: a missing or non-positive value means the default.
export function storedTimeoutMs(actionConfiguration: unknown): number {
  const stored = (actionConfiguration as { timeoutInMillisecond?: unknown })
    ?.timeoutInMillisecond;

  return typeof stored === "number" && stored > 0 ? stored : DEFAULT_TIMEOUT_MS;
}

// The stored timeout to write again when an update rewrites the config, or undefined when the action has none.
export function restoredTimeoutMs(
  actionConfiguration: unknown,
): number | undefined {
  const stored = (actionConfiguration as { timeoutInMillisecond?: unknown })
    ?.timeoutInMillisecond;

  return typeof stored === "number" && stored > 0 ? stored : undefined;
}

// The run settings of a stored action, for get_action. An older action has no `runBehaviour`, only `executeOnLoad`.
export function runSettingsOf(action: unknown): {
  runBehavior?: RunBehavior;
  timeoutMs: number;
} {
  const entry = action as {
    unpublishedAction?: Record<string, unknown>;
  } | null;
  const source = (entry?.unpublishedAction ?? entry ?? {}) as {
    runBehaviour?: unknown;
    executeOnLoad?: unknown;
    actionConfiguration?: unknown;
  };
  const runBehavior =
    runBehaviorFromServer(source.runBehaviour) ??
    (source.runBehaviour !== undefined
      ? undefined
      : source.executeOnLoad === true
        ? "onPageLoad"
        : source.executeOnLoad === false
          ? "manual"
          : undefined);

  return {
    ...(runBehavior === undefined ? {} : { runBehavior }),
    timeoutMs: storedTimeoutMs(source.actionConfiguration),
  };
}

// An action DTO with the timeout set. With no timeout it returns the DTO unchanged.
export function withTimeout(
  dto: Record<string, unknown>,
  timeoutMs: number | undefined,
): Record<string, unknown> {
  if (timeoutMs === undefined) return dto;

  return {
    ...dto,
    actionConfiguration: {
      ...((dto.actionConfiguration as Record<string, unknown>) ?? {}),
      timeoutInMillisecond: timeoutMs,
    },
  };
}

// True when the builder marked the action as a read that may run with no user action. Each query builder sets
// `executeOnLoad` to true only for its read operations, for example a REST GET or a SQL SELECT.
export function mayRunWithoutUser(dto: Record<string, unknown>): boolean {
  return dto.executeOnLoad === true;
}

export const RUN_BEHAVIOR_NOT_ALLOWED = "run_behavior_not_allowed";

export function runBehaviorNotAllowedMessage(runBehavior: RunBehavior): string {
  return `runBehavior "${runBehavior}" is not allowed for this action. Only a read can run with no user action: a REST GET, a SQL SELECT, a Mongo find with no param values, a Redis read command, a Sheets read or a GraphQL query. An action that writes, sends email or reads param values stays "manual". Run it from a widget event or a JS object function`;
}
