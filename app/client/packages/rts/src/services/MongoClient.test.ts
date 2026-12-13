import { afterEach, beforeEach, describe, expect, test } from "@jest/globals";
import type { MongoClient } from "mongodb";

import { createMongoClient } from "./MongoClient";

type AwsProvider = () => Promise<Record<string, string>>;

const AWS_ENV = [
  "AWS_ACCESS_KEY_ID",
  "AWS_SECRET_ACCESS_KEY",
  "AWS_SESSION_TOKEN",
] as const;

function awsProvider(client: MongoClient): AwsProvider | undefined {
  return client.options.credentials?.mechanismProperties
    .AWS_CREDENTIAL_PROVIDER as unknown as AwsProvider | undefined;
}

describe("createMongoClient", () => {
  let client: MongoClient | undefined;
  const savedEnv: Record<string, string | undefined> = {};

  beforeEach(() => {
    for (const name of AWS_ENV) {
      savedEnv[name] = process.env[name];
      delete process.env[name];
    }
  });

  afterEach(async () => {
    await client?.close();
    client = undefined;

    for (const name of AWS_ENV) {
      if (savedEnv[name] === undefined) {
        delete process.env[name];
      } else {
        process.env[name] = savedEnv[name];
      }
    }
  });

  test("passes a URL without MONGODB-AWS to the driver unchanged", () => {
    client = createMongoClient(
      "mongodb://appsmith:p%40ss@localhost:27017/appsmith?authSource=admin",
      { serverSelectionTimeoutMS: 1234 },
    );

    expect(client.options.credentials?.username).toBe("appsmith");
    expect(client.options.credentials?.password).toBe("p@ss");
    expect(client.options.serverSelectionTimeoutMS).toBe(1234);
  });

  test("leaves a MONGODB-AWS URL without a key to the AWS SDK", () => {
    client = createMongoClient(
      "mongodb://localhost:27017/appsmith?authMechanism=MONGODB-AWS&authSource=%24external",
    );

    const properties = client.options.credentials?.mechanismProperties;

    expect(client.options.credentials?.mechanism).toBe("MONGODB-AWS");
    expect(properties?.AWS_CREDENTIAL_PROVIDER).toBeUndefined();
  });

  test("moves the access key, secret and session token from a MONGODB-AWS URL into a credential provider", async () => {
    client = createMongoClient(
      "mongodb://AKIAEXAMPLE:se%2Fcr%2Bet@localhost:27017/appsmith" +
        "?authMechanism=MONGODB-AWS&authSource=%24external" +
        "&authMechanismProperties=AWS_SESSION_TOKEN:to%2Bken",
      { serverSelectionTimeoutMS: 1234 },
    );

    const credentials = client.options.credentials;
    const provider = credentials?.mechanismProperties
      .AWS_CREDENTIAL_PROVIDER as unknown as AwsProvider | undefined;

    expect(credentials?.mechanism).toBe("MONGODB-AWS");
    expect(credentials?.username).toBe("");
    expect(credentials?.password).toBe("");
    expect(credentials?.mechanismProperties.AWS_SESSION_TOKEN).toBeUndefined();
    expect(client.options.serverSelectionTimeoutMS).toBe(1234);
    await expect(provider?.()).resolves.toEqual({
      accessKeyId: "AKIAEXAMPLE",
      secretAccessKey: "se/cr+et",
      sessionToken: "to+ken",
    });
  });

  test("omits the session token when the MONGODB-AWS URL has none", async () => {
    client = createMongoClient(
      "mongodb://AKIAEXAMPLE:secret@localhost:27017/appsmith?authMechanism=MONGODB-AWS",
    );

    const provider = client.options.credentials?.mechanismProperties
      .AWS_CREDENTIAL_PROVIDER as unknown as AwsProvider | undefined;

    await expect(provider?.()).resolves.toEqual({
      accessKeyId: "AKIAEXAMPLE",
      secretAccessKey: "secret",
    });
  });

  test("matches the option names in a MONGODB-AWS URL case-insensitively, as the driver does", async () => {
    client = createMongoClient(
      "mongodb://AKIAEXAMPLE:secret@localhost:27017/appsmith" +
        "?authmechanism=mongodb-aws&AUTHMECHANISMPROPERTIES=AWS_SESSION_TOKEN:token",
    );

    const credentials = client.options.credentials;
    const provider = credentials?.mechanismProperties
      .AWS_CREDENTIAL_PROVIDER as unknown as AwsProvider | undefined;

    expect(credentials?.mechanism).toBe("MONGODB-AWS");
    expect(credentials?.username).toBe("");
    await expect(provider?.()).resolves.toEqual({
      accessKeyId: "AKIAEXAMPLE",
      secretAccessKey: "secret",
      sessionToken: "token",
    });
  });

  describe("fills missing MONGODB-AWS fields from the environment, as driver 6 did", () => {
    test("a URL session token with the key and secret in the environment", async () => {
      process.env.AWS_ACCESS_KEY_ID = "ENVKEY";
      process.env.AWS_SECRET_ACCESS_KEY = "envsecret";

      client = createMongoClient(
        "mongodb://localhost:27017/appsmith?authMechanism=MONGODB-AWS" +
          "&authMechanismProperties=AWS_SESSION_TOKEN:urltoken",
      );

      expect(
        client.options.credentials?.mechanismProperties.AWS_SESSION_TOKEN,
      ).toBeUndefined();
      await expect(awsProvider(client)?.()).resolves.toEqual({
        accessKeyId: "ENVKEY",
        secretAccessKey: "envsecret",
        sessionToken: "urltoken",
      });
    });

    test("a URL key and secret with the session token in the environment", async () => {
      process.env.AWS_SESSION_TOKEN = "envtoken";

      client = createMongoClient(
        "mongodb://AKIAEXAMPLE:secret@localhost:27017/appsmith?authMechanism=MONGODB-AWS",
      );

      await expect(awsProvider(client)?.()).resolves.toEqual({
        accessKeyId: "AKIAEXAMPLE",
        secretAccessKey: "secret",
        sessionToken: "envtoken",
      });
    });

    test("a URL key with the secret in the environment", async () => {
      process.env.AWS_SECRET_ACCESS_KEY = "envsecret";

      client = createMongoClient(
        "mongodb://AKIAEXAMPLE@localhost:27017/appsmith?authMechanism=MONGODB-AWS",
      );

      await expect(awsProvider(client)?.()).resolves.toEqual({
        accessKeyId: "AKIAEXAMPLE",
        secretAccessKey: "envsecret",
      });
    });

    test("URL values win over the environment", async () => {
      process.env.AWS_ACCESS_KEY_ID = "ENVKEY";
      process.env.AWS_SECRET_ACCESS_KEY = "envsecret";
      process.env.AWS_SESSION_TOKEN = "envtoken";

      client = createMongoClient(
        "mongodb://AKIAEXAMPLE:secret@localhost:27017/appsmith?authMechanism=MONGODB-AWS" +
          "&authMechanismProperties=AWS_SESSION_TOKEN:urltoken",
      );

      await expect(awsProvider(client)?.()).resolves.toEqual({
        accessKeyId: "AKIAEXAMPLE",
        secretAccessKey: "secret",
        sessionToken: "urltoken",
      });
    });

    test("a URL session token with no key anywhere goes to the AWS SDK without the token", () => {
      client = createMongoClient(
        "mongodb://localhost:27017/appsmith?authMechanism=MONGODB-AWS" +
          "&authMechanismProperties=AWS_SESSION_TOKEN:urltoken",
      );

      const properties = client.options.credentials?.mechanismProperties;

      expect(client.options.credentials?.mechanism).toBe("MONGODB-AWS");
      expect(properties?.AWS_SESSION_TOKEN).toBeUndefined();
      expect(properties?.AWS_CREDENTIAL_PROVIDER).toBeUndefined();
    });
  });

  test("the bundled driver can load the AWS SDK that MONGODB-AWS needs", () => {
    // Driver 7 throws for every MONGODB-AWS login when
    // @aws-sdk/credential-providers is not installed.
    // eslint-disable-next-line @typescript-eslint/no-var-requires
    const { getAwsCredentialProvider } = require("mongodb/lib/deps");

    expect(getAwsCredentialProvider()).not.toHaveProperty("kModuleError");
  });
});
