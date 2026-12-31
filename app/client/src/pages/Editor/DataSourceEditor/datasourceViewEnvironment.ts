import type { DefaultRootState } from "react-redux";
import { getPlugin } from "ee/selectors/entitiesSelector";
import { DB_NOT_SUPPORTED } from "ee/utils/Environments";
import type { PluginType } from "entities/Plugin";
import { getDefaultEnvId } from "ee/api/ApiUtils";
import { getCurrentEnvironmentId } from "ee/selectors/environmentSelectors";
import { isMultipleEnvEnabled } from "ee/utils/planHelpers";
import { selectFeatureFlags } from "ee/selectors/featureFlagsSelectors";

/**
 * Whether the datasource view mode shows one storage per environment for this
 * plugin.
 */
export const isDatasourceEnvEnabled = (
  state: DefaultRootState,
  pluginId: string,
): boolean => {
  const pluginType = getPlugin(state, pluginId)?.type;

  return DB_NOT_SUPPORTED.includes(pluginType as PluginType)
    ? false
    : !!isMultipleEnvEnabled(selectFeatureFlags(state));
};

/**
 * The environment the datasource view mode treats as active: the current
 * environment when the plugin supports environments, otherwise the default one.
 */
export const getDatasourceViewEnvironmentId = (
  state: DefaultRootState,
  pluginId: string,
): string =>
  isDatasourceEnvEnabled(state, pluginId)
    ? getCurrentEnvironmentId(state)
    : getDefaultEnvId();
