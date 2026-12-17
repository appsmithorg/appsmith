// Third-party imports
import { isNil } from "lodash";

// Type imports
import type { ActionResponse } from "api/ActionAPI";

// Application-specific imports
import { PluginType } from "entities/Plugin";
import { getErrorAsString } from "sagas/ActionExecution/errorUtils";
import { DEFAULT_ERROR_MESSAGE } from "../constants";

/**
 * Plugin types whose failed-run `body` is shown as the error message.
 * For these types the server sets `body` to the execution error message
 * (API actions: the HTTP response body). JS actions do not use this panel.
 * Any other value, including a missing type, shows the generic message.
 */
const PLUGIN_TYPES_WITH_ERROR_DETAILS: ReadonlySet<PluginType> = new Set([
  PluginType.API,
  PluginType.DB,
  PluginType.SAAS,
  PluginType.EXTERNAL_SAAS,
  PluginType.REMOTE,
  PluginType.AI,
  PluginType.INTERNAL,
]);

const isSupportedPluginTypeForErrorDetails = (
  pluginType?: PluginType,
): boolean => {
  return !!pluginType && PLUGIN_TYPES_WITH_ERROR_DETAILS.has(pluginType);
};

/**
 * Retrieves the error message from the action response.
 * Returns a tuple of [errorTitle, errorMessage]
 */
export const getErrorMessageFromActionResponse = (
  actionResponse?: ActionResponse,
  pluginType?: PluginType,
) => {
  if (!actionResponse) {
    return [DEFAULT_ERROR_MESSAGE, DEFAULT_ERROR_MESSAGE];
  }

  const { body, pluginErrorDetails, statusCode } = actionResponse;

  // Determine base error message based on plugin type
  let errorMessage = isSupportedPluginTypeForErrorDetails(pluginType)
    ? body
    : DEFAULT_ERROR_MESSAGE;

  // Override with plugin-specific error details if available
  if (pluginErrorDetails) {
    errorMessage =
      pluginErrorDetails.downstreamErrorMessage ||
      pluginErrorDetails.appsmithErrorMessage;
  }

  // For API plugin types, use status code as the title. Other titles render
  // as text, so a non-string body is serialized.
  const errorTitle =
    pluginType === PluginType.API
      ? statusCode
      : isNil(errorMessage)
        ? errorMessage
        : getErrorAsString(errorMessage);

  return [errorTitle, errorMessage];
};
