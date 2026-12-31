import React from "react";
import { useSelector } from "react-redux";
import type { DefaultRootState } from "react-redux";
import styled from "styled-components";
import { Callout } from "@appsmith/ads";
import type { Datasource } from "entities/Datasource";
import {
  DATASOURCE_CONFIGURATION_INVALID,
  createMessage,
} from "ee/constants/messages";
import { getDatasourceViewEnvironmentId } from "./datasourceViewEnvironment";

const CalloutWrapper = styled.div`
  width: 100%;
  margin-bottom: var(--ads-v2-spaces-4);
`;

const InvalidsList = styled.ul`
  margin: var(--ads-v2-spaces-2) 0 0;
  padding-left: var(--ads-v2-spaces-6);
  list-style: disc;
`;

interface Props {
  datasource: Datasource;
}

/**
 * Shows the server's validation errors for the datasource storage of the
 * environment that `getDatasourceViewEnvironmentId` returns. Renders nothing
 * when that storage has no validation errors.
 */
function DatasourceInvalidsCallout({ datasource }: Props) {
  const environmentId = useSelector((state: DefaultRootState) =>
    getDatasourceViewEnvironmentId(state, datasource.pluginId),
  );
  const invalids =
    datasource.datasourceStorages?.[environmentId]?.invalids ?? [];

  if (invalids.length === 0) return null;

  return (
    <CalloutWrapper data-testid="t--datasource-invalids-callout">
      <Callout kind="error">
        {createMessage(DATASOURCE_CONFIGURATION_INVALID)}
        <InvalidsList>
          {invalids.map((invalid, index) => (
            <li key={`${index}-${invalid}`}>{invalid}</li>
          ))}
        </InvalidsList>
      </Callout>
    </CalloutWrapper>
  );
}

export default DatasourceInvalidsCallout;
