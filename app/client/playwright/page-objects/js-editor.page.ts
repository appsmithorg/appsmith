import type { Page, Locator, Response } from "@playwright/test";
import { API } from "../constants/api-routes";
import { ROUTES } from "../constants/routes";
import { SELECTORS } from "../constants/selectors";
import { editorUrl } from "../helpers/url";

// The part of the CodeMirror 5 editor that this page object uses.
interface CodeMirrorEditor {
  execCommand(name: string): void;
  focus(): void;
  getValue(): string;
  replaceSelection(text: string, select?: string, origin?: string): void;
}

type CodeMirrorHost = Element & { CodeMirror: CodeMirrorEditor };

export class JSEditorPage {
  private readonly page: Page;

  constructor(page: Page) {
    this.page = page;
  }

  /** Opens the JS pane of a page in the editor. */
  async gotoJSPane(pageId: string) {
    await this.page.goto(editorUrl({ pageId }) + ROUTES.jsObjectsSuffix);
  }

  /** The button that adds a JS object when the page has none. */
  get addButton(): Locator {
    return this.page.getByTestId("t--add-item");
  }

  get codeEditor(): Locator {
    return this.page.locator(SELECTORS.jsObjectCodeMirror);
  }

  get formatCodeButton(): Locator {
    return this.page.getByTestId("t--js-format-code");
  }

  get moreActionsButton(): Locator {
    return this.page.getByTestId("t--more-action-trigger");
  }

  get formatCodeMenuItem(): Locator {
    return this.page.getByRole("menuitem", { name: /Format code/ });
  }

  get settingsButton(): Locator {
    return this.page.getByTestId("t--js-settings-trigger");
  }

  get formatOnSaveSwitch(): Locator {
    return this.page.getByTestId("t--js-format-on-save");
  }

  /** The visible label of the switch. The switch input itself is hidden. */
  get formatOnSaveLabel(): Locator {
    return this.page.getByText("Format on save", { exact: true });
  }

  /** Resolves when the server has created a JS object. */
  waitForCreate(): Promise<Response> {
    return this.page.waitForResponse(
      (response) =>
        response.url().includes(API.jsCollections) &&
        response.request().method() === "POST" &&
        response.ok(),
    );
  }

  /** Resolves when the server has saved the JS object. */
  waitForSave(): Promise<Response> {
    return this.page.waitForResponse(
      (response) =>
        response.url().includes(API.jsCollections) &&
        response.request().method() === "PUT" &&
        response.ok(),
    );
  }

  /**
   * Replaces all the code, as a paste does.
   * A paste does not indent or close brackets, so the editor holds the text
   * exactly as given. The editor saves a change only when it has focus.
   */
  async pasteCode(code: string) {
    await this.codeEditor.evaluate((element, text) => {
      const editor = (element as unknown as CodeMirrorHost).CodeMirror;

      editor.focus();
      editor.execCommand("selectAll");
      editor.replaceSelection(text, undefined, "paste");
    }, code);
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
