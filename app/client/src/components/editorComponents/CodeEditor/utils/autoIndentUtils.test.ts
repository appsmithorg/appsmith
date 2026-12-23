import CodeMirror from "codemirror";
import "components/editorComponents/CodeEditor/modes";
import { EditorModes } from "../EditorConfig";
import { autoIndentCode } from "./autoIndentUtils";

describe("autoIndentCode", () => {
  // The Cypress helper `PressSaveShortcut` relies on this. The indent pass
  // must not move code to other lines.
  it("indents with tabs and keeps each piece of code on its line", () => {
    // Uses the same indent options as the JS object editor. See `CodeEditor`.
    const editor = CodeMirror(document.body, {
      mode: EditorModes.JAVASCRIPT,
      tabSize: 2,
      indentWithTabs: true,
    });

    editor.setValue(`export default {
myFun1: () => {
let sum=0;
return   sum
},
myFun2: () => {
return {x:1}
}
}`);

    autoIndentCode(editor);

    expect(editor.getValue()).toBe(`export default {
	myFun1: () => {
		let sum=0;
		return   sum
	},
	myFun2: () => {
		return {x:1}
	}
}`);
  });
});
