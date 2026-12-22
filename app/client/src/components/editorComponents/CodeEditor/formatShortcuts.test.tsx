import React from "react";
import { Provider } from "react-redux";
import { ThemeProvider } from "styled-components";
import "@testing-library/jest-dom";
import { render } from "@testing-library/react";
import type CodeMirror from "codemirror";

import { lightTheme } from "selectors/themeSelectors";
import store from "store";
import CodeEditor from "./index";
import {
  EditorSize,
  EditorTheme,
  TabBehaviour,
  EditorModes,
} from "./EditorConfig";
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
  const { container } = render(
    <Provider store={store}>
      <ThemeProvider theme={lightTheme}>
        <CodeEditor
          additionalDynamicData={{}}
          hideEvaluatedValue
          input={{ value: "", onChange: jest.fn() }}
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
  };
};

// These tests press the keys that `CodeEditor` binds. They check that the
// editor tells the shortcut whether it holds a JS object. Only a JS object is
// formatted with Prettier.
describe("<CodeEditor /> - format and save shortcuts", () => {
  // To avoid warning "Error: Not implemented: window.focus"
  window.focus = jest.fn();

  beforeEach(() => {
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
