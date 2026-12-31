import React from "react";
import "@testing-library/jest-dom";
// eslint-disable-next-line @typescript-eslint/no-restricted-imports -- The test needs a real editor. Tests are not part of the app bundle.
import CodeMirror from "codemirror";
import { toast } from "@appsmith/ads";
import "components/editorComponents/CodeEditor/modes";
import { EditorModes } from "components/editorComponents/CodeEditor/EditorConfig";
import { formatJSObjectInEditor } from "components/editorComponents/CodeEditor/utils/formatJSObjectInEditor";
import { updateJSCollectionBody } from "actions/jsPaneActions";
import AnalyticsUtil from "ee/utils/AnalyticsUtil";
import { fireEvent, render, screen, waitFor } from "test/testUtils";
import { useFormatJSObject } from "../../useFormatJSObject";
import { JSFormatCode } from "./JSFormatCode";

const mockDispatch = jest.fn();

jest.mock("@appsmith/ads", () => ({
  ...jest.requireActual("@appsmith/ads"),
  toast: { show: jest.fn() },
}));

// Runs the real function, and lets a test check that it was not called.
jest.mock(
  "components/editorComponents/CodeEditor/utils/formatJSObjectInEditor",
  () => {
    const actual = jest.requireActual(
      "components/editorComponents/CodeEditor/utils/formatJSObjectInEditor",
    );

    return {
      ...actual,
      formatJSObjectInEditor: jest.fn(actual.formatJSObjectInEditor),
    };
  },
);

jest.mock("react-redux", () => ({
  ...jest.requireActual("react-redux"),
  useDispatch: () => mockDispatch,
}));

const UNFORMATTED = `export default {
myFun1: () => {
let sum=0;
return   sum
},
myFun2: () => {
return {x:1}
}
}`;

const FORMATTED = `export default {
	myFun1: () => {
		let sum = 0;
		return sum;
	},
	myFun2: () => {
		return { x: 1 };
	},
};`;

const createJSObjectEditor = (code: string) => {
  const wrapper = document.createElement("div");

  wrapper.className = "js-editor";
  document.body.appendChild(wrapper);

  const editor = CodeMirror(wrapper, {
    mode: EditorModes.JAVASCRIPT,
    tabSize: 2,
    indentWithTabs: true,
  });

  editor.setValue(code);

  return editor;
};

describe("JSFormatCode", () => {
  let logEvent: jest.SpyInstance;

  beforeEach(() => {
    jest.clearAllMocks();
    document.body.innerHTML = "";
    logEvent = jest.spyOn(AnalyticsUtil, "logEvent").mockImplementation();
  });

  it("formats the JS object and saves the new code", async () => {
    const editor = createJSObjectEditor(UNFORMATTED);

    render(<JSFormatCode disabled={false} jsCollectionId="js-id" />);

    fireEvent.click(screen.getByRole("button", { name: "Format code" }));

    await waitFor(() => expect(editor.getValue()).toBe(FORMATTED));
    await waitFor(() =>
      expect(mockDispatch).toHaveBeenCalledWith(
        updateJSCollectionBody(FORMATTED, "js-id"),
      ),
    );
    expect(logEvent).toHaveBeenCalledWith("PRETTIFY_CODE_MANUAL_TRIGGER", {
      source: "toolbar",
      mode: "code",
      outcome: "formatted",
    });
  });

  it("does not save when the code has a syntax error", async () => {
    const code = "export default {\n  myFun1: () => { return 1 \n}";
    const editor = createJSObjectEditor(code);

    render(<JSFormatCode disabled={false} jsCollectionId="js-id" />);

    fireEvent.click(screen.getByRole("button", { name: "Format code" }));

    await waitFor(() =>
      expect(toast.show).toHaveBeenCalledWith(
        "Could not format the code. There is a syntax error near line 3.",
        { kind: "error" },
      ),
    );
    await waitFor(() =>
      expect(logEvent).toHaveBeenCalledWith("PRETTIFY_CODE_MANUAL_TRIGGER", {
        source: "toolbar",
        mode: "code",
        outcome: "failed",
      }),
    );

    expect(editor.getValue()).toBe(code);
    expect(mockDispatch).not.toHaveBeenCalled();
  });

  it("reads Format selection when text is selected in the editor", () => {
    const editor = createJSObjectEditor(UNFORMATTED);

    render(<JSFormatCode disabled={false} jsCollectionId="js-id" />);

    const button = screen.getByTestId("t--js-format-code");

    expect(button).toHaveAttribute("aria-label", "Format code");

    editor.setSelection({ line: 1, ch: 0 }, { line: 4, ch: 2 });
    fireEvent.mouseEnter(button);

    expect(button).toHaveAttribute("aria-label", "Format selection");
  });

  it("is disabled when the user cannot edit the JS object", () => {
    createJSObjectEditor(UNFORMATTED);

    render(<JSFormatCode disabled jsCollectionId="js-id" />);

    expect(screen.getByTestId("t--js-format-code")).toBeDisabled();
  });

  // The menu item and the button are disabled for such a user. The hook must
  // also refuse on its own, in case a caller forgets to disable its control.
  it("does not format when the user cannot edit, even if the control is clicked", async () => {
    const editor = createJSObjectEditor(UNFORMATTED);
    const Harness = () => {
      const { formatCode } = useFormatJSObject({
        disabled: true,
        jsCollectionId: "js-id",
        source: "menu",
      });

      return <button onClick={formatCode}>format</button>;
    };

    render(<Harness />);

    fireEvent.click(screen.getByRole("button", { name: "format" }));

    // The hook calls the format in the same tick as the click.
    expect(formatJSObjectInEditor).not.toHaveBeenCalled();
    expect(editor.getValue()).toBe(UNFORMATTED);
    expect(mockDispatch).not.toHaveBeenCalled();
    expect(logEvent).not.toHaveBeenCalled();
  });

  it("does nothing when no JS object editor is open", async () => {
    // Another code editor on the page must not be formatted or saved.
    const other = CodeMirror(document.body, {});

    other.setValue(UNFORMATTED);

    render(<JSFormatCode disabled={false} jsCollectionId="js-id" />);

    fireEvent.click(screen.getByRole("button", { name: "Format code" }));

    // The hook calls the format in the same tick as the click.
    expect(formatJSObjectInEditor).not.toHaveBeenCalled();
    expect(other.getValue()).toBe(UNFORMATTED);
    expect(mockDispatch).not.toHaveBeenCalled();
  });
});
