import type { APIRequestContext, Page } from "@playwright/test";
import { test, expect } from "../../../fixtures";
import type { AppInfo, WorkspaceInfo } from "../../../helpers/api";
import { createJSObject, getFirstPage } from "../../../helpers/api";
import { JSEditorPage } from "../../../page-objects/js-editor.page";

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

interface Setup {
  api: APIRequestContext;
  app: AppInfo;
  page: Page;
  workspace: WorkspaceInfo;
}

/**
 * Creates a JS object with this code through the API and opens it in the
 * editor. Returns when the editor shows the code.
 */
async function openJSObject(
  { api, app, page, workspace }: Setup,
  code: string,
): Promise<JSEditorPage> {
  const firstPage = await getFirstPage(api, app.id);
  const jsObject = await createJSObject(api, {
    name: "JSObject1",
    body: code,
    workspaceId: workspace.id,
    appId: app.id,
    pageId: firstPage.id,
  });
  const jsEditor = new JSEditorPage(page);

  await jsEditor.gotoJSObject(firstPage.urlId, jsObject.urlId);
  await expect.poll(() => jsEditor.code()).toBe(code);

  return jsEditor;
}

/** Turns "Format on save" on or off in the settings of the JS object editor. */
async function setFormatOnSave(jsEditor: JSEditorPage, enable: boolean) {
  await jsEditor.settingsButton.click();
  await expect(jsEditor.formatOnSaveSwitch).toBeChecked({ checked: !enable });
  await jsEditor.formatOnSaveLabel.click();
  await expect(jsEditor.formatOnSaveSwitch).toBeChecked({ checked: enable });

  // Close the settings, so they do not cover the editor.
  await jsEditor.settingsButton.click();
  await expect(jsEditor.formatOnSaveLabel).toBeHidden();
}

test.describe("JS object — format code", () => {
  test("formats all the code from the toolbar button", async ({
    api,
    app,
    page,
    workspace,
  }) => {
    const jsEditor = await openJSObject(
      { api, app, page, workspace },
      UNFORMATTED_CODE,
    );
    const saved = jsEditor.waitForSave();

    await jsEditor.formatCodeButton.click();

    await expect.poll(() => jsEditor.code()).toBe(FORMATTED_CODE);
    await saved;
  });

  test("formats all the code from the menu", async ({
    api,
    app,
    page,
    workspace,
  }) => {
    const jsEditor = await openJSObject(
      { api, app, page, workspace },
      UNFORMATTED_CODE,
    );
    const saved = jsEditor.waitForSave();

    await jsEditor.moreActionsButton.click();
    await jsEditor.formatCodeMenuItem.click();

    await expect.poll(() => jsEditor.code()).toBe(FORMATTED_CODE);
    await saved;
  });

  test("keeps the code when it has a syntax error", async ({
    api,
    app,
    page,
    workspace,
  }) => {
    const jsEditor = await openJSObject(
      { api, app, page, workspace },
      CODE_WITH_SYNTAX_ERROR,
    );

    await jsEditor.formatCodeButton.click();

    // The toast shows that the format has run and failed.
    await expect(page).toShowToast(FORMAT_FAILED_MESSAGE);
    await expect.poll(() => jsEditor.code()).toBe(CODE_WITH_SYNTAX_ERROR);
  });

  test("shows the line of a syntax error", async ({
    api,
    app,
    page,
    workspace,
  }) => {
    const jsEditor = await openJSObject(
      { api, app, page, workspace },
      CODE_WITH_SYNTAX_ERROR,
    );

    await jsEditor.formatCodeButton.click();

    await expect(page).toShowToast(FORMAT_FAILED_MESSAGE);
  });

  test("the save shortcut only indents when format on save is off", async ({
    api,
    app,
    page,
    workspace,
  }) => {
    const jsEditor = await openJSObject(
      { api, app, page, workspace },
      UNFORMATTED_CODE,
    );

    // The setting is off by default.
    await jsEditor.pressSaveShortcut();

    await expect.poll(() => jsEditor.code()).toBe(INDENTED_CODE);
  });

  test("the save shortcut formats the code when format on save is on", async ({
    api,
    app,
    page,
    workspace,
  }) => {
    const jsEditor = await openJSObject(
      { api, app, page, workspace },
      UNFORMATTED_CODE,
    );

    await setFormatOnSave(jsEditor, true);

    const saved = jsEditor.waitForSave();

    await jsEditor.pressSaveShortcut();

    await expect.poll(() => jsEditor.code()).toBe(FORMATTED_CODE);
    await saved;
  });

  test("the save shortcut leaves formatted code as it is when format on save is off", async ({
    api,
    app,
    page,
    workspace,
  }) => {
    const jsEditor = await openJSObject(
      { api, app, page, workspace },
      FORMATTED_CODE,
    );

    // The format and the indent use the same indent, so the indent of the
    // shortcut must not change formatted code.
    await jsEditor.pressSaveShortcut();

    await expect.poll(() => jsEditor.code()).toBe(FORMATTED_CODE);
  });
});
