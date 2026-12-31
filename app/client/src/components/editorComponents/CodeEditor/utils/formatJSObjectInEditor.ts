import type CodeMirror from "codemirror";
import log from "loglevel";
import { toast } from "@appsmith/ads";
import { createMessage, JS_EDITOR_FORMAT } from "ee/constants/messages";
import localStorage, { LOCAL_STORAGE_KEYS } from "utils/localStorage";
import { autoIndentCode } from "./autoIndentUtils";
import { saveAndAutoIndentCode } from "./saveAndAutoIndent";

/**
 * - `formatted`: the code in the editor changed.
 * - `unchanged`: the code was already formatted.
 * - `skipped`: the editor is read-only, or the code changed while formatting.
 * - `failed`: the code could not be formatted.
 */
export type FormatOutcome = "formatted" | "unchanged" | "skipped" | "failed";

/**
 * What a keyboard shortcut did. `indented` means the shortcut only indented
 * the code and did not run Prettier.
 */
export type ShortcutOutcome = FormatOutcome | "indented";

interface FormatOptions {
  // Show a toast when the code cannot be formatted. Defaults to true.
  showError?: boolean;
  // Format all the code, also when text is selected. Defaults to false.
  wholeDocument?: boolean;
}

const FORMAT_CHANGE_ORIGIN = "format";

/**
 * "Format on save" is a per-user choice, kept in this browser only.
 * It is off unless the user turned it on.
 */
export const isFormatOnSaveEnabled = () =>
  localStorage.getItem(LOCAL_STORAGE_KEYS.JS_EDITOR_FORMAT_ON_SAVE) === "true";

export const setFormatOnSaveEnabled = (enabled: boolean) => {
  localStorage.setItem(
    LOCAL_STORAGE_KEYS.JS_EDITOR_FORMAT_ON_SAVE,
    String(enabled),
  );
};

/**
 * Returns the code editor of the JS object that is open, if any.
 *
 * `JSEditorForm` renders the JS object editor and sets the `js-editor`
 * class. Do not fall back to another code editor on the page.
 * The caller saves the text of the editor as the body of the JS object.
 */
export const getJSObjectEditor = (): CodeMirror.Editor | undefined => {
  const editorElement = document.querySelector(".js-editor .CodeMirror");

  if (
    editorElement &&
    "CodeMirror" in editorElement &&
    editorElement.CodeMirror
  ) {
    return editorElement.CodeMirror as CodeMirror.Editor;
  }
};

/**
 * Returns true when the code in the editor is already in Prettier's format.
 * Returns false when it is not, when it has a syntax error, or when Prettier
 * could not load.
 */
const isFormattedInEditor = async (editor: CodeMirror.Editor) => {
  const code = editor.getValue();

  try {
    const { isJSObjectCodeFormatted } = await import(
      /* webpackChunkName: "js-object-formatter" */ "./formatJSObject"
    );

    // Also check that the user did not edit the code in the meantime.
    return (await isJSObjectCodeFormatted(code)) && editor.getValue() === code;
  } catch (error) {
    log.error("Could not check the format of the JS object", error);

    return false;
  }
};

/**
 * Runs when the user presses the format shortcut in a code editor.
 *
 * - In a JS object, formats the code with Prettier.
 * - In any other editor, such as a query or a binding, only indents.
 *   Prettier cannot parse that code.
 */
export const runFormatShortcut = async (
  editor: CodeMirror.Editor,
  isJSObject: boolean,
): Promise<ShortcutOutcome> => {
  if (isJSObject) return formatJSObjectInEditor(editor);

  autoIndentCode(editor);

  return "indented";
};

/**
 * Runs when the user presses the save shortcut in a code editor.
 *
 * - In a JS object with "Format on save" on, formats the code with Prettier.
 *   When the code cannot be formatted, for example in the middle of an edit,
 *   it indents the code as before and shows no error.
 * - In a JS object with "Format on save" off, only indents, as before.
 *   It leaves code alone that "Format code" already formatted. The indent
 *   pass and Prettier indent wrapped lines in different ways. Without this
 *   check, each save would undo part of the format.
 * - In any other editor, only indents, as before.
 */
export const runSaveShortcut = async (
  editor: CodeMirror.Editor,
  isJSObject: boolean,
): Promise<ShortcutOutcome> => {
  if (isJSObject && isFormatOnSaveEnabled()) {
    // "Format on save" formats all the code. A selection only limits the
    // explicit "Format selection" action.
    const outcome = await formatJSObjectInEditor(editor, {
      showError: false,
      wholeDocument: true,
    });

    if (outcome !== "failed") return outcome;
  } else if (isJSObject && (await isFormattedInEditor(editor))) {
    return "unchanged";
  }

  saveAndAutoIndentCode(editor);

  return "indented";
};

const getSyntaxErrorLine = (error: unknown) => {
  const line = (error as { loc?: { start?: { line?: number } } })?.loc?.start
    ?.line;

  return typeof line === "number" ? line : undefined;
};

/**
 * Formats the JS object code in the editor with Prettier.
 *
 * - With text selected, formats only the selection, unless `wholeDocument`
 *   is true.
 * - When the code cannot be formatted, leaves it as it is, shows a toast
 *   (unless `showError` is false) and returns `failed`. It does not throw
 *   for that case.
 * - One undo reverts the format.
 */
export const formatJSObjectInEditor = async (
  editor: CodeMirror.Editor,
  { showError = true, wholeDocument = false }: FormatOptions = {},
): Promise<FormatOutcome> => {
  if (editor.getOption("readOnly")) return "skipped";

  const doc = editor.getDoc();
  const code = editor.getValue();
  const selection =
    !wholeDocument && editor.somethingSelected()
      ? {
          start: doc.indexFromPos(doc.getCursor("from")),
          end: doc.indexFromPos(doc.getCursor("to")),
        }
      : undefined;
  let formattedCode: string;
  let cursorOffset: number;

  try {
    const { formatJSObjectCode } = await import(
      /* webpackChunkName: "js-object-formatter" */ "./formatJSObject"
    );
    const result = await formatJSObjectCode({
      code,
      cursorOffset: doc.indexFromPos(doc.getCursor()),
      selection,
    });

    formattedCode = result.code;
    cursorOffset = result.cursorOffset;
  } catch (error) {
    const line = getSyntaxErrorLine(error);

    if (line === undefined) {
      // Not a syntax error. For example, the Prettier chunk did not load.
      log.error("Could not format the JS object", error);
    } else {
      log.debug("Could not format the JS object", error);
    }

    if (showError) {
      toast.show(
        line === undefined
          ? createMessage(JS_EDITOR_FORMAT.FAILED)
          : createMessage(JS_EDITOR_FORMAT.SYNTAX_ERROR, line),
        { kind: "error" },
      );
    }

    return "failed";
  }

  // The user edited the code while Prettier loaded or ran.
  // Do not overwrite the newer code.
  if (editor.getValue() !== code) return "skipped";

  if (formattedCode === code) return "unchanged";

  // Replace only the part that changed. This keeps folded blocks and gutter
  // markers in the rest of the code.
  const maxCommon = Math.min(code.length, formattedCode.length);
  let prefix = 0;

  while (prefix < maxCommon && code[prefix] === formattedCode[prefix]) {
    prefix++;
  }

  let suffix = 0;

  while (
    suffix < maxCommon - prefix &&
    code[code.length - 1 - suffix] ===
      formattedCode[formattedCode.length - 1 - suffix]
  ) {
    suffix++;
  }

  const scroll = editor.getScrollInfo();

  editor.operation(() => {
    doc.replaceRange(
      formattedCode.slice(prefix, formattedCode.length - suffix),
      doc.posFromIndex(prefix),
      doc.posFromIndex(code.length - suffix),
      FORMAT_CHANGE_ORIGIN,
    );
    doc.setCursor(doc.posFromIndex(cursorOffset));
    editor.scrollTo(scroll.left, scroll.top);
  });

  return "formatted";
};
