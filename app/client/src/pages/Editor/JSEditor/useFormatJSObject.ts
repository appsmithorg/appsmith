import { useCallback, useState } from "react";
import { useDispatch } from "react-redux";
import { updateJSCollectionBody } from "actions/jsPaneActions";
import { getAutoIndentShortcutKeyText } from "components/editorComponents/CodeEditor/utils/autoIndentUtils";
import {
  formatJSObjectInEditor,
  getJSObjectEditor,
} from "components/editorComponents/CodeEditor/utils/formatJSObjectInEditor";
import { createMessage, JS_EDITOR_FORMAT } from "ee/constants/messages";
import AnalyticsUtil from "ee/utils/AnalyticsUtil";

interface Params {
  jsCollectionId: string;
  // True when the user cannot edit the JS object.
  disabled?: boolean;
  // Where the user started the format. Sent with the analytics event.
  source: "menu" | "toolbar";
}

const hasSelectionInEditor = () =>
  Boolean(getJSObjectEditor()?.somethingSelected());

/**
 * Formats the open JS object from outside the code editor, for example from a
 * menu item or a toolbar button.
 *
 * - `label` reads "Format selection" when text is selected in the editor, and
 *   "Format code" otherwise. It is read when the component renders. Call
 *   `refreshLabel` to read it again, for example when the pointer enters a
 *   button.
 * - `isFormatting` is true while a format runs. The first format also loads
 *   Prettier, which can take a moment.
 */
export const useFormatJSObject = ({
  disabled = false,
  jsCollectionId,
  source,
}: Params) => {
  const dispatch = useDispatch();
  const [hasSelection, setHasSelection] = useState(hasSelectionInEditor);
  const [isFormatting, setIsFormatting] = useState(false);

  const refreshLabel = useCallback(() => {
    setHasSelection(hasSelectionInEditor());
  }, []);

  const formatCode = useCallback(async () => {
    const editor = getJSObjectEditor();

    if (disabled || !editor) return;

    const mode = editor.somethingSelected() ? "selection" : "code";

    setIsFormatting(true);

    const outcome = await formatJSObjectInEditor(editor);

    setIsFormatting(false);

    // The code editor saves a change only while it has focus. A click on a
    // menu item or a button takes the focus away, so save the change here.
    if (outcome === "formatted") {
      dispatch(updateJSCollectionBody(editor.getValue(), jsCollectionId));
    }

    AnalyticsUtil.logEvent("PRETTIFY_CODE_MANUAL_TRIGGER", {
      source,
      mode,
      outcome,
    });
  }, [disabled, dispatch, jsCollectionId, source]);

  return {
    formatCode,
    isFormatting,
    label: createMessage(
      hasSelection
        ? JS_EDITOR_FORMAT.FORMAT_SELECTION
        : JS_EDITOR_FORMAT.FORMAT_CODE,
    ),
    refreshLabel,
    shortcutText: getAutoIndentShortcutKeyText(),
  };
};
