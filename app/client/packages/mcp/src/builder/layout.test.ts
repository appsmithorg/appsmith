import {
  LATEST_DSL_VERSION,
  preparePageDslForSave,
  repairEmptyBindingPathLists,
  UNVERSIONED_PAGE_DSL_VERSION,
} from "./layout.js";

describe("preparePageDslForSave", () => {
  // The root canvas that an older create_page stored.
  const unversioned = {
    widgetName: "MainContainer",
    type: "CANVAS_WIDGET",
    widgetId: "0",
    snapColumns: 64,
    dynamicBindingPathList: [],
    children: [{ widgetName: "Button1", leftColumn: 0, rightColumn: 24 }],
  };

  it("adds a version to a 64-column page with no version", () => {
    const before = JSON.stringify(unversioned);

    expect(preparePageDslForSave(unversioned)).toEqual({
      ...unversioned,
      version: UNVERSIONED_PAGE_DSL_VERSION,
      containerStyle: "none",
      canExtend: true,
    });
    // The input is not changed.
    expect(JSON.stringify(unversioned)).toBe(before);
  });

  // MCP could first edit a page with no version when 95 was the latest. Such a page must not skip later migrations.
  it("does not raise the added version when the latest version changes", () => {
    expect(UNVERSIONED_PAGE_DSL_VERSION).toBe(95);
  });

  it("keeps canvas settings that the page already has", () => {
    const page = { ...unversioned, containerStyle: "card", canExtend: false };

    expect(preparePageDslForSave(page)).toEqual({
      ...page,
      version: UNVERSIONED_PAGE_DSL_VERSION,
    });
  });

  it.each([
    ["an older version", 80],
    ["the latest version", LATEST_DSL_VERSION],
    ["a newer version", LATEST_DSL_VERSION + 1],
  ])("does not change a page with %s", (_label, version) => {
    const page = { ...unversioned, version };

    expect(preparePageDslForSave(page)).toBe(page);
  });

  // These pages use the old 16-column grid, so they need the migrations.
  it.each([
    ["the old 16-column grid", 16],
    ["no column count", undefined],
  ])("does not add a version to a page with %s", (_label, snapColumns) => {
    const page = { ...unversioned, snapColumns };

    expect(preparePageDslForSave(page)).toBe(page);
  });

  it("also replaces an empty-object dynamicBindingPathList", () => {
    expect(
      preparePageDslForSave({ ...unversioned, dynamicBindingPathList: {} }),
    ).toEqual({
      ...unversioned,
      version: UNVERSIONED_PAGE_DSL_VERSION,
      containerStyle: "none",
      canExtend: true,
    });
  });
});

describe("repairEmptyBindingPathLists", () => {
  it("returns the same object for a DSL that needs no repair", () => {
    const dsl = {
      widgetName: "MainContainer",
      dynamicBindingPathList: [],
      children: [
        {
          widgetName: "Text1",
          dynamicBindingPathList: [{ key: "text" }],
          children: [{ widgetName: "Inner" }],
        },
      ],
    };

    expect(repairEmptyBindingPathLists(dsl)).toBe(dsl);
  });

  it("replaces an empty object on the root and does not change the input", () => {
    const dsl = { widgetName: "MainContainer", dynamicBindingPathList: {} };
    const repaired = repairEmptyBindingPathLists(dsl);

    expect(repaired).toEqual({
      widgetName: "MainContainer",
      dynamicBindingPathList: [],
    });
    expect(dsl.dynamicBindingPathList).toEqual({});
  });

  it.each([
    ["an object with keys", { key: "text" }],
    ["a string", "text"],
    ["a number", 0],
    ["null", null],
  ])("keeps %s as it is", (_label, list) => {
    const dsl = { widgetName: "Text1", dynamicBindingPathList: list };

    expect(repairEmptyBindingPathLists(dsl)).toBe(dsl);
  });

  it("keeps children that are not objects", () => {
    const children = [null, "text", 7, ["nested"]];
    const dsl = {
      widgetName: "MainContainer",
      dynamicBindingPathList: {},
      children,
    };
    const repaired = repairEmptyBindingPathLists(dsl);

    expect(repaired.dynamicBindingPathList).toEqual([]);
    expect(repaired.children).toBe(children);
  });

  it.each([
    ["an object", { widgetName: "Text1", dynamicBindingPathList: {} }],
    ["a string", "Text1"],
    ["null", null],
  ])("does not walk children that is %s", (_label, children) => {
    const dsl = { widgetName: "MainContainer", children };

    expect(repairEmptyBindingPathLists(dsl)).toBe(dsl);
  });

  it("repairs a widget nested several levels deep and keeps the other widgets", () => {
    const sibling = {
      widgetName: "Table1",
      dynamicBindingPathList: [{ key: "tableData" }],
      children: [{ widgetName: "TableInner" }],
    };
    const deep = {
      widgetName: "Text1",
      dynamicBindingPathList: {},
      dynamicTriggerPathList: {},
    };
    const deepSibling = { widgetName: "Button1" };
    const canvas = { widgetName: "Canvas1", children: [deepSibling, deep] };
    const container = { widgetName: "Container1", children: [canvas] };
    const dsl = {
      widgetName: "MainContainer",
      dynamicBindingPathList: [],
      children: [sibling, container],
    };
    const before = JSON.stringify(dsl);
    const repaired = repairEmptyBindingPathLists(dsl);

    expect(repaired).toEqual({
      widgetName: "MainContainer",
      dynamicBindingPathList: [],
      children: [
        sibling,
        {
          widgetName: "Container1",
          children: [
            {
              widgetName: "Canvas1",
              children: [
                deepSibling,
                {
                  widgetName: "Text1",
                  dynamicBindingPathList: [],
                  dynamicTriggerPathList: {},
                },
              ],
            },
          ],
        },
      ],
    });
    // The input is not changed.
    expect(JSON.stringify(dsl)).toBe(before);
    expect(repaired).not.toBe(dsl);
    // Widgets off the repaired path are the same objects.
    expect(repaired.children[0]).toBe(sibling);

    const repairedCanvas = (repaired.children[1] as typeof container)
      .children[0];

    expect(repairedCanvas.children[0]).toBe(deepSibling);
    expect(repairedCanvas.children[1]).not.toBe(deep);
  });
});
