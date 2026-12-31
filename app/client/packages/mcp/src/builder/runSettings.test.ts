import {
  compileRestApi,
  buildRestActionDto,
  mcpAuthoredRestConfig,
  restApiSpecSchema,
  restTimeoutPatch,
} from "./restApi.js";
import {
  keptRequestSettings,
  mayRunWithoutUser,
  restoredTimeoutMs,
  runBehaviorFromServer,
  runSettingsOf,
  takeFunctionRunBehaviors,
  takeRunSettings,
  withTimeout,
} from "./runSettings.js";

describe("takeRunSettings", () => {
  it("takes both settings out of the spec and leaves the rest", () => {
    expect(
      takeRunSettings({ name: "q", runBehavior: "manual", timeoutMs: 20000 }),
    ).toEqual({
      ok: true,
      spec: { name: "q" },
      settings: { runBehavior: "manual", timeoutMs: 20000 },
    });
  });

  it("returns no settings when the spec has none", () => {
    expect(takeRunSettings({ name: "q" })).toEqual({
      ok: true,
      spec: { name: "q" },
      settings: {},
    });
  });

  it("passes a spec that is not an object on, for the tool's own schema to refuse", () => {
    expect(takeRunSettings("text")).toEqual({
      ok: true,
      spec: "text",
      settings: {},
    });
  });

  it.each([
    [{ timeoutMs: 99 }, "timeoutMs"],
    [{ timeoutMs: 60001 }, "timeoutMs"],
    [{ timeoutMs: 1500.5 }, "timeoutMs"],
    [{ timeoutMs: null }, "timeoutMs"],
    [{ runBehavior: "MANUAL" }, "runBehavior"],
    [{ runBehavior: "onPageUnload" }, "runBehavior"],
  ])("refuses %j", (spec, field) => {
    const taken = takeRunSettings(spec);

    expect(taken.ok).toBe(false);
    expect(taken.ok ? [] : taken.issues.map((issue) => issue.path[0])).toEqual([
      field,
    ]);
  });

  it.each([100, 60000])("accepts the limit %d", (timeoutMs) => {
    expect(takeRunSettings({ timeoutMs }).ok).toBe(true);
  });
});

describe("reading stored run settings", () => {
  it.each([
    ["MANUAL", "manual"],
    ["ON_PAGE_LOAD", "onPageLoad"],
    ["AUTOMATIC", "automatic"],
    ["ON_PAGE_UNLOAD", undefined],
    [undefined, undefined],
  ])("reads %s as %s", (stored, name) => {
    expect(runBehaviorFromServer(stored)).toBe(name);
  });

  it("reads the edit copy of an action", () => {
    expect(
      runSettingsOf({
        runBehaviour: "MANUAL",
        unpublishedAction: {
          runBehaviour: "AUTOMATIC",
          actionConfiguration: { timeoutInMillisecond: 30000 },
        },
      }),
    ).toEqual({ runBehavior: "automatic", timeoutMs: 30000 });
  });

  it("does not guess from executeOnLoad when the stored run behaviour has no MCP name", () => {
    expect(
      runSettingsOf({ runBehaviour: "ON_PAGE_UNLOAD", executeOnLoad: true }),
    ).toEqual({ timeoutMs: 10000 });
  });

  it.each([0, -1, "20000", undefined])(
    "reads the timeout %j as the server default",
    (timeoutInMillisecond) => {
      expect(
        runSettingsOf({ actionConfiguration: { timeoutInMillisecond } })
          .timeoutMs,
      ).toBe(10000);
      expect(restoredTimeoutMs({ timeoutInMillisecond })).toBeUndefined();
    },
  );
});

describe("writing the timeout", () => {
  it("leaves the DTO alone with no timeout", () => {
    const dto = { name: "q", actionConfiguration: { body: "x" } };

    expect(withTimeout(dto, undefined)).toBe(dto);
  });

  it("sets the timeout and keeps the rest of the configuration", () => {
    expect(
      withTimeout({ name: "q", actionConfiguration: { body: "x" } }, 20000),
    ).toEqual({
      name: "q",
      actionConfiguration: { body: "x", timeoutInMillisecond: 20000 },
    });
  });

  it("only a DTO its builder marked as a read may run without a user action", () => {
    expect(mayRunWithoutUser({ executeOnLoad: true })).toBe(true);
    expect(mayRunWithoutUser({ executeOnLoad: false })).toBe(false);
    expect(mayRunWithoutUser({})).toBe(false);
    expect(mayRunWithoutUser({ executeOnLoad: "true" })).toBe(false);
  });
});

describe("restTimeoutPatch", () => {
  const spec = restApiSpecSchema.parse({
    name: "listUsers",
    applicationId: "app1",
    pageId: "p1",
    datasourceId: "ds1",
    method: "GET",
    path: "/users",
  });
  const written = () =>
    buildRestActionDto(spec, compileRestApi(spec)).actionConfiguration as {
      formData: Record<string, unknown>;
    } & Record<string, unknown>;

  it("writes a new marker for a config the MCP wrote, so the config stays readable", () => {
    const config = written();
    const patch = restTimeoutPatch(config, 45000);
    const patched = { ...config, ...patch };

    expect(patch.timeoutInMillisecond).toBe(45000);
    expect(mcpAuthoredRestConfig(patched)).not.toBeUndefined();
    // The timeout alone, with the old marker, hides the config. This is why the patch carries a marker.
    expect(
      mcpAuthoredRestConfig({ ...config, timeoutInMillisecond: 45000 }),
    ).toBeUndefined();
  });

  it("keeps the other formData keys", () => {
    const config = written();
    const patch = restTimeoutPatch(config, 45000) as {
      formData: Record<string, unknown>;
    };

    expect(patch.formData.apiContentType).toBe(config.formData.apiContentType);
  });

  it("adds no marker to a config that was edited, so it stays hidden", () => {
    const edited = { ...written(), path: "/edited" };
    const patch = restTimeoutPatch(edited, 45000);

    expect(patch).toEqual({ timeoutInMillisecond: 45000 });
    expect(mcpAuthoredRestConfig({ ...edited, ...patch })).toBeUndefined();
  });

  it("the builder writes a valid marker with a timeout", () => {
    const config = buildRestActionDto(spec, compileRestApi(spec), 30000)
      .actionConfiguration as Record<string, unknown>;

    expect(config.timeoutInMillisecond).toBe(30000);
    expect(mcpAuthoredRestConfig(config)).not.toBeUndefined();
  });
});

describe("takeFunctionRunBehaviors", () => {
  it("takes manual out of each function and names the functions", () => {
    expect(
      takeFunctionRunBehaviors({
        name: "Helpers",
        functions: [
          { name: "a", returns: 1, runBehavior: "manual" },
          { name: "b", returns: 2 },
        ],
      }),
    ).toEqual({
      ok: true,
      spec: {
        name: "Helpers",
        functions: [
          { name: "a", returns: 1 },
          { name: "b", returns: 2 },
        ],
      },
      manual: new Set(["a"]),
    });
  });

  it.each([null, "text", { name: "x" }, { functions: "none" }])(
    "passes %j on, for the tool's own schema to refuse",
    (raw) => {
      expect(takeFunctionRunBehaviors(raw)).toEqual({
        ok: true,
        spec: raw,
        manual: new Set(),
      });
    },
  );

  it("leaves a function that is not an object in place", () => {
    const taken = takeFunctionRunBehaviors({ functions: ["text", null, []] });

    expect(taken).toEqual({
      ok: true,
      spec: { functions: ["text", null, []] },
      manual: new Set(),
    });
  });

  it.each(["onPageLoad", "automatic"])("refuses %s", (runBehavior) => {
    const taken = takeFunctionRunBehaviors({
      functions: [{ name: "load", runBehavior }],
    });

    expect(taken.ok).toBe(false);
    expect("refused" in taken ? taken.refused : "").toContain(
      `"${runBehavior}" is not allowed for the function "load"`,
    );
  });

  it("names the field of a value that is not a run behavior", () => {
    const taken = takeFunctionRunBehaviors({
      functions: [{ name: "a" }, { name: "b", runBehavior: 1 }],
    });

    expect("issues" in taken ? taken.issues[0].path : []).toEqual([
      "functions",
      1,
      "runBehavior",
    ]);
  });
});

describe("keptRequestSettings", () => {
  it("returns the stored settings the server would reset", () => {
    expect(
      keptRequestSettings({
        path: "/x",
        encodeParamsToggle: false,
        paginationType: "PAGE_NO",
      }),
    ).toEqual({ encodeParamsToggle: false, paginationType: "PAGE_NO" });
  });

  it.each([
    undefined,
    null,
    {},
    { encodeParamsToggle: "no", paginationType: 3 },
  ])("returns nothing for %p", (config) => {
    expect(keptRequestSettings(config)).toEqual({});
  });
});
