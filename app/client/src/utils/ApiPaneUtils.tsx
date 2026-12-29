import { CONTENT_TYPE_HEADER_KEY } from "../PluginActionEditor/constants/CommonApiConstants";
import {
  getDynamicStringSegments,
  isDynamicValue,
} from "./DynamicBindingUtils";

/**
 * This function updates the header at a given index.
 * If headerIndexToUpdate is -1, i.e the header we are looking for is not present, then
 * update the header key-value pair in the first non-empty row
 * @param headers
 * @param headerIndexToUpdate
 * @returns
 */
// TODO: Fix this the next time the file is edited
// eslint-disable-next-line @typescript-eslint/no-explicit-any
export const getIndextoUpdate = (headers: any, headerIndexToUpdate: number) => {
  const firstEmptyHeaderRowIndex: number = headers?.findIndex(
    (element: { key: string; value: string }) =>
      element && element.key === "" && element.value === "",
  );
  const newHeaderIndex =
    firstEmptyHeaderRowIndex > -1 ? firstEmptyHeaderRowIndex : headers.length;
  const indexToUpdate =
    headerIndexToUpdate > -1 ? headerIndexToUpdate : newHeaderIndex;

  return indexToUpdate;
};

export const queryParamsRegEx = /([\s\S]*?)(\?(?![^{]*})[\s\S]*)?$/;

export function parseUrlForQueryParams(url: string) {
  const padQueryParams = { key: "", value: "" };
  let params = Array(2).fill(padQueryParams);
  const dynamicValuesDetected: string[] = [];
  const matchGroup = url.match(queryParamsRegEx) || [];
  const parsedUrlWithQueryParams = matchGroup[2] || "";

  const dynamicStringSegments = getDynamicStringSegments(
    parsedUrlWithQueryParams,
  );

  // Indexed placeholders in the Unicode private-use area: a literal "~" in
  // the URL must survive parsing, and a key or value may hold more than one
  // dynamic segment. The marker carries a counter and is advanced until it
  // is absent from the query string, so literal private-use text is never
  // mistaken for a placeholder when the dynamic values are restored. A
  // counter keeps the marker (and the restoration pattern built from it)
  // short even when the query string holds a long private-use run.
  let markerCounter = 0;
  let placeholderMarker = `\uE000${markerCounter}\uE002`;

  while (parsedUrlWithQueryParams.includes(placeholderMarker)) {
    markerCounter += 1;
    placeholderMarker = `\uE000${markerCounter}\uE002`;
  }

  const templateStringSegments = dynamicStringSegments.map((segment) => {
    if (isDynamicValue(segment)) {
      const placeholder = `${placeholderMarker}${dynamicValuesDetected.length}\uE001`;

      dynamicValuesDetected.push(segment);

      return placeholder;
    }

    return segment;
  });

  if (parsedUrlWithQueryParams.indexOf("?") > -1) {
    const paramsString = templateStringSegments
      .join("")
      .slice(parsedUrlWithQueryParams.indexOf("?") + 1);

    const paramsWithDynamicValues = paramsString.split("&").map((p) => {
      const firstEqualPos = p.indexOf("=");
      const keyValue =
        firstEqualPos > -1
          ? [p.substring(0, firstEqualPos), p.substring(firstEqualPos + 1)]
          : [p, ""];

      return { key: keyValue[0] || "", value: keyValue[1] || "" };
    });

    params = paramsWithDynamicValues.map((queryParam) => {
      const placeholderPattern = new RegExp(
        `${placeholderMarker}(\\d+)\\uE001`,
        "g",
      );
      const restoreDynamicValues = (value: string) =>
        value.replace(
          placeholderPattern,
          (match, index: string) =>
            dynamicValuesDetected[Number(index)] ?? match,
        );

      return {
        key: restoreDynamicValues(queryParam.key),
        value: restoreDynamicValues(queryParam.value),
      };
    });
  }

  return params;
}

/**
 *
 * @param headers Array of key value pairs
 * @returns string body type of API request
 */
export function getContentTypeHeaderValue(
  headers: Array<{ key: string; value: string }>,
): string {
  return (
    headers.find(
      (h: { key: string; value: string }) =>
        h.key?.trim().toLowerCase() === CONTENT_TYPE_HEADER_KEY,
    )?.value || ""
  );
}
