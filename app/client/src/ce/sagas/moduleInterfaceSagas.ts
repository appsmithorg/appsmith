/**
 * ModuleInterfaceSagas
 *
 * Purpose:
 * This saga file serves as a bridge between the Community Edition (CE) and Enterprise Edition (EE)
 * module-related functionalities. It provides a clean interface layer that handles all interactions
 * between core widget operations and module-specific features available in the enterprise version.
 */
import type { WidgetAddChild } from "actions/pageActions";
import type { ReduxAction } from "actions/ReduxActionTypes";
import type { CanvasWidgetsReduxState } from "ee/reducers/entityReducers/canvasWidgetsReducer";
import type { Saga } from "redux-saga";
import type { CopiedWidgetGroup } from "sagas/WidgetOperationUtils";

export interface HandleModuleWidgetCreationSagaPayload {
  addChildPayload: WidgetAddChild;
  widgets: CanvasWidgetsReduxState;
}

export function* handleModuleWidgetCreationSaga(
  props: HandleModuleWidgetCreationSagaPayload,
) {
  return props.widgets;
}

export function* waitForPackageInitialization(
  // eslint-disable-next-line @typescript-eslint/no-unused-vars
  saga: Saga,
  // eslint-disable-next-line @typescript-eslint/no-unused-vars
  action: ReduxAction<unknown>,
) {}

export function* handleUIModuleWidgetReplay(
  // eslint-disable-next-line @typescript-eslint/no-unused-vars
  toasts: unknown,
  // eslint-disable-next-line @typescript-eslint/no-unused-vars
  widgets: CanvasWidgetsReduxState,
) {}

export interface ShouldStopModuleWidgetPastePayload {
  // Every group of copied widgets. Each group lists its widgets in `list`.
  copiedWidgetGroups: CopiedWidgetGroup[];
  // True when the paste groups the selected widgets into a new container.
  isGrouping: boolean;
}

/**
 * Runs before a paste adds any widget to the canvas.
 *
 * Returns true when the paste must stop. The caller then pastes nothing and
 * does not save the layout. A hook that returns true must tell the user why.
 *
 * This version never stops the paste.
 */
export function* shouldStopModuleWidgetPaste(
  // eslint-disable-next-line @typescript-eslint/no-unused-vars
  props: ShouldStopModuleWidgetPastePayload,
) {
  return false;
}

export interface HandlePastedModuleWidgetsSagaPayload {
  // The canvas widgets after the paste. They are not saved yet.
  widgets: CanvasWidgetsReduxState;
  // The id of each copied widget, mapped to the id of its pasted widget.
  // This includes the children of a copied widget.
  widgetIdMap: Record<string, string>;
  // True when the paste groups the selected widgets into a new container.
  isGrouping: boolean;
}

/**
 * Runs after a paste has built the pasted widgets and before it saves the
 * layout.
 *
 * Returns the widgets to save. The caller saves the returned widgets. They
 * must keep the ids of the pasted widgets, because the caller selects the
 * pasted widgets by id after the save.
 *
 * This version returns the widgets unchanged.
 */
export function* handlePastedModuleWidgetsSaga(
  props: HandlePastedModuleWidgetsSagaPayload,
) {
  return props.widgets;
}
