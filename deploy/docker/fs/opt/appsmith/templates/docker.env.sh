#!/bin/bash

set -o nounset
MONGO_USER="$1"
DB_PASSWORD="$2"
ENCRYPTION_PASSWORD="$3"
ENCRYPTION_SALT="$4"
REDIS_PASSWORD="${5:-}"

cat <<EOF
# Sentry
APPSMITH_SENTRY_DSN=

# Smart look
APPSMITH_SMART_LOOK_ID=

# Google OAuth
APPSMITH_OAUTH2_GOOGLE_CLIENT_ID=
APPSMITH_OAUTH2_GOOGLE_CLIENT_SECRET=

# Github OAuth
APPSMITH_OAUTH2_GITHUB_CLIENT_ID=
APPSMITH_OAUTH2_GITHUB_CLIENT_SECRET=

# Form Login/Signup
APPSMITH_FORM_LOGIN_DISABLED=
# Read once, when a new instance first starts. Blank: form signup is off and single sign-on signup is on.
# true: both are off. false: both are on. Change it later in Admin settings.
APPSMITH_SIGNUP_DISABLED=

# Segment
APPSMITH_SEGMENT_KEY=

#Client log level (debug | error)
APPSMITH_CLIENT_LOG_LEVEL=

# Email server
APPSMITH_MAIL_ENABLED=
APPSMITH_MAIL_HOST=
APPSMITH_MAIL_PORT=
APPSMITH_MAIL_USERNAME=
APPSMITH_MAIL_PASSWORD=
APPSMITH_MAIL_FROM=
APPSMITH_REPLY_TO=

# Email server feature toggles
# true | false values
APPSMITH_MAIL_SMTP_AUTH=
APPSMITH_MAIL_SMTP_TLS_ENABLED=

# Disable all telemetry
# Note: This only takes effect in self-hosted scenarios.
# Please visit: https://docs.appsmith.com/telemetry to read more about the data collected by Appsmith
# Community Edition also sends the email addresses of instance admins, for security updates.
# To stop only that, set APPSMITH_SHARE_ADMIN_EMAILS=false
APPSMITH_DISABLE_TELEMETRY=false
#APPSMITH_SENTRY_DSN=
#APPSMITH_SENTRY_ENVIRONMENT=

# Google Recaptcha Config
APPSMITH_RECAPTCHA_SITE_KEY=
APPSMITH_RECAPTCHA_SECRET_KEY=
APPSMITH_RECAPTCHA_ENABLED=

APPSMITH_DB_URL=mongodb://$MONGO_USER:$DB_PASSWORD@localhost:27017/appsmith
APPSMITH_POSTGRES_DB_URL=postgresql://appsmith:$DB_PASSWORD@localhost:5432/appsmith
APPSMITH_MONGODB_USER=$MONGO_USER
APPSMITH_MONGODB_PASSWORD=$DB_PASSWORD

APPSMITH_REDIS_URL=redis://:$REDIS_PASSWORD@127.0.0.1:6379
APPSMITH_REDIS_PASSWORD=$REDIS_PASSWORD

# Instead of supplying a full APPSMITH_REDIS_URL, you can point Appsmith at an
# external Redis using its discrete connection components. This is convenient when
# the values come from a secret store such as AWS Secrets Manager (ElastiCache),
# which exposes host/port/password separately. When APPSMITH_REDIS_URL is not set
# but APPSMITH_REDIS_HOST is, the entrypoint composes the URL from these values:
#   APPSMITH_REDIS_HOST=master.redis-prd-appsmith.lbfmiu.euc1.cache.amazonaws.com
#   APPSMITH_REDIS_PORT=6379          # optional, defaults to 6379
#   APPSMITH_REDIS_PASSWORD=<password> # optional; omit for a passwordless Redis
#   APPSMITH_REDIS_TLS=true           # optional; set to use the rediss:// (TLS) scheme
# Set these as container environment variables. The generated APPSMITH_REDIS_URL and
# APPSMITH_REDIS_PASSWORD above are defaults for the embedded Redis and are ignored when
# APPSMITH_REDIS_HOST is set. An APPSMITH_REDIS_URL supplied as container environment
# variable always takes precedence over these.

APPSMITH_ENCRYPTION_PASSWORD=$ENCRYPTION_PASSWORD
APPSMITH_ENCRYPTION_SALT=$ENCRYPTION_SALT

APPSMITH_CUSTOM_DOMAIN=

# APPSMITH_PLUGIN_MAX_RESPONSE_SIZE_MB=5
# MAX PAYLOAD SIZE
# APPSMITH_CODEC_SIZE=

# Set this to a space separated list of addresses that should be allowed to load Appsmith in a frame.
# Example: "https://mydomain.com https://another-trusted-domain.com" will allow embedding on those two domains.
# Default value, if commented or not set, is "'self'", which allows framing only by the Appsmith
# instance itself (same origin) and blocks all cross-origin framing. Use "'none'" to block framing
# entirely, or "*" to allow any origin (not recommended: exposes published apps to clickjacking).
# Each address is a CSP frame-ancestors source: a host with an optional scheme, wildcard label, port,
# and path, or a scheme such as "https:". A value with any other content is ignored, and "'self'" applies.
# https://developer.mozilla.org/en-US/docs/Web/HTTP/Headers/Content-Security-Policy/frame-ancestors
#APPSMITH_ALLOWED_FRAME_ANCESTORS=

APPSMITH_DISABLE_IFRAME_WIDGET_SANDBOX=false

# Comma-separated MongoDB collection names to omit from appsmithctl backup,
# including scheduled backups. Names are case-sensitive.
# A name may be the collection (auditLog) or database.collection (appsmith.auditLog).
# database.collection is used only when that database is the one in APPSMITH_DB_URL.
# APPSMITH_DB_URL must include the database name, for example /appsmith.
# Appsmith does not run without it.
#APPSMITH_BACKUP_EXCLUDE_COLLECTIONS=

EOF
