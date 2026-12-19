import { ColumnTypes } from "widgets/TableWidgetV2/constants";
import { getTextFromHTML } from "./getTextFromHTML";

/**
 * Spreadsheet formula-injection prefixes for CSV export.
 * Prefixing with `'` forces the cell to be treated as text.
 * Excel skips this step: SheetJS writes primitive strings as text cells.
 * See https://owasp.org/www-community/attacks/CSV_Injection
 */
const SPREADSHEET_FORMULA_PREFIX = /^[=+\-@\t\r]/;

export const neutralizeSpreadsheetFormula = (value: string): string => {
  if (SPREADSHEET_FORMULA_PREFIX.test(value)) {
    return `'${value}`;
  }

  return value;
};

/**
 * Number with comma thousands separators, e.g. "1,337.00" or "-12,000".
 * Anything that does not match is left to Number() as is.
 */
const THOUSANDS_SEPARATED_NUMBER = /^[+-]?\d{1,3}(,\d{3})+(\.\d+)?$/;

/**
 * Converts a string from a number column for Excel. Empty strings and text
 * that is not a number are returned unchanged so that no data is replaced by 0.
 */
export const toExcelNumber = (value: string): number | string => {
  const trimmed = value.trim();

  if (trimmed === "") {
    return value;
  }

  const normalized = THOUSANDS_SEPARATED_NUMBER.test(trimmed)
    ? trimmed.replace(/,/g, "")
    : trimmed;
  const parsed = Number(normalized);

  return Number.isFinite(parsed) ? parsed : value;
};

export interface GetExportCellValueOptions {
  /**
   * When true, coerce numeric strings to numbers (Excel number columns)
   * before formula neutralization so legitimate negatives stay numeric.
   * Empty strings and non-numeric text are kept as they are.
   */
  asNumber?: boolean;
  /**
   * When false, skip the CSV apostrophe prefix. Use for Excel, where
   * SheetJS already stores primitive strings as text cells. Default true.
   */
  neutralizeFormulas?: boolean;
}

/**
 * Shared cell formatting for CSV and Excel download.
 * Strips HTML columns to plain text, then optionally neutralizes
 * spreadsheet formula-injection prefixes on string values (CSV).
 */
export const getExportCellValue = (
  columnType: string | undefined,
  value: unknown,
  options?: GetExportCellValueOptions,
): unknown => {
  let result: unknown = value;

  if (columnType === ColumnTypes.HTML) {
    result = getTextFromHTML(value);
  }

  if (options?.asNumber) {
    if (typeof result === "string") {
      return toExcelNumber(result);
    }

    return result;
  }

  if (typeof result === "string" && options?.neutralizeFormulas !== false) {
    return neutralizeSpreadsheetFormula(result);
  }

  return result;
};
