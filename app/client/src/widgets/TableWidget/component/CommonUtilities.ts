import type { TableColumnProps } from "./Constants";
import { ColumnTypes } from "./Constants";
import { isPlainObject, isNil, isString } from "lodash";
import moment from "moment";
import { neutralizeSpreadsheetFormula } from "widgets/TableWidgetV2/utilities/getExportCellValue";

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
      // Only drop hidden columns: an empty title must stay so the header
      // row keeps one field per data column (undefined prints as empty).
      .filter((i) => i !== null),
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

export const serializeCsvData = (props: {
  // TODO: Fix this the next time the file is edited
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  csvData: Array<Array<any>>;
  delimiter: string;
}) => {
  let csvContent = "";

  // TODO: Fix this the next time the file is edited
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  props.csvData.forEach((infoArray: Array<any>, index: number) => {
    const dataString =
      // A sole empty header field serializes to a blank line, which a CSV reader reads as zero fields and shifts
      // the first data row into the header position. Quoting it keeps the field; a data cell stays unquoted so
      // loaders that tell NULL from an empty string, such as PostgreSQL COPY CSV, keep seeing the original.
      index === 0 &&
      infoArray.length === 1 &&
      (infoArray[0] === "" ||
        infoArray[0] === null ||
        infoArray[0] === undefined)
        ? '""'
        : infoArray.join(props.delimiter);

    csvContent += index < props.csvData.length ? dataString + "\n" : dataString;
  });

  return csvContent;
};
