import {
  buildCanvasSizeUpdatePayload,
  CANVAS_SIZES,
  canvasSizeSchema,
  fingerprintCanvasSize,
  isApplicationObject,
  knownCanvasSize,
  projectCanvasSize,
  usesFixedLayout,
} from "./canvasSize.js";

// A stored application with fields that a read must never return.
const storedApplication = {
  id: "app1",
  name: "Orders",
  slug: "orders-slug",
  workspaceId: "workspace-1",
  appLayout: { type: "TABLET" },
  applicationDetail: { appPositioning: { type: "FIXED" } },
  gitApplicationMetadata: {
    branchName: "feature/x",
    remoteUrl: "git@example.test:acme/orders.git",
  },
  userPermissions: ["manage:applications"],
  policies: [{ permission: "read:applications", permissionGroups: ["pg1"] }],
};

describe("canvas size projection", () => {
  it("returns only the size and a revision", () => {
    const projection = projectCanvasSize("app1", storedApplication);

    expect(projection).toEqual({
      size: "TABLET",
      revision: fingerprintCanvasSize("app1", "TABLET"),
    });
    // eslint-disable-next-line @appsmith/object-keys
    expect(Object.keys(projection).sort()).toEqual(["revision", "size"]);
    expect(projection.revision).toMatch(/^[a-f0-9]{64}$/);
  });

  it.each(CANVAS_SIZES)("keeps the known size %s", (size) => {
    expect(projectCanvasSize("app1", { appLayout: { type: size } }).size).toBe(
      size,
    );
  });

  it.each([
    ["an unknown name", { appLayout: { type: "WIDE-MARKER" } }],
    ["a lower-case name", { appLayout: { type: "desktop" } }],
    ["a number", { appLayout: { type: 7 } }],
    ["an object", { appLayout: { type: { name: "DESKTOP" } } }],
    ["no type", { appLayout: {} }],
    ["a null layout", { appLayout: null }],
    ["no layout", {}],
    ["no application", undefined],
  ])("reads %s as FLUID and never returns the stored value", (_label, app) => {
    const projection = projectCanvasSize("app1", app);

    expect(projection.size).toBe("FLUID");
    expect(JSON.stringify(projection)).not.toContain("WIDE-MARKER");
  });

  it("maps only exact names to a known size", () => {
    expect(knownCanvasSize("MOBILE")).toBe("MOBILE");
    expect(knownCanvasSize("mobile")).toBeUndefined();
    expect(knownCanvasSize(" MOBILE")).toBeUndefined();
    expect(knownCanvasSize(undefined)).toBeUndefined();
  });
});

describe("canvas size revision", () => {
  it("changes with the size and with the application id", () => {
    const base = fingerprintCanvasSize("app1", "DESKTOP");

    expect(fingerprintCanvasSize("app1", "DESKTOP")).toBe(base);
    expect(fingerprintCanvasSize("app1", "TABLET")).not.toBe(base);
    expect(fingerprintCanvasSize("app2", "DESKTOP")).not.toBe(base);
  });

  it("does not change with any other field of the application", () => {
    const first = projectCanvasSize("app1", storedApplication);
    const second = projectCanvasSize("app1", {
      ...storedApplication,
      name: "Renamed",
      gitApplicationMetadata: { branchName: "other" },
      policies: [],
    });

    expect(second.revision).toBe(first.revision);
  });
});

describe("fixed layout check", () => {
  it.each([
    ["no application detail", {}],
    ["a null application detail", { applicationDetail: null }],
    ["no positioning", { applicationDetail: {} }],
    ["a null positioning", { applicationDetail: { appPositioning: null } }],
    ["no positioning type", { applicationDetail: { appPositioning: {} } }],
    [
      "a null positioning type",
      { applicationDetail: { appPositioning: { type: null } } },
    ],
    [
      "the FIXED positioning type",
      { applicationDetail: { appPositioning: { type: "FIXED" } } },
    ],
  ])("counts %s as fixed", (_label, application) => {
    expect(usesFixedLayout(application)).toBe(true);
  });

  it.each([
    ["AUTO"],
    ["fixed"],
    ["SOMETHING_NEW"],
    [""],
    [0],
    [{ type: "FIXED" }],
  ])("does not count the positioning type %j as fixed", (type) => {
    expect(
      usesFixedLayout({ applicationDetail: { appPositioning: { type } } }),
    ).toBe(false);
  });

  it.each([["a string"], [7], [null], [undefined], [[{}]]])(
    "does not count %j as an application object, or as fixed",
    (value) => {
      expect(isApplicationObject(value)).toBe(false);
      expect(usesFixedLayout(value)).toBe(false);
    },
  );

  it("counts an object as an application object", () => {
    expect(isApplicationObject({})).toBe(true);
    expect(isApplicationObject(storedApplication)).toBe(true);
  });
});

describe("canvas size update payload", () => {
  it.each(CANVAS_SIZES)("holds the type %s and nothing else", (size) => {
    expect(JSON.stringify(buildCanvasSizeUpdatePayload(size))).toBe(
      `{"type":"${size}"}`,
    );
  });

  it.each([["desktop"], ["WIDE"], [""], [null], [undefined], [7], [{}]])(
    "refuses the value %j",
    (value) => {
      expect(canvasSizeSchema.safeParse(value).success).toBe(false);
      expect(() => buildCanvasSizeUpdatePayload(value)).toThrow();
    },
  );
});
