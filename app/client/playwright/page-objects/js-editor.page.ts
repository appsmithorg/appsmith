import type { Page, Locator, Response } from "@playwright/test";
import { API } from "../constants/api-routes";
import { ROUTES } from "../constants/routes";
import { SELECTORS, TEST_IDS } from "../constants/selectors";
import { editorUrl } from "../helpers/url";

// The part of the CodeMirror 5 editor that this page object uses.
interface CodeMirrorEditor {
  focus(): void;
  getValue(): string;
}

type CodeMirrorHost = Element & { CodeMirror: CodeMirrorEditor };

/** True for the answer to a successful save of a JS object. */
function isSaveResponse(response: Response): boolean {
  return (
    response.url().includes(API.jsCollections) &&
    response.request().method() === "PUT" &&
    response.ok()
  );
}

export class JSEditorPage {
  private readonly page: Page;

  constructor(page: Page) {
    this.page = page;
  }

  /** Opens a JS object in the editor. Both ids are the ids used in URLs. */
  async gotoJSObject(pageId: string, jsObjectId: string) {
    const jsPane = editorUrl({ pageId }) + ROUTES.jsObjectsSuffix;

    await this.page.goto(`${jsPane}/${jsObjectId}`);
  }

  get codeEditor(): Locator {
    return this.page.locator(SELECTORS.jsObjectCodeMirror);
  }

  get formatCodeButton(): Locator {
    return this.page.getByTestId(TEST_IDS.jsFormatCode);
  }

  get moreActionsButton(): Locator {
    return this.page.getByTestId(TEST_IDS.moreActionsTrigger);
  }

  get formatCodeMenuItem(): Locator {
    return this.page.getByRole("menuitem", { name: /Format code/ });
  }

  get settingsButton(): Locator {
    return this.page.getByTestId(TEST_IDS.jsSettingsTrigger);
  }

  get formatOnSaveSwitch(): Locator {
    return this.page.getByTestId(TEST_IDS.jsFormatOnSave);
  }

  /** The visible label of the switch. The switch input itself is hidden. */
  get formatOnSaveLabel(): Locator {
    return this.page.getByText("Format on save", { exact: true });
  }

  /** Resolves when the server has saved the JS object. */
  waitForSave(): Promise<Response> {
    return this.page.waitForResponse(isSaveResponse);
  }

  /** Reads all the code of the JS object that is open. */
  async code(): Promise<string> {
    return this.codeEditor.evaluate((element) =>
      (element as unknown as CodeMirrorHost).CodeMirror.getValue(),
    );
  }

  /** Presses the save shortcut with the focus in the code editor. */
  async pressSaveShortcut() {
    await this.codeEditor.evaluate((element) =>
      (element as unknown as CodeMirrorHost).CodeMirror.focus(),
    );
    await this.page.keyboard.press("ControlOrMeta+s");
  }
}
