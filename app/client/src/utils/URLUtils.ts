import _ from "lodash";

export function getQueryParams() {
  const urlParams = new URLSearchParams(window.location.search);
  const keys = urlParams.keys();
  let key = keys.next().value;
  const queryParams: Record<string, string> = {};

  while (key) {
    queryParams[key] = urlParams.get(key) as string;
    key = keys.next().value;
  }

  return queryParams;
}

// TODO: Fix this the next time the file is edited
// eslint-disable-next-line @typescript-eslint/no-explicit-any
export function convertObjectToQueryParams(object: any): string {
  if (!_.isNil(object)) {
    const paramArray: string[] = _.map(_.keys(object), (key) => {
      return encodeURIComponent(key) + "=" + encodeURIComponent(object[key]);
    });

    return "?" + _.join(paramArray, "&");
  } else {
    return "";
  }
}

/**
 * Parses `value` as a URL. Returns null when it does not parse. A relative
 * value resolves against `base` when one is given.
 */
export function parseURL(value: string, base?: string): URL | null {
  try {
    return new URL(value, base);
  } catch (e) {
    return null;
  }
}

/** Checks URL syntax only. It accepts every scheme. */
export function isValidURL(url: string): boolean {
  return parseURL(url) !== null;
}

/** URL schemes that navigateTo and table URL cells may open. */
export const ALLOWED_EXTERNAL_NAVIGATION_PROTOCOLS: ReadonlySet<string> =
  new Set(["http:", "https:", "mailto:", "tel:", "sms:", "ftp:"]);

/**
 * Checks the scheme of a parsed URL against an allowlist. Read the scheme
 * from the parsed URL, never from the raw string: the parser lower-cases it
 * and removes the spaces and control characters that browsers ignore.
 */
export function hasAllowedURLProtocol(
  url: URL,
  allowedProtocols: ReadonlySet<string>,
): boolean {
  return allowedProtocols.has(url.protocol);
}

/**
 * Checks a link that opens in the browser, such as a table URL cell. A
 * relative value resolves against the current page and is allowed.
 */
export function isAllowedNavigationURL(value: string): boolean {
  const url = parseURL(value, window.location.href);

  return (
    url !== null &&
    hasAllowedURLProtocol(url, ALLOWED_EXTERNAL_NAVIGATION_PROTOCOLS)
  );
}

/** URL schemes that a documentation link in the code editor may open. */
export const ALLOWED_DOCUMENTATION_PROTOCOLS: ReadonlySet<string> = new Set([
  "http:",
  "https:",
]);

/**
 * Checks a documentation link that the code editor shows for a library or a
 * function, such as the [docs] link in an autocomplete tooltip. Library
 * records supply these links, so only an absolute http or https URL passes.
 */
export function isAllowedDocumentationURL(value: unknown): value is string {
  if (typeof value !== "string" || value.trim() === "") return false;

  const url = parseURL(value);

  return (
    url !== null && hasAllowedURLProtocol(url, ALLOWED_DOCUMENTATION_PROTOCOLS)
  );
}

export function matchesURLPattern(url: string) {
  return (
    url.match(
      /\(?(?:(http|https|ftp|mailto|tel):\/\/)?(?:((?:[^\W\s]|\.|-|[:]{1})+)@{1})?((?:www.)?(?:[^\W\s]|\.|-)+[\.][^\W\s]{2,4}|localhost(?=\/)|\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3})(?::(\d*))?([\/]?[^\s\?]*[\/]{1})*(?:\/?([^\s\n\?\[\]\{\}\#]*(?:(?=\.)){1}|[^\s\n\?\[\]\{\}\.\#]*)?([\.]{1}[^\s\?\#]*)?)?(?:\?{1}([^\s\n\#\[\]]*))?([\#][^\s\n]*)?\)?/g,
    ) !== null
  );
}

export const sanitizeString = (str: string): string => {
  return str.toLowerCase().replace(/[^a-z0-9]/g, "_");
};
