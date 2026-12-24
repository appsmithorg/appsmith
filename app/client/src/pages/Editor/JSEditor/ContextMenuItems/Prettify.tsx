import React from "react";
import { MenuItem, Text } from "@appsmith/ads";
import type { JSCollection } from "entities/JSCollection";
import { useFormatJSObject } from "../useFormatJSObject";

interface Props {
  jsAction: JSCollection;
  disabled?: boolean;
}

/**
 * Menu item that formats the JS object with Prettier.
 * It formats only the selection when text is selected in the editor.
 *
 * The name stays `Prettify` because EE menus import it.
 */
export const Prettify = ({ disabled, jsAction }: Props) => {
  const { formatCode, label, shortcutText } = useFormatJSObject({
    disabled,
    jsCollectionId: jsAction.id,
    source: "menu",
  });

  return (
    <MenuItem disabled={disabled} onSelect={formatCode} startIcon="code">
      <Text color={"var(--ads-v2-color-fg)"}>{label}</Text>
      <Text
        color={"var(--ads-v2-color-fg-muted)"}
        kind="body-s"
        style={{ marginLeft: "7px" }}
      >
        {shortcutText}
      </Text>
    </MenuItem>
  );
};
