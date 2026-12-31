import * as prettier from "prettier/standalone";
import * as babelPlugin from "prettier/plugins/babel";
import * as estreePlugin from "prettier/plugins/estree";
import { getAST, isObjectExpression, SourceType } from "@shared/ast";
import type { Node } from "acorn";

// This module pulls in Prettier. Load it with a dynamic import so Prettier
// stays out of the main editor bundle. See formatJSObjectInEditor.ts.

export interface FormatSelection {
  // Character offsets into the code. `end` is exclusive.
  start: number;
  end: number;
}

export interface FormatRequest {
  code: string;
  cursorOffset: number;
  selection?: FormatSelection;
}

export interface FormatResult {
  code: string;
  cursorOffset: number;
}

interface PropertyRange {
  start: number;
  end: number;
}

const PRETTIER_OPTIONS = {
  parser: "babel",
  plugins: [babelPlugin, estreePlugin],
  printWidth: 80,
  // The JS object editor indents with tabs that are 2 columns wide.
  // Use the same indent here. Otherwise the format and the indent-only save
  // shortcut would rewrite the indent of each other on every use.
  useTabs: true,
  tabWidth: 2,
};

const EXPORT_DEFAULT_DECLARATION = "ExportDefaultDeclaration";

const isWordCharacter = (character: string | undefined) =>
  character !== undefined && /[A-Za-z0-9_$]/.test(character);

const isWhiteSpace = (character: string | undefined) =>
  character !== undefined && /\s/.test(character);

/**
 * Returns the range of each top-level property of the `export default` object.
 * Returns undefined when the code has no such object or does not parse.
 */
const getPropertyRanges = (code: string): PropertyRange[] | undefined => {
  try {
    // acorn types a parsed program as a plain `Node`, without its `body`.
    const program = getAST(code, {
      sourceType: SourceType.module,
    }) as Node & { body: Node[] };
    const exportNode = program.body.find(
      (node) => node.type === EXPORT_DEFAULT_DECLARATION,
    ) as (Node & { declaration: Node }) | undefined;

    if (!exportNode || !isObjectExpression(exportNode.declaration)) return;

    return exportNode.declaration.properties.map(({ end, start }) => ({
      start,
      end,
    }));
  } catch (e) {
    return;
  }
};

/**
 * Returns the offset where the line of `offset` starts, when only spaces or
 * tabs sit between the two. Returns undefined when other text sits between.
 */
const getLineStartBeforeIndent = (code: string, offset: number) => {
  let index = offset;

  while (index > 0 && (code[index - 1] === " " || code[index - 1] === "\t")) {
    index--;
  }

  return index === 0 || code[index - 1] === "\n" ? index : undefined;
};

const trimSelection = (
  code: string,
  selection: FormatSelection,
): FormatSelection => {
  let start = Math.max(0, Math.min(selection.start, selection.end));
  let end = Math.min(code.length, Math.max(selection.start, selection.end));

  while (start < end && isWhiteSpace(code[start])) start++;

  while (end > start && isWhiteSpace(code[end - 1])) end--;

  return { start, end };
};

/**
 * Finds where the cursor belongs in the formatted code.
 *
 * Prettier can do this (`formatWithCursor`), but in Prettier 3.2.5 that call
 * takes seconds on a few kB of unformatted code and freezes the browser tab.
 * This function reads each text once.
 *
 * It relies on one fact. Prettier keeps every letter, digit, `_` and `$` and
 * keeps them in order. So the cursor stays after the same number of those
 * characters. The result can be off by a few characters when Prettier adds or
 * removes punctuation next to the cursor.
 */
export const mapCursorOffset = (
  code: string,
  formattedCode: string,
  cursorOffset: number,
) => {
  const cursor = Math.max(0, Math.min(cursorOffset, code.length));

  if (cursor === code.length) return formattedCode.length;

  // Count the word characters before the cursor, and the punctuation between
  // the last of them and the cursor.
  let wordCount = 0;
  let punctuationCount = 0;

  for (let index = 0; index < cursor; index++) {
    if (isWordCharacter(code[index])) {
      wordCount++;
      punctuationCount = 0;
    } else if (!isWhiteSpace(code[index])) {
      punctuationCount++;
    }
  }

  // `afterWord` is the offset after the same word character in the new code.
  let afterWord = 0;
  let seen = 0;

  while (seen < wordCount && afterWord < formattedCode.length) {
    if (isWordCharacter(formattedCode[afterWord])) seen++;

    afterWord++;
  }

  // `nextWord` is the offset of the word character that follows it.
  let nextWord = afterWord;

  while (
    nextWord < formattedCode.length &&
    !isWordCharacter(formattedCode[nextWord])
  ) {
    nextWord++;
  }

  // When the cursor sits in the indent, right before a word, keep it right
  // before that word.
  const isInIndent = getLineStartBeforeIndent(code, cursor) !== undefined;

  if (isInIndent && isWordCharacter(code[cursor])) return nextWord;

  // Otherwise step over the same amount of punctuation.
  let offset = afterWord;

  while (offset < nextWord && punctuationCount > 0) {
    if (!isWhiteSpace(formattedCode[offset])) punctuationCount--;

    offset++;
  }

  // When the cursor sits in the indent, move it forward to the text of its
  // line.
  while (isInIndent && offset < nextWord && isWhiteSpace(formattedCode[offset]))
    offset++;

  return offset;
};

const formatWholeCode = async ({
  code,
  cursorOffset,
}: FormatRequest): Promise<FormatResult> => {
  const prettierCode = await prettier.format(code, PRETTIER_OPTIONS);
  // Prettier always ends the code with a line break. Keep the ending the user
  // had, so formatting does not add an empty last line to the editor.
  const formattedCode =
    !code.endsWith("\n") && prettierCode.endsWith("\n")
      ? prettierCode.slice(0, -1)
      : prettierCode;

  return {
    code: formattedCode,
    cursorOffset: mapCursorOffset(code, formattedCode, cursorOffset),
  };
};

/**
 * Returns true when "Format code" would leave the code as it is.
 * Returns false when the code has a syntax error.
 */
export const isJSObjectCodeFormatted = async (code: string) => {
  try {
    const formatted = await formatWholeCode({ code, cursorOffset: 0 });

    return formatted.code === code;
  } catch (e) {
    return false;
  }
};

/**
 * Replaces each given property with its formatted version. Leaves the rest of
 * the code as it is.
 *
 * - `properties` are the property ranges of `code`.
 * - `formattedProperties` are the property ranges of `formattedCode`, in the
 *   same order.
 */
const replaceProperties = (
  code: string,
  properties: PropertyRange[],
  formattedCode: string,
  formattedProperties: PropertyRange[],
  indexes: number[],
) => {
  let result = code;

  // Go from the last property to the first, so earlier offsets stay valid.
  for (const index of [...indexes].sort((a, b) => b - a)) {
    const original = properties[index];
    const formatted = formattedProperties[index];
    const originalLineStart = getLineStartBeforeIndent(code, original.start);
    // When the property starts its line, replace its indent too.
    // When it shares the line with other code, leave that code alone.
    const formattedStart =
      originalLineStart === undefined
        ? formatted.start
        : getLineStartBeforeIndent(formattedCode, formatted.start) ??
          formatted.start;

    result =
      result.slice(0, originalLineStart ?? original.start) +
      formattedCode.slice(formattedStart, formatted.end) +
      result.slice(original.end);
  }

  return result;
};

/**
 * Formats the part of the code that the selection touches.
 *
 * - A selection inside one function formats the statements it touches.
 * - A selection that covers more, such as a whole function, formats each
 *   top-level property it touches.
 * - A selection that touches no property, such as a comment between two
 *   functions, changes nothing.
 * - When the code is not an `export default` object, or the two parsers
 *   disagree about it, Prettier decides. It can then format more than the
 *   selection, up to all the code.
 *
 * Throws the Prettier error when the code has a syntax error.
 */
const formatSelectedCode = async (
  code: string,
  selection: FormatSelection,
): Promise<string> => {
  // Prettier formats the statements that the selection touches. When the
  // selection is not inside statements, Prettier formats the whole object.
  //
  // Prettier can also throw here on valid code. For example, when the
  // selection starts in one function and ends in the next. Keep the error
  // and try the other way below.
  let rangeFormatted: string | undefined;
  let rangeError: unknown;

  try {
    rangeFormatted = await prettier.format(code, {
      ...PRETTIER_OPTIONS,
      rangeStart: selection.start,
      rangeEnd: selection.end,
    });
  } catch (error) {
    rangeError = error;
  }

  // Returns Prettier's own result for the selection, or throws its error.
  const getRangeFormatted = () => {
    if (rangeFormatted === undefined) throw rangeError;

    return rangeFormatted;
  };

  const properties = getPropertyRanges(code);

  if (!properties) return getRangeFormatted();

  const touched = properties
    .map((_, index) => index)
    .filter(
      (index) =>
        properties[index].start < selection.end &&
        properties[index].end > selection.start,
    );

  if (touched.length === 0) return code;

  // Keep Prettier's result when it changed nothing outside the properties
  // that the selection touches. That is the statement case.
  const before = code.slice(0, properties[touched[0]].start);
  const after = code.slice(properties[touched[touched.length - 1]].end);
  const stayedInside =
    rangeFormatted !== undefined &&
    rangeFormatted.length >= before.length + after.length &&
    rangeFormatted.startsWith(before) &&
    rangeFormatted.endsWith(after);

  if (stayedInside) return getRangeFormatted();

  // Prettier formatted the whole object, or could not format the selection.
  // Format a copy of all the code and take only the touched properties from
  // it. This throws when the code has a real syntax error.
  const fullyFormatted = await prettier.format(code, PRETTIER_OPTIONS);
  const formattedProperties = getPropertyRanges(fullyFormatted);

  if (
    !formattedProperties ||
    formattedProperties.length !== properties.length
  ) {
    return getRangeFormatted();
  }

  return replaceProperties(
    code,
    properties,
    fullyFormatted,
    formattedProperties,
    touched,
  );
};

/**
 * Formats the code of a JS object with Prettier.
 *
 * - Without a selection, formats all the code.
 * - With a selection, formats only the part the selection touches.
 *   See `formatSelectedCode` for the rules.
 *
 * Throws the Prettier error when the code has a syntax error.
 */
export const formatJSObjectCode = async (
  request: FormatRequest,
): Promise<FormatResult> => {
  const selection =
    request.selection && trimSelection(request.code, request.selection);

  if (!selection || selection.start >= selection.end) {
    return formatWholeCode(request);
  }

  const code = await formatSelectedCode(request.code, selection);

  return {
    code,
    cursorOffset: Math.min(selection.start, code.length),
  };
};
