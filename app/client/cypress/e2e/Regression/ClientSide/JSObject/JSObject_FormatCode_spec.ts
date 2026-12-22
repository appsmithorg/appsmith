import { agHelper, jsEditor } from "../../../../support/Objects/ObjectsCore";

const UNFORMATTED_CODE = `export default {
myFun1: () => {
let sum=0;
return   sum
},
myFun2: () => {
return {x:1}
}
}`;

// The JS object editor indents with tabs. These two are written with 2
// spaces per level so they are easy to read. `tabs` turns them into tabs.
const tabs = (code: string) =>
  code.replace(/^( {2})+/gm, (indent) => "\t".repeat(indent.length / 2));

const FORMATTED_CODE = tabs(`export default {
  myFun1: () => {
    let sum = 0;
    return sum;
  },
  myFun2: () => {
    return { x: 1 };
  },
};`);

const INDENTED_CODE = tabs(`export default {
  myFun1: () => {
    let sum=0;
    return   sum
  },
  myFun2: () => {
    return {x:1}
  }
}`);

const CODE_WITH_SYNTAX_ERROR = `export default {
myFun1: () => {
return 1
}`;

const FORMAT_FAILED_MESSAGE =
  "Could not format the code. There is a syntax error near line 4.";

const createJSObject = (code: string) =>
  jsEditor.CreateJSObject(code, {
    paste: true,
    completeReplace: true,
    toRun: false,
    shouldCreateNewJSObj: true,
    prettify: false,
  });

describe("JS object: format code", { tags: ["@tag.JS"] }, () => {
  beforeEach(() => {
    jsEditor.ResetFormatOnSave();
  });

  after(() => {
    jsEditor.ResetFormatOnSave();
  });

  it("1. Formats all the code from the toolbar button", () => {
    createJSObject(UNFORMATTED_CODE);
    jsEditor.AssertJSObjectCode(UNFORMATTED_CODE);

    jsEditor.FormatCodeFromToolbar();

    jsEditor.AssertJSObjectCode(FORMATTED_CODE);
    agHelper.AssertAutoSave();
  });

  it("2. Formats all the code from the menu", () => {
    createJSObject(UNFORMATTED_CODE);
    jsEditor.AssertJSObjectCode(UNFORMATTED_CODE);

    agHelper.ActionContextMenuWithInPane({ action: "Format code" });

    jsEditor.AssertJSObjectCode(FORMATTED_CODE);
    agHelper.AssertAutoSave();
  });

  it("3. Keeps the code and shows the line when the code has a syntax error", () => {
    createJSObject(CODE_WITH_SYNTAX_ERROR);

    jsEditor.FormatCodeFromToolbar();

    agHelper.ValidateToastMessage(FORMAT_FAILED_MESSAGE);
    jsEditor.AssertJSObjectCode(CODE_WITH_SYNTAX_ERROR);
  });

  it("4. The save shortcut formats the code only when Format on save is on", () => {
    createJSObject(UNFORMATTED_CODE);
    jsEditor.AssertJSObjectCode(UNFORMATTED_CODE);

    // The setting is off by default. The shortcut only indents.
    jsEditor.PressSaveShortcut();
    jsEditor.AssertJSObjectCode(INDENTED_CODE);

    jsEditor.SetFormatOnSave(true);
    jsEditor.PressSaveShortcut();
    jsEditor.AssertJSObjectCode(FORMATTED_CODE);
    agHelper.AssertAutoSave();

    // The format and the indent use the same indent. With the setting off
    // again, the shortcut must leave the formatted code as it is.
    jsEditor.SetFormatOnSave(false);
    jsEditor.PressSaveShortcut();
    jsEditor.AssertJSObjectCode(FORMATTED_CODE);
  });
});
