export const SELECTORS = {
  widgetByName: (name: string) => `[data-widgetname-cy="${name}"]`,
  widgetByType: (type: string) => `[data-widgetname-cy="${type}widget"]`,
  widgetInDeployed: (type: string) => `.t--widget-${type.toLowerCase()}`,
  deployedPage: ".t--app-viewer-navigation-header",
  modal: ".t--modal-widget",
  toast: ".Toastify__toast",
  sliderThumb: '[data-testid="slider-thumb"]',
  tableCell: (row: number, col: number) =>
    `.tbody .td[data-rowindex="${row}"][data-colindex="${col}"]`,
  jsonFormInput: (label: string) =>
    `//p[text()='${label}']/ancestor::div[contains(@class, 't--jsonformfield-')][1]//input`,
  jsonFormSubmitBtn: ".t--jsonform-submit-btn",
  // CodeMirror puts its own class on the element that holds the editor
  // instance. The data-testid of the wrapper scopes the lookup.
  jsObjectCodeMirror: '[data-testid="t--js-object-editor"] .CodeMirror',
} as const;

// Values of data-testid, for getByTestId().
export const TEST_IDS = {
  jsFormatCode: "t--js-format-code",
  jsFormatOnSave: "t--js-format-on-save",
  jsSettingsTrigger: "t--js-settings-trigger",
  moreActionsTrigger: "t--more-action-trigger",
} as const;
