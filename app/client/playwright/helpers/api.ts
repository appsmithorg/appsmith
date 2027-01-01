import type { APIRequestContext } from "@playwright/test";
import { API } from "../constants/api-routes";

export interface WorkspaceInfo {
  id: string;
  name: string;
}

export interface AppInfo {
  id: string;
  name: string;
  slug: string;
  url: string;
}

export async function createWorkspace(
  api: APIRequestContext,
  name: string,
): Promise<WorkspaceInfo> {
  const response = await api.post(API.workspaces, { data: { name } });

  if (!response.ok()) {
    throw new Error(
      `Failed to create workspace "${name}": ${response.status()} ${await response.text()}`,
    );
  }

  const body = await response.json();
  return {
    id: body.data.id,
    name: body.data.name,
  };
}

export async function deleteWorkspace(
  api: APIRequestContext,
  workspaceId: string,
): Promise<void> {
  const response = await api.delete(`${API.workspaces}/${workspaceId}`);

  if (!response.ok()) {
    throw new Error(
      `Failed to delete workspace "${workspaceId}": ${response.status()}`,
    );
  }
}

export async function createApp(
  api: APIRequestContext,
  workspaceId: string,
  name: string,
): Promise<AppInfo> {
  const response = await api.post(API.applications, {
    data: { name, workspaceId },
  });

  if (!response.ok()) {
    throw new Error(
      `Failed to create app "${name}": ${response.status()} ${await response.text()}`,
    );
  }

  const body = await response.json();
  const app = body.data;

  return {
    id: app.id,
    name: app.name,
    slug: app.slug,
    url: `/app/${app.slug}/${app.id}`,
  };
}

export interface PageInfo {
  /** The id that API requests take. */
  id: string;
  /** The id used in the URL of the page. */
  urlId: string;
}

export interface JSObjectInfo {
  id: string;
  /** The id used in the URL of the JS object. */
  urlId: string;
}

export interface JSObjectSpec {
  name: string;
  body: string;
  workspaceId: string;
  appId: string;
  /** The id of the page that API requests take. */
  pageId: string;
}

/** Returns the first page of an app. A new app has one page. */
export async function getFirstPage(
  api: APIRequestContext,
  appId: string,
): Promise<PageInfo> {
  const response = await api.get(`${API.pages}/application/${appId}`);

  if (!response.ok()) {
    throw new Error(
      `Failed to fetch the pages of app "${appId}": ${response.status()} ${await response.text()}`,
    );
  }

  const body = await response.json();
  const firstPage = body.data?.pages?.[0];

  if (!firstPage) {
    throw new Error(`App "${appId}" has no pages`);
  }

  return { id: firstPage.id, urlId: firstPage.baseId || firstPage.id };
}

/** Returns the id of the plugin with this package name, such as "js-plugin". */
export async function getPluginId(
  api: APIRequestContext,
  workspaceId: string,
  packageName: string,
): Promise<string> {
  const response = await api.get(`${API.plugins}?workspaceId=${workspaceId}`);

  if (!response.ok()) {
    throw new Error(`Failed to list plugins: ${response.status()}`);
  }

  const plugins: { id: string; packageName: string }[] =
    (await response.json()).data || [];
  const plugin = plugins.find((item) => item.packageName === packageName);

  if (!plugin) {
    throw new Error(
      `Workspace "${workspaceId}" has no plugin "${packageName}"`,
    );
  }

  return plugin.id;
}

/**
 * Creates a JS object with this code on a page.
 * The server stores the code as given. It lists no functions until the code
 * is saved from the editor.
 */
export async function createJSObject(
  api: APIRequestContext,
  spec: JSObjectSpec,
): Promise<JSObjectInfo> {
  const pluginId = await getPluginId(api, spec.workspaceId, "js-plugin");
  const response = await api.post(API.jsCollections, {
    data: {
      name: spec.name,
      body: spec.body,
      workspaceId: spec.workspaceId,
      applicationId: spec.appId,
      pageId: spec.pageId,
      pluginId,
      pluginType: "JS",
      actions: [],
      variables: [],
    },
  });

  if (!response.ok()) {
    throw new Error(
      `Failed to create JS object "${spec.name}": ${response.status()} ${await response.text()}`,
    );
  }

  const created = (await response.json()).data;

  return { id: created.id, urlId: created.baseId || created.id };
}

export async function deleteApp(
  api: APIRequestContext,
  appId: string,
): Promise<void> {
  const response = await api.delete(`${API.applications}/${appId}`);

  if (!response.ok()) {
    throw new Error(`Failed to delete app "${appId}": ${response.status()}`);
  }
}

export async function deleteGitDeployKey(
  api: APIRequestContext,
  repoName: string,
  keyId: string,
): Promise<void> {
  const response = await api.delete(`${API.gitDeployKey}/${repoName}/${keyId}`);

  if (!response.ok()) {
    throw new Error(
      `Failed to delete deploy key "${keyId}": ${response.status()}`,
    );
  }
}
