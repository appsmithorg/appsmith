import type { TableColumnProps } from "./Constants";
import { ColumnTypes } from "./Constants";
import { isPlainObject, isNil, isString } from "lodash";
import moment from "moment";
import {
  neutralizeSpreadsheetFormula,
  toExcelNumber,
} from "widgets/TableWidgetV2/utilities/getExportCellValue";

export interface ExcelCellData {
  value: string | number;
  type: "number" | "string";
}

/**
 * Builds the zipcelx cell for a value of the Excel export. In a number column,
 * numeric strings become numbers. Empty strings and other text stay strings,
 * because zipcelx would write them as a number cell otherwise.
 */
export const getExcelCellData = (
  value: unknown,
  isNumberColumn: boolean,
): ExcelCellData => {
  if (!isNumberColumn) {
    return { value: value as string | number, type: "string" };
  }

  if (typeof value === "string") {
    const converted = toExcelNumber(value);

    // Excel holds 15 significant digits, so a longer number would lose some.
    const digits = value.replace(/\D/g, "").replace(/^0+|0+$/g, "");

    if (digits.length > 15 && /^\s*[+-]?[\d,]*(\.\d*)?\s*$/.test(value)) {
      return { value, type: "string" };
    }

    return {
      value: converted,
      type: typeof converted === "number" ? "number" : "string",
    };
  }

  if (typeof value === "number" && Number.isFinite(value)) {
    return { value, type: "number" };
  }

  // zipcelx writes a number cell's value as is, so "null" or "true" would
  // end up where Excel expects a number.
  return { value: isNil(value) ? "" : String(value), type: "string" };
};

const escapeCsvField = (value: string) => value.replace(/"/g, '""');

export function sortTableFunction(
  filteredTableData: Array<Record<string, unknown>>,
  columnType: string,
  sortedColumn: string,
  sortOrder: boolean,
) {
  const tableData = filteredTableData ? [...filteredTableData] : [];

  return tableData.sort(
    // TODO: Fix this the next time the file is edited
    // eslint-disable-next-line @typescript-eslint/no-explicit-any
    (a: { [key: string]: any }, b: { [key: string]: any }) => {
      if (
        isPlainObject(a) &&
        isPlainObject(b) &&
        !isNil(a[sortedColumn]) &&
        !isNil(b[sortedColumn])
      ) {
        switch (columnType) {
          case ColumnTypes.NUMBER:
            return sortOrder
              ? Number(a[sortedColumn]) > Number(b[sortedColumn])
                ? 1
                : -1
              : Number(b[sortedColumn]) > Number(a[sortedColumn])
                ? 1
                : -1;
          case ColumnTypes.DATE:
            return sortOrder
              ? moment(a[sortedColumn]).isAfter(b[sortedColumn])
                ? 1
                : -1
              : moment(b[sortedColumn]).isAfter(a[sortedColumn])
                ? 1
                : -1;
          default:
            return sortOrder
              ? a[sortedColumn].toString().toUpperCase() >
                b[sortedColumn].toString().toUpperCase()
                ? 1
                : -1
              : b[sortedColumn].toString().toUpperCase() >
                  a[sortedColumn].toString().toUpperCase()
                ? 1
                : -1;
        }
      } else {
        return sortOrder ? 1 : 0;
      }
    },
  );
}

export const transformTableDataIntoCsv = (props: {
  columns: TableColumnProps[];
  data: Array<Record<string, unknown>>;
}) => {
  const csvData = [];

  csvData.push(
    props.columns
      .map((column: TableColumnProps) => {
        if (column.metaProperties && !column.metaProperties.isHidden) {
          return column.Header;
        }

        return null;
      })
      .filter((i) => !!i),
  );

  for (let row = 0; row < props.data.length; row++) {
    // TODO: Fix this the next time the file is edited
    // eslint-disable-next-line @typescript-eslint/no-explicit-any
    const data: { [key: string]: any } = props.data[row];
    const csvDataRow = [];

    for (let colIndex = 0; colIndex < props.columns.length; colIndex++) {
      const column = props.columns[colIndex];
      let value = data[column.accessor];

      if (column.metaProperties && !column.metaProperties.isHidden) {
        value =
          isString(value) && value.includes("\n")
            ? value.replace("\n", " ")
            : value;

        // Match Table v2 CSV export: neutralize spreadsheet formula prefixes.
        if (isString(value)) {
          value = neutralizeSpreadsheetFormula(value);
        }

        // Quote when the field contains a comma or `"`. Otherwise a value like
        // `"=1+2"` is written raw and CSV parsers treat the quotes as syntax,
        // decoding the cell to `=1+2` and bypassing neutralization.
        const shouldQuote =
          isString(value) && (value.includes(",") || value.includes('"'));

        if (shouldQuote) {
          csvDataRow.push(`"${escapeCsvField(value)}"`);
        } else {
          csvDataRow.push(value);
        }
      }
    }

    csvData.push(csvDataRow);
  }

  return csvData;
};
