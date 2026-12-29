import React from "react";
import { act, fireEvent, render, screen } from "@testing-library/react";
import "@testing-library/jest-dom";
import { Provider } from "react-redux";
import { testStore } from "store";
import { ReduxActionTypes } from "ee/constants/ReduxActionConstants";
import { AnvilEditorCanvas } from "./AnvilEditorCanvas";
import type { BaseWidgetProps } from "widgets/BaseWidgetHOC/withBaseWidgetHOC";

const mockGoToWidgetAdd = jest.fn();
const mockFocusWidget = jest.fn();
const mockShowPropertyPane = jest.fn();

jest.mock("utils/hooks/useWidgetSelection", () => ({
  useWidgetSelection: () => ({
    goToWidgetAdd: mockGoToWidgetAdd,
    focusWidget: mockFocusWidget,
  }),
}));

jest.mock("utils/hooks/dragResizeHooks", () => ({
  useShowPropertyPane: () => mockShowPropertyPane,
}));

jest.mock("layoutSystems/anvil/viewer/canvas/AnvilViewerCanvas", () => {
  const ReactModule = jest.requireActual("react") as typeof React;

  return {
    AnvilViewerCanvas: ReactModule.forwardRef<
      HTMLDivElement,
      { layout: { layoutId: string }[] }
    >((props, ref) =>
      ReactModule.createElement("div", {
        ref,
        className: `layout-${props.layout[0].layoutId}`,
        "data-testid": "canvas",
      }),
    ),
  };
});

jest.mock("./hooks/useSelectWidgetListener", () => ({
  useSelectWidgetListener: jest.fn(),
}));

jest.mock("./hooks/useAnvilGlobalDnDStates", () => ({
  useAnvilGlobalDnDStates: () => ({
    dragDetails: {},
    draggedBlocks: [],
    isDragging: false,
    isNewWidget: false,
  }),
}));

jest.mock("../canvasArenas/AnvilDragPreview", () => ({
  AnvilDragPreview: () => null,
}));

jest.mock("./providers/AnvilWidgetElevationProvider", () => ({
  AnvilWidgetElevationProvider: ({
    children,
  }: React.PropsWithChildren<object>) => children,
}));

jest.mock("../../../common/AnalyticsWrapper", () => ({
  AnalyticsWrapper: ({ children }: React.PropsWithChildren<object>) => children,
}));

describe("AnvilEditorCanvas", () => {
  beforeEach(() => {
    jest.clearAllMocks();
  });

  it("should not clear selection when a canvas click occurs during widget dragging", () => {
    const store = testStore({});

    const props = {
      widgetId: "test-widget",
      layout: [{ layoutId: "test-layout" }],
    } as unknown as BaseWidgetProps;

    render(
      <Provider store={store}>
        <AnvilEditorCanvas {...props} />
      </Provider>,
    );

    const canvas = screen.getByTestId("canvas");

    // Initially, dragging is inactive. A canvas click should clear selection.
    fireEvent.click(canvas);

    expect(mockGoToWidgetAdd).toHaveBeenCalledTimes(1);
    expect(mockFocusWidget).toHaveBeenCalledWith("test-widget");
    expect(mockShowPropertyPane).toHaveBeenCalledTimes(1);

    jest.clearAllMocks();

    // Activate dragging after the component has already mounted.
    act(() => {
      store.dispatch({
        type: ReduxActionTypes.SET_WIDGET_DRAGGING,
        payload: {
          isDragging: true,
          dragGroupActualParent: "",
          draggingGroupCenter: {},
          startPoints: {},
        },
      });
    });

    fireEvent.click(canvas);

    // Selection must not be cleared during dragging.
    expect(mockGoToWidgetAdd).not.toHaveBeenCalled();
    expect(mockFocusWidget).not.toHaveBeenCalled();
    expect(mockShowPropertyPane).not.toHaveBeenCalled();

    // Deactivate dragging.
    act(() => {
      store.dispatch({
        type: ReduxActionTypes.SET_WIDGET_DRAGGING,
        payload: {
          isDragging: false,
          dragGroupActualParent: "",
          draggingGroupCenter: {},
          startPoints: {},
        },
      });
    });

    fireEvent.click(canvas);

    // Normal canvas-click behaviour should work again.
    expect(mockGoToWidgetAdd).toHaveBeenCalledTimes(1);
    expect(mockFocusWidget).toHaveBeenCalledWith("test-widget");
    expect(mockShowPropertyPane).toHaveBeenCalledTimes(1);
  });
});
