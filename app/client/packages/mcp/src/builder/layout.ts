import { randomUUID } from "node:crypto";

// Appsmith canvas grid geometry (from the client's GridDefaults).
export const GRID_COLUMNS = 64;
export const ROW_HEIGHT = 10;
export const ROOT_WIDGET_ID = "0";
export const ROOT_WIDGET_NAME = "MainContainer";

// The page DSL version the compiler emits. It MUST equal @shared/dsl's LATEST_DSL_VERSION: the client runs
// migrateDSL on every load, applying every transform from the DSL's version up to LATEST. Emitting an older number
// makes it rescale and rewrite our widgets (e.g. migration 075 flips a single-line input to MULTI_LINE_TEXT after an
// earlier grid-density scale). Emitting LATEST means zero migrations run and our widgets render exactly as built.
// A drift test asserts this equals the live constant so an Appsmith version bump can't silently regress it.
export const LATEST_DSL_VERSION = 95;
// The version given to a stored page that has none (see preparePageDslForSave). It is the version that was the latest
// when create_page stopped storing pages without one. Do NOT raise it with LATEST_DSL_VERSION: such a page still needs
// every migration added after this version.
export const UNVERSIONED_PAGE_DSL_VERSION = 95;
const ROW_GAP = 1;
// Recomputed by the layout engine on render; sensible seed values keep the imported DSL well-formed.
const DEFAULT_PARENT_COLUMN_SPACE = 10;

export type WidgetNode = Record<string, unknown> & {
  widgetId: string;
  widgetName: string;
  type: string;
  topRow: number;
  bottomRow: number;
  leftColumn: number;
  rightColumn: number;
  children?: WidgetNode[];
};

export type IdGenerator = () => string;

export function randomIdGenerator(): IdGenerator {
  return () => randomUUID().replace(/-/g, "").slice(0, 10);
}

// Deterministic ids for tests/snapshots.
export function sequentialIdGenerator(prefix = "w"): IdGenerator {
  let n = 0;

  return () => `${prefix}${(n += 1)}`;
}

// Allocates unique widget names within a page (Table, Table1, Table2, ...), seeded by names already present in the
// page so edits never collide with existing widgets.
export class NameAllocator {
  private readonly used = new Set<string>();

  constructor(existing: Iterable<string> = []) {
    for (const name of existing) this.used.add(name);
  }

  allocate(base: string): string {
    if (!this.used.has(base)) {
      this.used.add(base);

      return base;
    }

    let index = 1;

    while (this.used.has(`${base}${index}`)) index += 1;

    const name = `${base}${index}`;

    this.used.add(name);

    return name;
  }
}

export interface StampParams {
  widgetId: string;
  widgetName: string;
  appsmithType: string;
  version: number;
  parentId: string;
  topRow: number;
  leftColumn: number;
  columns: number;
  rows: number;
  props: Record<string, unknown>;
  children?: WidgetNode[];
}

export function stampWidget(params: StampParams): WidgetNode {
  const bottomRow = params.topRow + params.rows;
  const rightColumn = params.leftColumn + params.columns;

  return {
    ...params.props,
    widgetId: params.widgetId,
    widgetName: params.widgetName,
    type: params.appsmithType,
    version: params.version,
    parentId: params.parentId,
    renderMode: "CANVAS",
    // Widgets are visible by default, but a template may opt out — a modal ships CLOSED (isVisible: false) and is
    // opened via a showModal event, so it must never render on page load. props is spread above, so honour an
    // explicit value from it rather than clobbering it.
    isVisible: (params.props as { isVisible?: boolean }).isVisible ?? true,
    isLoading: false,
    topRow: params.topRow,
    bottomRow,
    leftColumn: params.leftColumn,
    rightColumn,
    mobileTopRow: params.topRow,
    mobileBottomRow: bottomRow,
    mobileLeftColumn: params.leftColumn,
    mobileRightColumn: rightColumn,
    parentColumnSpace: DEFAULT_PARENT_COLUMN_SPACE,
    parentRowSpace: ROW_HEIGHT,
    ...(params.children !== undefined ? { children: params.children } : {}),
  };
}

export function createRootCanvas(): WidgetNode {
  return {
    widgetName: ROOT_WIDGET_NAME,
    type: "CANVAS_WIDGET",
    // The root widget's version is the page DSL version migrateDSL reads; emit LATEST so no migrations run.
    version: LATEST_DSL_VERSION,
    widgetId: ROOT_WIDGET_ID,
    backgroundColor: "none",
    snapColumns: GRID_COLUMNS,
    parentColumnSpace: 1,
    parentRowSpace: 1,
    leftColumn: 0,
    rightColumn: GRID_COLUMNS * DEFAULT_PARENT_COLUMN_SPACE,
    topRow: 0,
    bottomRow: 380,
    containerStyle: "none",
    detachFromLayout: true,
    canExtend: true,
    minHeight: 380,
    dynamicBindingPathList: [],
    dynamicTriggerPathList: [],
    children: [],
  };
}

// Returns the page DSL with every empty-object `dynamicBindingPathList` replaced by an empty list.
// - Why: the server reads this field as a list and refuses the whole layout save when it is an object. Pages made
//   by an older create_page store `{}` on the root canvas.
// - Only an object with no keys is replaced. A non-empty object or any other type is sent as it is, and the server
//   refuses it.
// - The input is not changed. A DSL that needs no repair is returned as the same object.
export function repairEmptyBindingPathLists<T extends Record<string, unknown>>(
  node: T,
): T {
  const list = node.dynamicBindingPathList;
  const listIsEmptyObject =
    typeof list === "object" &&
    list !== null &&
    !Array.isArray(list) &&
    Object.keys(list).length === 0;
  const children: unknown = node.children;
  let repairedChildren: unknown[] | undefined;

  if (Array.isArray(children)) {
    const next = children.map((child: unknown) =>
      typeof child === "object" && child !== null && !Array.isArray(child)
        ? repairEmptyBindingPathLists(child as Record<string, unknown>)
        : child,
    );

    if (next.some((child, index) => child !== children[index])) {
      repairedChildren = next;
    }
  }

  if (!listIsEmptyObject && repairedChildren === undefined) return node;

  return {
    ...node,
    ...(listIsEmptyObject ? { dynamicBindingPathList: [] } : {}),
    ...(repairedChildren !== undefined ? { children: repairedChildren } : {}),
  };
}

// Returns the page DSL as a layout save must send it. The input is not changed.
// - Empty-object binding path lists become empty lists (see repairEmptyBindingPathLists).
// - A 64-column page with no version gets UNVERSIONED_PAGE_DSL_VERSION. An older create_page stored no version. The
//   next load then ran every old page migration, which made the widgets 4 times as wide and as tall.
// - The migrations also set `containerStyle` and `canExtend`. They no longer run, so a page without them gets them here.
// - A page that has a version keeps it. A page on the old 16-column grid is left alone, because it needs the migrations.
export function preparePageDslForSave<T extends Record<string, unknown>>(
  root: T,
): T {
  const repaired = repairEmptyBindingPathLists(root);

  if (repaired.version !== undefined || repaired.snapColumns !== GRID_COLUMNS) {
    return repaired;
  }

  return {
    containerStyle: "none",
    canExtend: true,
    ...repaired,
    version: UNVERSIONED_PAGE_DSL_VERSION,
  };
}

// An inner canvas's `rightColumn` is NOMINAL and never read as a width: the client rewrites it with the container's
// pixel width at render and snaps every canvas to the 64-column grid (occupancy.canvasColumns ignores it). Three
// values exist in the wild (editor: pixels; MCP before M6: the parent span; now: 64); none may be read as columns.
export function createInnerCanvas(
  widgetId: string,
  widgetName: string,
  parentId: string,
  columns: number,
  rows: number,
  children: WidgetNode[],
): WidgetNode {
  return {
    widgetName,
    type: "CANVAS_WIDGET",
    version: 1,
    widgetId,
    parentId,
    renderMode: "CANVAS",
    isVisible: true,
    detachFromLayout: true,
    canExtend: false,
    topRow: 0,
    bottomRow: rows,
    leftColumn: 0,
    rightColumn: columns,
    parentColumnSpace: 1,
    parentRowSpace: 1,
    dynamicBindingPathList: [],
    dynamicTriggerPathList: [],
    children,
  };
}

// The next free row on a canvas = the largest bottomRow among its children (0 when empty).
export function nextFreeRow(children: WidgetNode[]): number {
  return children.reduce(
    (max, child) =>
      Math.max(max, typeof child.bottomRow === "number" ? child.bottomRow : 0),
    0,
  );
}

export interface PlacementResult {
  // The canvas (root or a container's inner canvas) to append into.
  canvas: WidgetNode;
  // The enclosing container widget when `canvas` is a container's inner canvas. The caller grows its height to
  // encompass the canvas's new extent. Absent when appending to the root page canvas.
  container?: WidgetNode;
  // The starting topRow for the appended widget(s).
  topRow: number;
  // Human-readable note about how placement was resolved (reported back to the caller).
  note?: string;
}

function findWidgetNamed(
  node: WidgetNode,
  name: string,
): WidgetNode | undefined {
  if (node.widgetName === name) return node;

  for (const child of node.children ?? []) {
    const found = findWidgetNamed(child, name);

    if (found) return found;
  }

  return undefined;
}

function findParentCanvas(
  root: WidgetNode,
  target: WidgetNode,
): WidgetNode | undefined {
  const stack: WidgetNode[] = [root];

  while (stack.length) {
    const node = stack.pop()!;

    for (const child of node.children ?? []) {
      if (child.widgetId === target.widgetId) return node;

      stack.push(child);
    }
  }

  return undefined;
}

// Resolve where to append, honoring best-effort placement. Falls back to "append to the page canvas" and records a
// note when a target can't be honored.
export function resolvePlacement(
  root: WidgetNode,
  placement: { after?: string; inside?: string } | undefined,
): PlacementResult {
  if (placement?.inside) {
    const container = findWidgetNamed(root, placement.inside);
    const innerCanvas = container?.children?.find(
      (child) => child.type === "CANVAS_WIDGET",
    );

    if (innerCanvas) {
      return {
        canvas: innerCanvas,
        container,
        topRow: nextFreeRow(innerCanvas.children ?? []),
      };
    }

    return {
      canvas: root,
      topRow: nextFreeRow(root.children ?? []),
      note: `container "${placement.inside}" not found; appended to the page instead`,
    };
  }

  if (placement?.after) {
    const target = findWidgetNamed(root, placement.after);

    if (target) {
      const parent = findParentCanvas(root, target) ?? root;

      return {
        canvas: parent,
        topRow:
          typeof target.bottomRow === "number"
            ? target.bottomRow + ROW_GAP
            : nextFreeRow(parent.children ?? []),
      };
    }

    return {
      canvas: root,
      topRow: nextFreeRow(root.children ?? []),
      note: `widget "${placement.after}" not found; appended to the page instead`,
    };
  }

  return { canvas: root, topRow: nextFreeRow(root.children ?? []) };
}

// A Tabs widget's tabs, in display order (the client sorts `tabsObj` entries by `index`).
export interface TabEntry {
  id: string;
  label: string;
  index: number;
  isVisible: boolean;
}

export function tabEntriesOf(node: WidgetNode): TabEntry[] {
  if (node.type !== "TABS_WIDGET") return [];

  const tabsObj = node.tabsObj;

  if (
    tabsObj === null ||
    typeof tabsObj !== "object" ||
    Array.isArray(tabsObj)
  ) {
    return [];
  }

  const entries: TabEntry[] = [];

  for (const [id, raw] of Object.entries(tabsObj as Record<string, unknown>)) {
    const tab = raw as {
      label?: unknown;
      index?: unknown;
      isVisible?: unknown;
    } | null;

    if (tab !== null && typeof tab.label === "string") {
      entries.push({
        id,
        label: tab.label,
        index:
          typeof tab.index === "number" ? tab.index : Number.MAX_SAFE_INTEGER,
        isVisible: tab.isVisible !== false,
      });
    }
  }

  return entries.sort((a, b) => a.index - b.index);
}

export function tabLabelsOf(node: WidgetNode): string[] {
  return tabEntriesOf(node).map((tab) => tab.label);
}
