import CodeMirror from "codemirror";
import "components/editorComponents/CodeEditor/modes";
import log from "loglevel";
import { toast } from "@appsmith/ads";
import { EditorModes } from "../EditorConfig";
import { autoIndentCode } from "./autoIndentUtils";
import { LOCAL_STORAGE_KEYS } from "utils/localStorage";
import {
  formatJSObjectInEditor,
  getJSObjectEditor,
  isFormatOnSaveEnabled,
  runFormatShortcut,
  runSaveShortcut,
  setFormatOnSaveEnabled,
} from "./formatJSObjectInEditor";

jest.mock("@appsmith/ads", () => ({
  ...jest.requireActual("@appsmith/ads"),
  toast: { show: jest.fn() },
}));

// The JS object editor indents with tabs. The fixtures below are written with
// 2 spaces per level so they are easy to read. This turns them into tabs.
const tabs = (code: string) =>
  code.replace(/^( {2})+/gm, (indent) => "\t".repeat(indent.length / 2));

const UNFORMATTED = `export default {
myFun1: () => {
let sum=0;
return   sum
},
myFun2: () => {
return {x:1}
}
}`;

const FORMATTED = tabs(`export default {
  myFun1: () => {
    let sum = 0;
    return sum;
  },
  myFun2: () => {
    return { x: 1 };
  },
};`);

const INDENTED = tabs(`export default {
  myFun1: () => {
    let sum=0;
    return   sum
  },
  myFun2: () => {
    return {x:1}
  }
}`);

const CODE_WITH_SYNTAX_ERROR = "export default {\nmyFun1: () => { return 1 \n}";

// Uses the same indent options as the JS object editor. See `CodeEditor`.
const createEditor = (code: string, options = {}) => {
  const editor = CodeMirror(document.body, {
    mode: EditorModes.JAVASCRIPT,
    tabSize: 2,
    indentWithTabs: true,
    ...options,
  });

  editor.setValue(code);
  editor.clearHistory();

  return editor;
};

describe("formatJSObjectInEditor", () => {
  beforeEach(() => {
    jest.clearAllMocks();
    document.body.innerHTML = "";
  });

  it("formats all the code when nothing is selected", async () => {
    const editor = createEditor(UNFORMATTED);

    await expect(formatJSObjectInEditor(editor)).resolves.toBe("formatted");

    expect(editor.getValue()).toBe(FORMATTED);
    expect(toast.show).not.toHaveBeenCalled();
  });

  it("reverts the format with one undo", async () => {
    const editor = createEditor(UNFORMATTED);

    await formatJSObjectInEditor(editor);
    expect(editor.getValue()).not.toBe(UNFORMATTED);
    expect(editor.historySize().undo).toBe(1);

    editor.undo();

    expect(editor.getValue()).toBe(UNFORMATTED);
  });

  it("keeps the cursor on the same piece of code", async () => {
    const editor = createEditor(UNFORMATTED);
    const doc = editor.getDoc();

    doc.setCursor(doc.posFromIndex(UNFORMATTED.indexOf("return {x:1}")));

    await formatJSObjectInEditor(editor);

    expect(doc.indexFromPos(doc.getCursor())).toBe(
      FORMATTED.indexOf("return { x: 1 }"),
    );
  });

  it("formats all the code with text selected when asked for the whole document", async () => {
    const editor = createEditor(UNFORMATTED);
    const doc = editor.getDoc();

    doc.setSelection(
      doc.posFromIndex(UNFORMATTED.indexOf("myFun2")),
      doc.posFromIndex(UNFORMATTED.lastIndexOf("}") - 1),
    );

    await expect(
      formatJSObjectInEditor(editor, { wholeDocument: true }),
    ).resolves.toBe("formatted");

    expect(editor.getValue()).toBe(FORMATTED);
  });

  it("formats only the selected function", async () => {
    const editor = createEditor(UNFORMATTED);
    const doc = editor.getDoc();

    doc.setSelection(
      doc.posFromIndex(UNFORMATTED.indexOf("myFun2")),
      doc.posFromIndex(UNFORMATTED.lastIndexOf("}") - 1),
    );

    await expect(formatJSObjectInEditor(editor)).resolves.toBe("formatted");

    expect(editor.getValue()).toBe(`export default {
myFun1: () => {
let sum=0;
return   sum
},
	myFun2: () => {
		return { x: 1 };
	}
}`);
  });

  it("reports formatted code as unchanged", async () => {
    const editor = createEditor(FORMATTED);

    await expect(formatJSObjectInEditor(editor)).resolves.toBe("unchanged");

    expect(editor.getValue()).toBe(FORMATTED);
    expect(editor.historySize().undo).toBe(0);
  });

  it("keeps the code and shows the line on a syntax error", async () => {
    const editor = createEditor(CODE_WITH_SYNTAX_ERROR);
    const logError = jest.spyOn(log, "error").mockImplementation(() => {});

    await expect(formatJSObjectInEditor(editor)).resolves.toBe("failed");

    expect(editor.getValue()).toBe(CODE_WITH_SYNTAX_ERROR);
    expect(toast.show).toHaveBeenCalledWith(
      "Could not format the code. There is a syntax error near line 3.",
      { kind: "error" },
    );
    // A syntax error is expected while the user edits. It is not logged as
    // an error.
    expect(logError).not.toHaveBeenCalled();
  });

  it("shows no toast on a syntax error when the caller asks for none", async () => {
    const editor = createEditor(CODE_WITH_SYNTAX_ERROR);

    await expect(
      formatJSObjectInEditor(editor, { showError: false }),
    ).resolves.toBe("failed");

    expect(toast.show).not.toHaveBeenCalled();
  });

  it("does not format a read-only editor", async () => {
    const editor = createEditor(UNFORMATTED, { readOnly: true });

    await expect(formatJSObjectInEditor(editor)).resolves.toBe("skipped");

    expect(editor.getValue()).toBe(UNFORMATTED);
  });

  it("does not overwrite code that changed while formatting", async () => {
    const editor = createEditor(UNFORMATTED);
    const pending = formatJSObjectInEditor(editor);
    const edited = UNFORMATTED + "\n// typed while formatting";

    editor.setValue(edited);

    await expect(pending).resolves.toBe("skipped");
    expect(editor.getValue()).toBe(edited);
  });
});

describe("editor shortcuts", () => {
  beforeEach(() => {
    jest.clearAllMocks();
    document.body.innerHTML = "";
    localStorage.removeItem(LOCAL_STORAGE_KEYS.JS_EDITOR_FORMAT_ON_SAVE);
  });

  describe("format shortcut", () => {
    it("formats a JS object with Prettier", async () => {
      const editor = createEditor(UNFORMATTED);

      await expect(runFormatShortcut(editor, true)).resolves.toBe("formatted");

      expect(editor.getValue()).toBe(FORMATTED);
    });

    it("only indents in other editors", async () => {
      const editor = createEditor(UNFORMATTED);

      await expect(runFormatShortcut(editor, false)).resolves.toBe("indented");

      expect(editor.getValue()).toBe(INDENTED);
    });
  });

  describe("save shortcut", () => {
    it("only indents a JS object when Format on save is off", async () => {
      const editor = createEditor(UNFORMATTED);

      await expect(runSaveShortcut(editor, true)).resolves.toBe("indented");

      expect(editor.getValue()).toBe(INDENTED);
    });

    it("formats a JS object when Format on save is on", async () => {
      setFormatOnSaveEnabled(true);

      const editor = createEditor(UNFORMATTED);

      await expect(runSaveShortcut(editor, true)).resolves.toBe("formatted");

      expect(editor.getValue()).toBe(FORMATTED);
    });

    // "Format on save" formats the whole JS object. A selection only limits
    // the explicit "Format selection" action.
    it("formats all the code when text is selected and Format on save is on", async () => {
      setFormatOnSaveEnabled(true);

      const editor = createEditor(UNFORMATTED);
      const doc = editor.getDoc();

      doc.setSelection(
        doc.posFromIndex(UNFORMATTED.indexOf("myFun2")),
        doc.posFromIndex(UNFORMATTED.lastIndexOf("}") - 1),
      );

      await expect(runSaveShortcut(editor, true)).resolves.toBe("formatted");

      expect(editor.getValue()).toBe(FORMATTED);
    });

    it("only indents in other editors, even with Format on save on", async () => {
      setFormatOnSaveEnabled(true);

      const editor = createEditor(UNFORMATTED);

      await expect(runSaveShortcut(editor, false)).resolves.toBe("indented");

      expect(editor.getValue()).toBe(INDENTED);
    });

    it("indents and shows no error when Format on save meets a syntax error", async () => {
      setFormatOnSaveEnabled(true);

      // The result must match what the save shortcut does with the setting
      // off.
      const indentOnlyEditor = createEditor(CODE_WITH_SYNTAX_ERROR);

      setFormatOnSaveEnabled(false);
      await runSaveShortcut(indentOnlyEditor, true);
      setFormatOnSaveEnabled(true);

      const editor = createEditor(CODE_WITH_SYNTAX_ERROR);

      await expect(runSaveShortcut(editor, true)).resolves.toBe("indented");

      expect(editor.getValue()).toBe(indentOnlyEditor.getValue());
      expect(editor.getValue()).not.toBe(CODE_WITH_SYNTAX_ERROR);
      expect(toast.show).not.toHaveBeenCalled();
    });

    // Otherwise "Format code" and the save shortcut would rewrite the indent
    // of each other, and a git-connected app would show a diff each time.
    it("leaves formatted code as it is when Format on save is off", async () => {
      const editor = createEditor(UNFORMATTED);

      await runFormatShortcut(editor, true);
      expect(editor.getValue()).toBe(FORMATTED);

      await expect(runSaveShortcut(editor, true)).resolves.toBe("unchanged");

      expect(editor.getValue()).toBe(FORMATTED);
      expect(editor.historySize().undo).toBe(1);
    });

    // The indent pass of the editor indents a wrapped line in another way
    // than Prettier. It must not run on code that is already formatted.
    it.each([
      [
        "a wrapped declaration",
        "const someVeryLongVariableName = await SomeQueryWithALongName.run({ id: 1 }) || anotherFallbackValueHere;",
      ],
      [
        "a call chain in a declaration",
        'const x = await Api1.run().then((res) => res.data).catch((error) => showAlert(error.message, "error")).finally(() => 1);',
      ],
      [
        "a wrapped ternary",
        'let value = a ? someFunctionWithLongName(a, "first argument", "second argument") : anotherFunctionName(a, "x");',
      ],
    ])("keeps the format of %s on save", async (_, statement) => {
      const editor = createEditor(
        `export default {\nmyFun1: async (a) => {\n${statement}\n}\n}`,
      );

      await runFormatShortcut(editor, true);

      const formatted = editor.getValue();

      // The plain indent pass would change this code. That is why the save
      // shortcut must skip it.
      const indentOnlyEditor = createEditor(formatted);

      autoIndentCode(indentOnlyEditor);
      expect(indentOnlyEditor.getValue()).not.toBe(formatted);

      await expect(runSaveShortcut(editor, true)).resolves.toBe("unchanged");

      expect(editor.getValue()).toBe(formatted);
    });

    it("still indents code that is not formatted", async () => {
      // One statement is not in Prettier's format, and one line has lost
      // its indent.
      const code = FORMATTED.replace("\t\tlet sum = 0;", "let sum=0");
      const editor = createEditor(code);

      await expect(runSaveShortcut(editor, true)).resolves.toBe("indented");

      expect(editor.getValue()).toBe(
        FORMATTED.replace("let sum = 0;", "let sum=0"),
      );
    });
  });
});

describe("getJSObjectEditor", () => {
  beforeEach(() => {
    document.body.innerHTML = "";
  });

  it("returns the editor inside the JS object editor", () => {
    const other = document.createElement("div");
    const wrapper = document.createElement("div");

    wrapper.className = "js-editor";
    document.body.append(other, wrapper);

    CodeMirror(other, {});

    const jsEditor = CodeMirror(wrapper, {});

    expect(getJSObjectEditor()).toBe(jsEditor);
  });

  it("does not return another code editor on the page", () => {
    CodeMirror(document.body, {});

    expect(getJSObjectEditor()).toBeUndefined();
  });

  it("returns undefined when no editor is open", () => {
    expect(getJSObjectEditor()).toBeUndefined();
  });
});

describe("format on save preference", () => {
  beforeEach(() => {
    localStorage.removeItem(LOCAL_STORAGE_KEYS.JS_EDITOR_FORMAT_ON_SAVE);
  });

  it("is off by default", () => {
    expect(isFormatOnSaveEnabled()).toBe(false);
  });

  it("stays as the user set it", () => {
    setFormatOnSaveEnabled(true);
    expect(isFormatOnSaveEnabled()).toBe(true);
    expect(
      localStorage.getItem(LOCAL_STORAGE_KEYS.JS_EDITOR_FORMAT_ON_SAVE),
    ).toBe("true");

    setFormatOnSaveEnabled(false);
    expect(isFormatOnSaveEnabled()).toBe(false);
  });
});
