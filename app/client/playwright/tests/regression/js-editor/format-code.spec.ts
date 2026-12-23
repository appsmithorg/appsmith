import type { Page } from "@playwright/test";
import { test, expect } from "../../../fixtures";
import { getFirstPageId } from "../../../helpers/api";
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

/**
 * Creates a JS object in the app and replaces its code.
 * Returns when the server has saved the code.
 */
async function createJSObject(
  page: Page,
  pageId: string,
  code: string,
): Promise<JSEditorPage> {
  const jsEditor = new JSEditorPage(page);

  await jsEditor.gotoJSPane(pageId);

  const created = jsEditor.waitForCreate();

  await jsEditor.addButton.click();
  await created;
  await expect(jsEditor.codeEditor).toBeVisible();

  const saved = jsEditor.waitForSave();

  await jsEditor.pasteCode(code);
  await saved;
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
  }) => {
    const pageId = await getFirstPageId(api, app.id);
    const jsEditor = await createJSObject(page, pageId, UNFORMATTED_CODE);
    const saved = jsEditor.waitForSave();

    await jsEditor.formatCodeButton.click();

    await expect.poll(() => jsEditor.code()).toBe(FORMATTED_CODE);
    await saved;
  });

  test("formats all the code from the menu", async ({ api, app, page }) => {
    const pageId = await getFirstPageId(api, app.id);
    const jsEditor = await createJSObject(page, pageId, UNFORMATTED_CODE);
    const saved = jsEditor.waitForSave();

    await jsEditor.moreActionsButton.click();
    await jsEditor.formatCodeMenuItem.click();

    await expect.poll(() => jsEditor.code()).toBe(FORMATTED_CODE);
    await saved;
  });

  test("keeps the code when it has a syntax error, and shows the line", async ({
    api,
    app,
    page,
  }) => {
    const pageId = await getFirstPageId(api, app.id);
    const jsEditor = await createJSObject(page, pageId, CODE_WITH_SYNTAX_ERROR);

    await jsEditor.formatCodeButton.click();

    await expect(page).toShowToast(FORMAT_FAILED_MESSAGE);
    await expect.poll(() => jsEditor.code()).toBe(CODE_WITH_SYNTAX_ERROR);
  });

  test("the save shortcut only indents when format on save is off", async ({
    api,
    app,
    page,
  }) => {
    const pageId = await getFirstPageId(api, app.id);
    const jsEditor = await createJSObject(page, pageId, UNFORMATTED_CODE);

    // The setting is off by default.
    await jsEditor.pressSaveShortcut();

    await expect.poll(() => jsEditor.code()).toBe(INDENTED_CODE);
  });

  test("the save shortcut formats the code when format on save is on", async ({
    api,
    app,
    page,
  }) => {
    const pageId = await getFirstPageId(api, app.id);
    const jsEditor = await createJSObject(page, pageId, UNFORMATTED_CODE);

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
  }) => {
    const pageId = await getFirstPageId(api, app.id);
    const jsEditor = await createJSObject(page, pageId, FORMATTED_CODE);

    // The format and the indent use the same indent, so the indent of the
    // shortcut must not change formatted code.
    await jsEditor.pressSaveShortcut();

    await expect.poll(() => jsEditor.code()).toBe(FORMATTED_CODE);
  });
});
