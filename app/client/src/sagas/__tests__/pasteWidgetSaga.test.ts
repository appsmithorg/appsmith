import type { ReduxAction } from "actions/ReduxActionTypes";
import type { PasteWidgetReduxAction } from "constants/WidgetConstants";
import { MAIN_CONTAINER_WIDGET_ID } from "constants/WidgetConstants";
import {
  ReduxActionErrorTypes,
  ReduxActionTypes,
} from "ee/constants/ReduxActionConstants";
import type { CanvasWidgetsReduxState } from "ee/reducers/entityReducers/canvasWidgetsReducer";
import {
  handlePastedModuleWidgetsSaga,
  shouldStopModuleWidgetPaste,
} from "ee/sagas/moduleInterfaceSaga";
import { updateAndSaveAnvilLayout } from "layoutSystems/anvil/utils/anvilChecksUtils";
import { cloneDeep } from "lodash";
import { expectSaga } from "redux-saga-test-plan";
import { getNewPositions } from "sagas/PasteWidgetUtils";
import {
  executeWidgetBlueprintBeforeOperations,
  traverseTreeAndExecuteBlueprintChildOperations,
} from "sagas/WidgetBlueprintSagas";
import { pasteWidgetSaga } from "sagas/WidgetOperationSagas";
import { getWidgets } from "sagas/selectors";
import {
  getCanvasWidth,
  getCurrentBasePageId,
} from "selectors/editorSelectors";
import { getDataTree } from "selectors/dataTreeSelectors";
import { getSelectedWidgets } from "selectors/ui";
import { getCopiedWidgets } from "utils/storage";
import WidgetFactory from "WidgetProvider/factory";

jest.mock("utils/storage", () => ({
  ...jest.requireActual("utils/storage"),
  getCopiedWidgets: jest.fn(),
}));

jest.mock("ee/sagas/moduleInterfaceSaga", () => ({
  ...jest.requireActual("ee/sagas/moduleInterfaceSaga"),
  shouldStopModuleWidgetPaste: jest.fn(),
  handlePastedModuleWidgetsSaga: jest.fn(),
}));

jest.mock("ee/RouteBuilder", () => ({
  ...jest.requireActual("ee/RouteBuilder"),
  builderURL: jest.fn(() => "/builder"),
}));

// Grouping reads the spaces of the other widgets on the canvas. The real
// function makes a new selector on each call, so the test gives it one that
// it can match.
const mockWidgetSpacesSelector = jest.fn();

jest.mock("selectors/editorSelectors", () => ({
  ...jest.requireActual("selectors/editorSelectors"),
  getContainerWidgetSpacesSelector: jest.fn(() => mockWidgetSpacesSelector),
}));

jest.mock("utils/history", () => ({
  __esModule: true,
  default: { push: jest.fn() },
}));

jest.mock("utils/helpers", () => ({
  ...jest.requireActual("utils/helpers"),
  flashElementsById: jest.fn(),
}));

const COPIED_WIDGET_ID = "copiedButtonId";

const copiedButton = {
  widgetId: COPIED_WIDGET_ID,
  widgetName: "Button1",
  type: "BUTTON_WIDGET",
  parentId: MAIN_CONTAINER_WIDGET_ID,
  topRow: 2,
  bottomRow: 6,
  leftColumn: 4,
  rightColumn: 20,
  parentRowSpace: 10,
  parentColumnSpace: 10,
};

const canvasWidgets = {
  [MAIN_CONTAINER_WIDGET_ID]: {
    widgetId: MAIN_CONTAINER_WIDGET_ID,
    widgetName: "MainContainer",
    type: "CANVAS_WIDGET",
    children: [COPIED_WIDGET_ID],
    topRow: 0,
    bottomRow: 100,
    leftColumn: 0,
    rightColumn: 64,
    parentRowSpace: 1,
    parentColumnSpace: 1,
  },
  [COPIED_WIDGET_ID]: copiedButton,
} as unknown as CanvasWidgetsReduxState;

const copiedWidgetGroups = [
  {
    widgetId: COPIED_WIDGET_ID,
    parentId: MAIN_CONTAINER_WIDGET_ID,
    list: [copiedButton],
  },
];

const pasteAction: ReduxAction<PasteWidgetReduxAction> = {
  type: ReduxActionTypes.PASTE_COPIED_WIDGET_INIT,
  payload: { groupWidgets: false, gridPosition: { top: 10, left: 4 } },
};

const groupAction: ReduxAction<PasteWidgetReduxAction> = {
  type: ReduxActionTypes.PASTE_COPIED_WIDGET_INIT,
  payload: { groupWidgets: true, gridPosition: { top: 10, left: 4 } },
};

const COPIED_CONTAINER_ID = "copiedContainerId";
const COPIED_CONTAINER_CANVAS_ID = "copiedContainerCanvasId";
const COPIED_CHILD_ID = "copiedChildButtonId";

const copiedContainer = {
  ...copiedButton,
  widgetId: COPIED_CONTAINER_ID,
  widgetName: "Container1",
  type: "CONTAINER_WIDGET",
  bottomRow: 30,
  children: [COPIED_CONTAINER_CANVAS_ID],
};

const copiedContainerCanvas = {
  ...copiedButton,
  widgetId: COPIED_CONTAINER_CANVAS_ID,
  widgetName: "Canvas1",
  type: "CANVAS_WIDGET",
  parentId: COPIED_CONTAINER_ID,
  topRow: 0,
  bottomRow: 280,
  children: [COPIED_CHILD_ID],
};

const copiedChildButton = {
  ...copiedButton,
  widgetId: COPIED_CHILD_ID,
  widgetName: "Button2",
  parentId: COPIED_CONTAINER_CANVAS_ID,
};

const copiedContainerList = [
  copiedContainer,
  copiedContainerCanvas,
  copiedChildButton,
];

const canvasWidgetsWithContainer = {
  [MAIN_CONTAINER_WIDGET_ID]: {
    ...canvasWidgets[MAIN_CONTAINER_WIDGET_ID],
    children: [COPIED_CONTAINER_ID],
  },
  [COPIED_CONTAINER_ID]: copiedContainer,
  [COPIED_CONTAINER_CANVAS_ID]: copiedContainerCanvas,
  [COPIED_CHILD_ID]: copiedChildButton,
} as unknown as CanvasWidgetsReduxState;

const actualHooks = jest.requireActual("ee/sagas/moduleInterfaceSaga");
const shouldStopPasteMock = shouldStopModuleWidgetPaste as jest.Mock;
const handlePastedWidgetsMock = handlePastedModuleWidgetsSaga as jest.Mock;

// The steps of the paste, in the order they ran.
let steps: string[] = [];
let savedWidgets: CanvasWidgetsReduxState | undefined;

interface RunPasteOptions {
  action?: ReduxAction<PasteWidgetReduxAction>;
  widgets?: CanvasWidgetsReduxState;
  selectedWidgetIds?: string[];
}

async function runPaste({
  action = pasteAction,
  selectedWidgetIds = [],
  widgets = canvasWidgets,
}: RunPasteOptions = {}) {
  const selectValues = new Map<unknown, unknown>([
    [getWidgets, cloneDeep(widgets)],
    [getDataTree, {}],
    [getCanvasWidth, 1000],
    [getCurrentBasePageId, "basePageId"],
    [getSelectedWidgets, selectedWidgetIds],
    // The canvas has no other widget that the new container can push down.
    [mockWidgetSpacesSelector, []],
  ]);

  return expectSaga(pasteWidgetSaga, action)
    .provide({
      // A selector that is not listed returns undefined.
      select: ({ selector }) => selectValues.get(selector),
      call: (effect, next) => {
        if (effect.fn === getNewPositions) {
          steps.push("getNewPositions");

          return {};
        }

        if (effect.fn === executeWidgetBlueprintBeforeOperations) {
          steps.push("beforePaste");

          return undefined;
        }

        if (effect.fn === traverseTreeAndExecuteBlueprintChildOperations) {
          return effect.args[2];
        }

        if (effect.fn === updateAndSaveAnvilLayout) {
          steps.push("saveLayout");
          savedWidgets = effect.args[0];

          return undefined;
        }

        return next();
      },
    })
    .run();
}

describe("pasteWidgetSaga module widget hooks", () => {
  beforeAll(() => {
    // The paste reads the default widget name from the widget config.
    WidgetFactory.widgetConfigMap.set("BUTTON_WIDGET", {
      widgetName: "Button",
    } as never);
    // Grouping also reads the type of the new canvas from the blueprint.
    WidgetFactory.widgetConfigMap.set("CONTAINER_WIDGET", {
      widgetName: "Container",
      blueprint: { view: [{ type: "CANVAS_WIDGET", props: {} }] },
    } as never);
    WidgetFactory.widgetConfigMap.set("CANVAS_WIDGET", {
      widgetName: "Canvas",
    } as never);
  });

  afterAll(() => {
    WidgetFactory.widgetConfigMap.delete("BUTTON_WIDGET");
    WidgetFactory.widgetConfigMap.delete("CONTAINER_WIDGET");
    WidgetFactory.widgetConfigMap.delete("CANVAS_WIDGET");
  });

  beforeEach(() => {
    steps = [];
    savedWidgets = undefined;
    (getCopiedWidgets as jest.Mock).mockResolvedValue({
      widgets: cloneDeep(copiedWidgetGroups),
      flexLayers: [],
    });
    shouldStopPasteMock.mockReset();
    handlePastedWidgetsMock.mockReset();
    shouldStopPasteMock.mockImplementation(() => {
      steps.push("shouldStopModuleWidgetPaste");

      return false;
    });
    handlePastedWidgetsMock.mockImplementation(({ widgets }) => {
      steps.push("handlePastedModuleWidgetsSaga");

      return widgets;
    });
  });

  it("calls the first hook with the copied widgets before it adds a widget", async () => {
    const { effects } = await runPaste();

    expect(
      effects.put.map((effect) => effect.payload.action.type),
    ).not.toContain(ReduxActionErrorTypes.WIDGET_OPERATION_ERROR);
    expect(shouldStopPasteMock).toHaveBeenCalledTimes(1);
    expect(shouldStopPasteMock).toHaveBeenCalledWith({
      copiedWidgetGroups,
      isGrouping: false,
    });
    expect(steps).toEqual([
      "shouldStopModuleWidgetPaste",
      "getNewPositions",
      "beforePaste",
      "handlePastedModuleWidgetsSaga",
      "saveLayout",
    ]);
  });

  it("pastes nothing and does not save when the first hook returns true", async () => {
    shouldStopPasteMock.mockImplementation(() => {
      steps.push("shouldStopModuleWidgetPaste");

      return true;
    });

    const { effects } = await runPaste();

    expect(steps).toEqual(["shouldStopModuleWidgetPaste"]);
    expect(handlePastedWidgetsMock).not.toHaveBeenCalled();
    expect(savedWidgets).toBeUndefined();
    expect(effects.put).toBeUndefined();
  });

  it("calls the second hook with the pasted widgets and saves what it returns", async () => {
    const widgetsFromHook = {
      fromHook: {},
    } as unknown as CanvasWidgetsReduxState;

    handlePastedWidgetsMock.mockImplementation(() => {
      steps.push("handlePastedModuleWidgetsSaga");

      return widgetsFromHook;
    });

    await runPaste();

    expect(handlePastedWidgetsMock).toHaveBeenCalledTimes(1);

    const { isGrouping, widgetIdMap, widgets } =
      handlePastedWidgetsMock.mock.calls[0][0];
    const pastedWidgetId = widgetIdMap[COPIED_WIDGET_ID];

    expect(isGrouping).toBe(false);
    expect(widgetIdMap).toEqual({ [COPIED_WIDGET_ID]: expect.any(String) });
    expect(pastedWidgetId).not.toBe(COPIED_WIDGET_ID);
    expect(widgets[pastedWidgetId]).toEqual(
      expect.objectContaining({
        widgetId: pastedWidgetId,
        widgetName: "Button1Copy",
        type: "BUTTON_WIDGET",
        parentId: MAIN_CONTAINER_WIDGET_ID,
      }),
    );
    expect(widgets[MAIN_CONTAINER_WIDGET_ID].children).toEqual([
      COPIED_WIDGET_ID,
      pastedWidgetId,
    ]);
    expect(steps.indexOf("handlePastedModuleWidgetsSaga")).toBeLessThan(
      steps.indexOf("saveLayout"),
    );
    expect(savedWidgets).toBe(widgetsFromHook);
  });

  it("maps a copied container with its child to pasted widgets", async () => {
    (getCopiedWidgets as jest.Mock).mockResolvedValue({
      widgets: [
        {
          widgetId: COPIED_CONTAINER_ID,
          parentId: MAIN_CONTAINER_WIDGET_ID,
          list: cloneDeep(copiedContainerList),
        },
      ],
      flexLayers: [],
    });

    await runPaste({ widgets: canvasWidgetsWithContainer });

    expect(handlePastedWidgetsMock).toHaveBeenCalledTimes(1);

    const { widgetIdMap, widgets } = handlePastedWidgetsMock.mock.calls[0][0];

    expect(widgetIdMap).toEqual({
      [COPIED_CONTAINER_ID]: expect.any(String),
      [COPIED_CONTAINER_CANVAS_ID]: expect.any(String),
      [COPIED_CHILD_ID]: expect.any(String),
    });

    const pastedContainer = widgets[widgetIdMap[COPIED_CONTAINER_ID]];
    const pastedCanvas = widgets[widgetIdMap[COPIED_CONTAINER_CANVAS_ID]];
    const pastedChild = widgets[widgetIdMap[COPIED_CHILD_ID]];

    expect(widgetIdMap[COPIED_CONTAINER_ID]).not.toBe(COPIED_CONTAINER_ID);
    expect(widgetIdMap[COPIED_CHILD_ID]).not.toBe(COPIED_CHILD_ID);
    expect(pastedContainer).toEqual(
      expect.objectContaining({
        type: "CONTAINER_WIDGET",
        parentId: MAIN_CONTAINER_WIDGET_ID,
        children: [pastedCanvas.widgetId],
      }),
    );
    expect(pastedChild).toEqual(
      expect.objectContaining({
        type: "BUTTON_WIDGET",
        widgetName: "Button2Copy",
        parentId: pastedCanvas.widgetId,
      }),
    );
  });

  it("tells both hooks when the paste groups the selected widgets", async () => {
    await runPaste({
      action: groupAction,
      selectedWidgetIds: [COPIED_WIDGET_ID],
    });

    expect(shouldStopPasteMock).toHaveBeenCalledTimes(1);

    const firstHookPayload = shouldStopPasteMock.mock.calls[0][0];

    expect(firstHookPayload.isGrouping).toBe(true);
    // The one group is the new container, its canvas, then the selected
    // widget.
    expect(firstHookPayload.copiedWidgetGroups).toHaveLength(1);
    expect(
      firstHookPayload.copiedWidgetGroups[0].list.map(
        (widget: { type: string }) => widget.type,
      ),
    ).toEqual(["CONTAINER_WIDGET", "CANVAS_WIDGET", "BUTTON_WIDGET"]);

    expect(handlePastedWidgetsMock).toHaveBeenCalledTimes(1);

    const { isGrouping, widgetIdMap, widgets } =
      handlePastedWidgetsMock.mock.calls[0][0];

    expect(isGrouping).toBe(true);
    // Grouping gives the selected widget a new id.
    expect(widgets[COPIED_WIDGET_ID]).toBeUndefined();
    expect(widgets[widgetIdMap[COPIED_WIDGET_ID]]).toEqual(
      expect.objectContaining({ widgetName: "Button1" }),
    );
    expect(savedWidgets).toBe(widgets);
  });

  it("groups nothing when the first hook returns true", async () => {
    shouldStopPasteMock.mockImplementation(() => {
      steps.push("shouldStopModuleWidgetPaste");

      return true;
    });

    const { effects } = await runPaste({
      action: groupAction,
      selectedWidgetIds: [COPIED_WIDGET_ID],
    });

    expect(shouldStopPasteMock).toHaveBeenCalledWith(
      expect.objectContaining({ isGrouping: true }),
    );
    expect(steps).toEqual(["shouldStopModuleWidgetPaste"]);
    expect(handlePastedWidgetsMock).not.toHaveBeenCalled();
    expect(savedWidgets).toBeUndefined();
    expect(effects.put).toBeUndefined();
  });

  it("saves the pasted widgets unchanged with the default hooks", async () => {
    shouldStopPasteMock.mockImplementation(
      actualHooks.shouldStopModuleWidgetPaste,
    );
    handlePastedWidgetsMock.mockImplementation(
      actualHooks.handlePastedModuleWidgetsSaga,
    );

    await runPaste();

    const { widgets } = handlePastedWidgetsMock.mock.calls[0][0];

    expect(savedWidgets).toBe(widgets);
    expect(widgets[MAIN_CONTAINER_WIDGET_ID].children).toHaveLength(2);
  });
});
