import { MongoClient, type MongoClientOptions } from "mongodb";
import { ConnectionString } from "mongodb-connection-string-url";

const AWS_MECHANISM = "MONGODB-AWS";
const SESSION_TOKEN_PROPERTY = "AWS_SESSION_TOKEN";

/**
 * Builds a MongoClient for an Appsmith database URL.
 *
 * Driver 6 accepted a MONGODB-AWS URL that carries the AWS access key as the
 * user name, the secret key as the password, or an AWS_SESSION_TOKEN in
 * authMechanismProperties. It filled each missing field from the
 * AWS_ACCESS_KEY_ID, AWS_SECRET_ACCESS_KEY and AWS_SESSION_TOKEN environment
 * variables. Driver 7 throws MongoAPIError for such a URL. This factory takes
 * those values out of the URL, merges them with the environment the way
 * driver 6 did, and passes them as an AWS_CREDENTIAL_PROVIDER, so a URL that
 * worked before keeps working. Every other URL goes to the driver unchanged.
 * Does not connect.
 */
export function createMongoClient(
  uri: string,
  options: MongoClientOptions = {},
): MongoClient {
  const awsUrl = extractAwsCredentials(uri);

  if (!awsUrl) {
    return new MongoClient(uri, options);
  }

  const { credentials, uriWithoutCredentials } = awsUrl;

  if (!credentials) {
    // No access key from the URL or the environment. Driver 6 then fetched
    // temporary credentials and ignored a URL session token; the AWS SDK's
    // default chain does that in driver 7.
    return new MongoClient(uriWithoutCredentials, options);
  }

  return new MongoClient(uriWithoutCredentials, {
    ...options,
    authMechanismProperties: {
      ...options.authMechanismProperties,
      AWS_CREDENTIAL_PROVIDER: async () => credentials,
    },
  });
}

interface AwsCredentials {
  accessKeyId: string;
  secretAccessKey: string;
  sessionToken?: string;
}

function extractAwsCredentials(uri: string): {
  credentials: AwsCredentials | null;
  uriWithoutCredentials: string;
} | null {
  let cs: ConnectionString;

  try {
    cs = new ConnectionString(uri);
  } catch {
    // Let the driver report the malformed URL, as it did before.
    return null;
  }

  const params = cs.searchParams;

  if (params.get("authMechanism")?.toUpperCase() !== AWS_MECHANISM) {
    return null;
  }

  const urlKey = decodeURIComponent(cs.username);
  const urlSecret = decodeURIComponent(cs.password);
  const urlToken = takeSessionToken(params);

  if (!urlKey && !urlSecret && urlToken === undefined) {
    // Nothing in the URL that driver 7 rejects: the AWS SDK finds credentials.
    return null;
  }

  cs.username = "";
  cs.password = "";

  const uriWithoutCredentials = cs.toString();
  const accessKeyId = urlKey || process.env.AWS_ACCESS_KEY_ID || "";

  if (!accessKeyId) {
    return { credentials: null, uriWithoutCredentials };
  }

  const credentials: AwsCredentials = {
    accessKeyId,
    secretAccessKey: urlSecret || process.env.AWS_SECRET_ACCESS_KEY || "",
  };
  const sessionToken = urlToken ?? process.env.AWS_SESSION_TOKEN;

  if (sessionToken !== undefined) {
    credentials.sessionToken = sessionToken;
  }

  return { credentials, uriWithoutCredentials };
}

/** Removes AWS_SESSION_TOKEN from authMechanismProperties and returns it. */
function takeSessionToken(params: ConnectionString["searchParams"]) {
  const properties = params.get("authMechanismProperties");

  if (!properties) {
    return undefined;
  }

  let token: string | undefined;
  const kept: string[] = [];

  for (const property of properties.split(",")) {
    const separator = property.indexOf(":");
    const key = separator === -1 ? property : property.slice(0, separator);

    if (key === SESSION_TOKEN_PROPERTY) {
      token = property.slice(separator + 1);
    } else {
      kept.push(property);
    }
  }

  if (token === undefined) {
    return undefined;
  }

  if (kept.length > 0) {
    params.set("authMechanismProperties", kept.join(","));
  } else {
    params.delete("authMechanismProperties");
  }

  return token;
}
