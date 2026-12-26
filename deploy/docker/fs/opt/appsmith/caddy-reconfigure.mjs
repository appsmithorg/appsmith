import * as fs from "fs"
import {dirname} from "path"
import {spawnSync} from "child_process"
import {X509Certificate} from "crypto"

// The custom domain is expected to only have the domain. So if it has a protocol, we ignore the whole value.
// This was the effective behaviour before Caddy.
const CUSTOM_DOMAIN = (process.env.APPSMITH_CUSTOM_DOMAIN || "").replace(/^https?:\/\/.+$/, "")
const CaddyfilePath = process.env.TMP + "/Caddyfile"
const CaddyAdminSocketPath = process.env.TMP + "/caddy.sock"
const AppsmithCaddy = process.env._APPSMITH_CADDY
// Destination for Caddy's access logs. Defaults to stdout for compatibility;
// set `file /proc/1/fd/1` under supervisord to bypass its stdout prefix.
const caddyLogOutput = (process.env.APPSMITH_CADDY_LOG_OUTPUT || "").trim() || "stdout"

// Rate limit environment.
const isRateLimitingEnabled = process.env.APPSMITH_RATE_LIMIT !== "disabled"
const RATE_LIMIT = parseInt(process.env.APPSMITH_RATE_LIMIT || 100, 10)
// Hashed bundle assets under /static/ get their own zone at ten times the base limit.
const STATIC_RATE_LIMIT = RATE_LIMIT * 10

// Matches a `token` query key and its value in a URL that a header holds. Each
// letter of the key may be percent-encoded, as in `%74oken`.
const tokenInUrlPattern =
  "(?i)([?&;](?:t|%74)(?:o|%6f)(?:k|%6b)(?:e|%65)(?:n|%6e)=)[^&#;]*"

// Which upstream proxy IPs Caddy may trust for X-Forwarded-* / Forwarded headers.
// Default: private ranges only (covers same-VPC / in-cluster load balancers).
// Operators behind a public edge proxy (Cloudflare, ALB, etc.) set
// APPSMITH_TRUSTED_PROXIES to that proxy's egress CIDR(s). Never default to
// 0.0.0.0/0: trusting every source IP lets any direct client spoof its apparent
// address via X-Forwarded-For and bypass IP-based rate limiting (GHSA-qrgm-h8c4-jjf7).
const trustedProxies = (process.env.APPSMITH_TRUSTED_PROXIES || "private_ranges").trim()

let certLocation = null
if (CUSTOM_DOMAIN !== "") {
  try {
    fs.accessSync("/appsmith-stacks/ssl/fullchain.pem", fs.constants.R_OK)
    certLocation = "/appsmith-stacks/ssl"
  } catch {
    // no custom certs, see if old certbot certs are there.
    const letsEncryptCertLocation = "/appsmith-stacks/letsencrypt/live/" + CUSTOM_DOMAIN
    const fullChainPath = letsEncryptCertLocation + `/fullchain.pem`
    try {
      fs.accessSync(fullChainPath, fs.constants.R_OK)
      console.log("Old Let's Encrypt cert file exists, now checking if it's expired.")
      if (!isCertExpired(fullChainPath)) {
        certLocation = letsEncryptCertLocation
      }
    } catch {
      // no certs there either, ignore.
    }
  }

}

// One CSP frame-ancestors source expression: the wildcard, a scheme source, or
// a host source with an optional scheme, wildcard label, port, and path.
const FRAME_ANCESTORS_SOURCE =
  /^(?:\*|[A-Za-z][A-Za-z0-9+.-]*:|(?:[A-Za-z][A-Za-z0-9+.-]*:\/\/)?(?:\*|(?:\*\.)?[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)*\.?)(?::(?:[0-9]+|\*))?(?:\/[A-Za-z0-9._~%+:@=&\/-]*)?)$/

// Returns the value as a space-separated list of CSP frame-ancestors source
// expressions. Returns "" when the value is blank, and null when any part of
// it is not a source expression. EnvManagerCEImpl applies the same rules when
// an administrator saves the setting.
function normalizeFrameAncestors(value) {
  const text = value || ""
  // A source expression holds printable ASCII only. This check covers the
  // whole value, including line breaks and other control characters.
  if (/[^\x20-\x7E]/.test(text)) {
    return null
  }
  const tokens = text.split(" ").filter((token) => token !== "")
  if (tokens.length === 1 && tokens[0].toLowerCase() === "'none'") {
    return "'none'"
  }
  const sources = []
  for (const token of tokens) {
    if (token.toLowerCase() === "'self'") {
      sources.push("'self'")
    } else if (FRAME_ANCESTORS_SOURCE.test(token)) {
      sources.push(token)
    } else {
      return null
    }
  }
  return sources.join(" ")
}

let configuredFrameAncestors = normalizeFrameAncestors(process.env.APPSMITH_ALLOWED_FRAME_ANCESTORS)
if (configuredFrameAncestors === null) {
  console.warn("APPSMITH_ALLOWED_FRAME_ANCESTORS is not a list of CSP frame-ancestors sources. Using 'self'.")
  configuredFrameAncestors = ""
}

const frameAncestorsPolicy = configuredFrameAncestors || "'self'"

const parts = []

parts.push(`
{
  # Local socket so control scripts can drive caddy reload; not reachable over TCP.
  admin unix/${CaddyAdminSocketPath}
  persist_config off
  acme_ca_root /etc/ssl/certs/ca-certificates.crt
  servers {
    protocols h1 h2 h3
    trusted_proxies static ${trustedProxies}
  }
  ${isRateLimitingEnabled ? "order rate_limit before basicauth" : ""}
}

# Prometheus metrics on the port the Helm chart targets. This is the only thing
# exposed on :2019 — every path returns the metrics body.
:2019 {
  metrics
}

(file_server) {
  file_server {
    # temporarily disabling precompressed files to deal with with https://github.com/appsmithorg/appsmith/issues/41313
    # uncomment the next line and remove this one when Caddy 2.10.3+ is released.
    # precompressed br gzip
    disable_canonical_uris
  }
}

(reverse_proxy) {
  reverse_proxy {
    to 127.0.0.1:{args[0]}
    header_up -Forwarded
    header_up X-Appsmith-Request-Id {http.request.uuid}
  }
}

(all-config) {
  log {
    output ${caddyLogOutput}
    # A link to set a password carries a one-time token in its query. Hide the
    # value of every \`token\` query key so the access log never holds the token:
    # - in the request URL,
    # - in the Referer header,
    # - in the headers that a proxy in front of Appsmith uses to pass on the
    #   original URL. Caddy has no wildcard for header names, so each is listed.
    # - in the Location header of a response.
    # In a header the key is matched as text, so each letter of \`token\` may also be
    # percent-encoded.
    format filter {
      wrap json
      fields {
        request>uri query {
          replace token REDACTED
        }
        request>headers>Referer regexp "${tokenInUrlPattern}" "\${1}REDACTED"
        request>headers>X-Original-Url regexp "${tokenInUrlPattern}" "\${1}REDACTED"
        request>headers>X-Original-Uri regexp "${tokenInUrlPattern}" "\${1}REDACTED"
        request>headers>X-Forwarded-Uri regexp "${tokenInUrlPattern}" "\${1}REDACTED"
        request>headers>X-Rewrite-Url regexp "${tokenInUrlPattern}" "\${1}REDACTED"
        resp_headers>Location regexp "${tokenInUrlPattern}" "\${1}REDACTED"
      }
    }
  }

  # skip logs for health check
  log_skip /api/v1/health

  # skip logs for sourcemap files
  @source-map-files {
    path_regexp ^.*\.(js|css)\.map$
  }
  log_skip @source-map-files

  # On-the-fly compression, honoring the client's Accept-Encoding header.
  encode zstd gzip

  # The internal request ID header should never be accepted from an incoming request.
  request_header -X-Appsmith-Request-Id

  # A shared internal value used to validate requests from registered MCP servers.
  # MCP servers must include this value in the X-Appsmith-Internal-Marker header when
  # calling Appsmith services. The value should be a cryptographically random, opaque token generated by Appsmith.
  request_header -X-Appsmith-Mcp-Internal

  # Ref: https://stackoverflow.com/a/38191078/151048
  # We're only accepting v4 UUIDs today, in order to not make it too lax unless needed.
  @valid-request-id expression {header.X-Request-Id}.matches("(?i)^[0-9A-F]{8}-[0-9A-F]{4}-[4][0-9A-F]{3}-[89AB][0-9A-F]{3}-[0-9A-F]{12}$")
  header @valid-request-id X-Request-Id {header.X-Request-Id}
  @invalid-request-id expression !{header.X-Request-Id}.matches("(?i)^[0-9A-F]{8}-[0-9A-F]{4}-[4][0-9A-F]{3}-[89AB][0-9A-F]{3}-[0-9A-F]{12}$")
  header @invalid-request-id X-Request-Id invalid_request_id
  request_header @invalid-request-id X-Request-Id invalid_request_id

  # SVG assets come from /api/* with their own sandbox CSP, so there Caddy adds its policy.
  # A plain set would replace the server's CSP. Other paths, such as /auth/* for Keycloak,
  # keep one CSP: the ">" prefix sets the value after the upstream response and replaces it.
  @api path /api/*
  @notApi not path /api/*
  header @api +Content-Security-Policy "frame-ancestors ${frameAncestorsPolicy}"
  header @notApi >Content-Security-Policy "frame-ancestors ${frameAncestorsPolicy}"

  header {
    -Server
    X-Content-Type-Options "nosniff"
    X-Appsmith-Request-Id {http.request.uuid}
  }

  header /static/* {
    Cache-Control "public, max-age=31536000, immutable"
  }

  request_body {
    max_size ${process.env.APPSMITH_CODEC_SIZE || 150}MB
  }

  # The backend serves /internal/* only to callers inside the container, such
  # as RTS and appsmithctl. A public request to /internal/* gets a 404 here and
  # never reaches the backend. Keep this the first handle block. Caddy tries
  # handle blocks with one path by longest path first, and the other handle
  # blocks in file order. So this block wins over a later proxy rule, unless
  # that rule names a longer path under /internal/.
  handle /internal/* {
    error 404
  }

  # MCP endpoints
  handle /mcp {
    import reverse_proxy ${process.env.APPSMITH_MCP_PORT || 8092}
  }

  handle /mcp/health {
    rewrite * /health
    import reverse_proxy ${process.env.APPSMITH_MCP_PORT || 8092}
  }

  handle {
    root * {$WWW_PATH}
    try_files /loading.html /index.html
    import file_server
  }

  root * /opt/appsmith/editor
  @file file
  handle @file {
    import file_server
  }

  handle /static/* {
    error 404
  }

  handle /info {
    root * /opt/appsmith
    rewrite * /info.json
    import file_server
  }

  @backend path /api/* /oauth2/* /login/*
  handle @backend {
    import reverse_proxy 8080
  }

  handle /rts/* {
    import reverse_proxy 8091
  }

  ${isRateLimitingEnabled ? `rate_limit {
    zone dynamic_zone {
      # Everything except hashed bundle assets: /api/*, /oauth2/*, /login/*,
      # /rts/*, and the SPA shell.
      match {
        not path /static/*
      }
      # Key the rate limit on Caddy's trusted-resolved client IP. The client_ip
      # placeholder honors trusted_proxies: behind a trusted (private) load
      # balancer it is the real per-client address, and from an untrusted direct
      # client it is the TCP peer, which cannot be spoofed. It must NOT be derived
      # from raw client-controlled headers (X-Forwarded-For / Forwarded) — doing so
      # lets an attacker mint a fresh bucket per request and bypass the limit
      # entirely (GHSA-qrgm-h8c4-jjf7).
      key {client_ip}
      events ${RATE_LIMIT}
      window 1s
    }
    zone static_zone {
      # Hashed, immutable bundle assets under /static/ are served from disk by
      # file_server and never reach the Java or RTS backends. A cold editor
      # load fetches well over a hundred of them within one second, so they
      # are counted separately at ten times the base limit.
      match {
        path /static/*
      }
      key {client_ip}
      events ${STATIC_RATE_LIMIT}
      window 1s
    }
  }`: ""}

  handle_errors {
    respond "{err.status_code} {err.status_text}" {err.status_code}
    header {
      # Remove the Server header from the response.
      -Server
      # Remove Cache-Control header from the response.
      -Cache-Control
    }
  }
}

# We bind to http on 80, so that localhost requests don't get redirected to https.
:${process.env.PORT || 80} {
  import all-config
}
`)

if (CUSTOM_DOMAIN !== "") {
  if (certLocation) {
    // There's a custom certificate, don't bind to any exact domain.
    parts.push(`
    https:// {
      import all-config
      tls ${certLocation}/fullchain.pem ${certLocation}/privkey.pem
    }
    `)

  } else {
    // No custom certificate, bind to the custom domain explicitly, so Caddy can auto-provision the cert.
    parts.push(`
    https://${CUSTOM_DOMAIN} {
      import all-config
    }
    `)

  }

  // We have to own the http-to-https redirect, since we need to remove the `Server` header from the response.
  parts.push(`
  http://${CUSTOM_DOMAIN} {
    redir https://{host}{uri}
    header -Server
    header Connection close
  }
  `)
}

if (!process.argv.includes("--no-finalize-index-html")) {
  finalizeHtmlFiles()
}

fs.mkdirSync(dirname(CaddyfilePath), { recursive: true })
fs.writeFileSync(CaddyfilePath, parts.join("\n"))
spawnSync(AppsmithCaddy, ["fmt", "--overwrite", CaddyfilePath])
spawnSync(AppsmithCaddy, ["reload", "--config", CaddyfilePath])

function finalizeHtmlFiles() {
  let info = null;
  try {
    info = JSON.parse(fs.readFileSync("/opt/appsmith/info.json", "utf8"))
  } catch(e) {
    // info will be empty, that's okay.
    console.error("Error reading info.json", e.message)
  }

  const extraEnv = {
    APPSMITH_VERSION_ID: info?.version ?? "",
    APPSMITH_VERSION_SHA: info?.commitSha ?? "",
    APPSMITH_VERSION_RELEASE_DATE: info?.imageBuiltAt ?? "",
    APPSMITH_HOSTNAME: process.env.HOSTNAME ?? "appsmith-0",
    APPSMITH_DEFAULT_HTML_LANG: process.env.APPSMITH_DEFAULT_HTML_LANG || "en",
  }

  for (const file of ["index.html", "404.html"]) {
    const content = fs.readFileSync("/opt/appsmith/editor/" + file, "utf8").replaceAll(
      /\{\{env\s+"(APPSMITH_[A-Z0-9_]+)"}}/g,
      (_, name) => (process.env[name] || extraEnv[name] || "")
    )

    fs.writeFileSync(process.env.WWW_PATH + "/" + file, content)
  }
}

function isCertExpired(path) {
  const cert = new X509Certificate(fs.readFileSync(path, "utf-8"))
  console.log(path, cert)
  return new Date(cert.validTo) < new Date()
}
