import React from "react";
import { Provider } from "react-redux";
import { ThemeProvider } from "styled-components";
import "@testing-library/jest-dom";
import { act, render } from "@testing-library/react";
import CodeMirror from "codemirror";

import { lightTheme } from "selectors/themeSelectors";
import store from "store";
import { ReduxActionTypes } from "ee/constants/ReduxActionConstants";
import CodeEditor from "./index";
import {
  EditorSize,
  EditorTheme,
  TabBehaviour,
  EditorModes,
} from "./EditorConfig";
import { SAVE_TRIGGER_DELAY_MS } from "./debounceConstants";
import { getAutoIndentShortcutKey } from "./utils/autoIndentUtils";
import { getSaveAndAutoIndentKey } from "./utils/saveAndAutoIndent";
import {
  runFormatShortcut,
  runSaveShortcut,
} from "./utils/formatJSObjectInEditor";

jest.mock("./utils/formatJSObjectInEditor", () => ({
  ...jest.requireActual("./utils/formatJSObjectInEditor"),
  runFormatShortcut: jest.fn(async () => "indented"),
  runSaveShortcut: jest.fn(async () => "indented"),
}));

type KeyHandler = (editor: CodeMirror.Editor) => void;

const renderEditor = (isJSObject: boolean) => {
  const onChange = jest.fn();
  const { container, unmount } = render(
    <Provider store={store}>
      <ThemeProvider theme={lightTheme}>
        <CodeEditor
          additionalDynamicData={{}}
          hideEvaluatedValue
          input={{ value: "", onChange }}
          isJSObject={isJSObject}
          mode={EditorModes.JAVASCRIPT}
          size={EditorSize.EXTENDED}
          tabBehaviour={TabBehaviour.INDENT}
          theme={EditorTheme.LIGHT}
        />
      </ThemeProvider>
    </Provider>,
  );
  const element = container.querySelector(".CodeMirror") as unknown as {
    CodeMirror: CodeMirror.Editor;
  };
  const editor = element.CodeMirror;

  return {
    editor,
    keys: editor.getOption("extraKeys") as Record<string, KeyHandler>,
    onChange,
    unmount,
  };
};

// These tests press the keys that `CodeEditor` binds. They check that the
// editor tells the shortcut whether it holds a JS object. Only a JS object is
// formatted with Prettier.
describe("<CodeEditor /> - format and save shortcuts", () => {
  // To avoid warning "Error: Not implemented: window.focus"
  window.focus = jest.fn();

  beforeEach(() => {
    jest.restoreAllMocks();
    jest.clearAllMocks();
  });

  it.each([[true], [false]])(
    "runs the format shortcut with isJSObject %s",
    (isJSObject) => {
      const { editor, keys } = renderEditor(isJSObject);

      keys[getAutoIndentShortcutKey()](editor);

      expect(runFormatShortcut).toHaveBeenCalledTimes(1);
      expect(runFormatShortcut).toHaveBeenCalledWith(editor, isJSObject);
      expect(runSaveShortcut).not.toHaveBeenCalled();
    },
  );

  // Both shortcuts finish after an await. The editor saves a change only
  // while it has focus. So a change that lands after the editor lost focus
  // must be saved by the shortcut, or a later render restores the old code.
  describe("when the editor lost focus before the shortcut finished", () => {
    const shortcuts: [string, () => string, jest.Mock][] = [
      ["format", getAutoIndentShortcutKey, runFormatShortcut as jest.Mock],
      ["save", getSaveAndAutoIndentKey, runSaveShortcut as jest.Mock],
    ];

    it.each(shortcuts)(
      "saves the change of the %s shortcut",
      async (_name, getKey, shortcut) => {
        const dispatch = jest.spyOn(store, "dispatch");
        const { editor, keys, onChange } = renderEditor(true);

        shortcut.mockImplementationOnce(async (target: CodeMirror.Editor) => {
          target.setValue("changed by the shortcut");

          return "formatted";
        });

        keys[getKey()](editor);
        await shortcut.mock.results[0].value;
        await Promise.resolve();

        expect(onChange).toHaveBeenCalledTimes(1);
        expect(onChange).toHaveBeenCalledWith("changed by the shortcut");
        // Other shortcuts wait for this action before they run.
        expect(dispatch).toHaveBeenCalledWith({
          type: ReduxActionTypes.ENTITY_UPDATE_STARTED,
        });
      },
    );

    // An editor with focus saves each change itself. The shortcut must not
    // save the same change a second time.
    it.each(shortcuts)(
      "saves the change of the %s shortcut only once when the editor has focus",
      async (_name, getKey, shortcut) => {
        const { editor, keys, onChange } = renderEditor(true);

        act(() => CodeMirror.signal(editor, "focus", editor));

        shortcut.mockImplementationOnce(async (target: CodeMirror.Editor) => {
          target.setValue("changed by the shortcut");

          return "formatted";
        });

        keys[getKey()](editor);
        await shortcut.mock.results[0].value;
        await Promise.resolve();

        expect(onChange).not.toHaveBeenCalled();

        // The editor saves a change after a short delay.
        await new Promise((resolve) =>
          setTimeout(resolve, SAVE_TRIGGER_DELAY_MS * 2),
        );

        expect(onChange).toHaveBeenCalledTimes(1);
        expect(onChange).toHaveBeenCalledWith("changed by the shortcut");
      },
    );

    it.each(shortcuts)(
      "saves nothing when the editor unmounted before the %s shortcut finished",
      async (_name, getKey, shortcut) => {
        const { editor, keys, onChange, unmount } = renderEditor(true);

        shortcut.mockImplementationOnce(async (target: CodeMirror.Editor) => {
          unmount();
          target.setValue("changed by the shortcut");

          return "formatted";
        });

        keys[getKey()](editor);
        await shortcut.mock.results[0].value;
        await Promise.resolve();

        expect(onChange).not.toHaveBeenCalled();
      },
    );

    it.each(shortcuts)(
      "saves nothing when the %s shortcut changed nothing",
      async (_name, getKey, shortcut) => {
        const { editor, keys, onChange } = renderEditor(true);

        shortcut.mockImplementationOnce(async () => "unchanged");

        keys[getKey()](editor);
        await shortcut.mock.results[0].value;
        await Promise.resolve();

        expect(onChange).not.toHaveBeenCalled();
      },
    );
  });

  it.each([[true], [false]])(
    "runs the save shortcut with isJSObject %s",
    (isJSObject) => {
      const { editor, keys } = renderEditor(isJSObject);

      keys[getSaveAndAutoIndentKey()](editor);

      expect(runSaveShortcut).toHaveBeenCalledTimes(1);
      expect(runSaveShortcut).toHaveBeenCalledWith(editor, isJSObject);
      expect(runFormatShortcut).not.toHaveBeenCalled();
    },
  );
});
