import { getExportCellValue } from "widgets/TableWidgetV2/utilities/getExportCellValue";
import type { TableColumnProps } from "../../Constants";
import { isString } from "lodash";

const escapeCsvField = (value: string) => value.replace(/"/g, '""');

export const transformTableDataIntoCsv = (props: {
  columns: TableColumnProps[];
  data: Array<Record<string, unknown>>;
  delimiter?: string;
}) => {
  const csvData = [];
  const delimiter = props.delimiter || ",";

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
      let value = data[column.alias];

      if (column.metaProperties && !column.metaProperties.isHidden) {
        value = getExportCellValue(column.metaProperties.type, value);

        // Collapse newlines (LF, CRLF, CR) so a cell cannot split CSV rows.
        if (isString(value)) {
          value = value.replace(/\r\n|\r|\n/g, " ");
        }

        const shouldQuote =
          isString(value) && (value.includes(delimiter) || value.includes('"'));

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
  csvData: Array<Array<unknown>>;
  delimiter: string;
}) => {
  let csvContent = "";

  props.csvData.forEach((infoArray: Array<unknown>, index: number) => {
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
