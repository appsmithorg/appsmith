import type { DefaultRootState } from "react-redux";

/**
 * Returns the positioning type saved on the current application.
 * Returns undefined when there is no current application, or when the
 * application has no saved positioning type.
 *
 * An edition can override this selector through the `ee/` entry point.
 */
export const getPersistedPositioningType = (state: DefaultRootState) =>
  state.ui.applications?.currentApplication?.applicationDetail?.appPositioning
    ?.type;
