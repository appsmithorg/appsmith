# CI image for end-to-end tests against a local Appsmith deployment.
# Built and pushed by .github/workflows/build-ci-e2e-image.yml.
# ci-test-playwright.yml runs Playwright from this image.
#
# Playwright packages are installed now. Cypress packages come later.
# Versions are pinned to app/client/package.json and app/client/yarn.lock:
#   Node                24.14.1   (engines.node ^24.14.1; caret excludes Node 25+)
#   @playwright/test    1.64.1
#   playwright          1.64.1
#   playwright-core     1.64.1
#   dotenv              10.0.0
#   @axe-core/playwright 4.11.1
#   axe-core            4.11.2
# Rebuild this image in the same change that bumps any of those.

FROM ubuntu:24.04

ENV DEBIAN_FRONTEND=noninteractive \
    PLAYWRIGHT_BROWSERS_PATH=/ms-playwright \
    PATH=/usr/local/bin:$PATH

RUN printf 'Acquire::Retries "3";\nAcquire::http::Timeout "30";\nAcquire::https::Timeout "30";\n' > /etc/apt/apt.conf.d/80-appsmith-retries \
    && apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates curl xz-utils \
    && rm -rf /var/lib/apt/lists/*

# Official linux-x64 tarball. Checksum from https://nodejs.org/dist/v24.14.1/SHASUMS256.txt
ARG NODE_VERSION=24.14.1
ARG NODE_SHA256=84d38715d449447117d05c3e71acd78daa49d5b1bfa8aacf610303920c3322be
RUN curl --fail --retry 3 --retry-connrefused --connect-timeout 15 --retry-max-time 60 \
        --show-error --silent --location \
        --output /tmp/node.tar.xz \
        "https://nodejs.org/dist/v${NODE_VERSION}/node-v${NODE_VERSION}-linux-x64.tar.xz" \
    && echo "${NODE_SHA256}  /tmp/node.tar.xz" | sha256sum --check \
    && tar -xJf /tmp/node.tar.xz -C /usr/local --strip-components=1 \
    && rm /tmp/node.tar.xz \
    && node --version | grep -qx "v${NODE_VERSION}"

# Packages live at /opt/e2e/node_modules. A job that checks out the repo links
# app/client/node_modules to this directory, because Node resolves imports by
# walking parents of the config file and does not read NODE_PATH for import.
# WORKDIR matters: from /, npm init --prefix writes /package.json.
# Skip the playwright package postinstall, which downloads every browser.
# The next step installs Chromium only.
# @axe-core/playwright peers on playwright-core >= 1.0.0, so npm otherwise
# hoists the newest core. Pin playwright and playwright-core to 1.64.1.
WORKDIR /opt/e2e
RUN npm init --yes \
    && PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1 npm install --save-exact --no-audit --no-fund --fetch-timeout=60000 --fetch-retries=3 \
        @playwright/test@1.64.1 \
        playwright@1.64.1 \
        playwright-core@1.64.1 \
        dotenv@10.0.0 \
        @axe-core/playwright@4.11.1 \
        axe-core@4.11.2 \
    && rm -rf /root/.npm \
    && node -e 'const fs=require("fs"); const want={"@playwright/test":"1.64.1","playwright":"1.64.1","playwright-core":"1.64.1","dotenv":"10.0.0","@axe-core/playwright":"4.11.1","axe-core":"4.11.2"}; for (const [name, version] of Object.entries(want)) { const actual=JSON.parse(fs.readFileSync("node_modules/"+name+"/package.json","utf8")).version; if (actual!==version) { console.error(name+" is "+actual+", expected "+version); process.exit(1);} }'

# Chromium revision must match playwright-core 1.64.1. --with-deps installs the OS libraries.
# No shell variables here. The Dockerfile lexer expands $ before /bin/sh runs.
RUN timeout 1500 /opt/e2e/node_modules/.bin/playwright install chromium --with-deps \
    && /opt/e2e/node_modules/.bin/playwright install --dry-run chromium > /tmp/pw-dry-run.txt \
    && node -e 'const fs=require("fs"); const text=fs.readFileSync("/tmp/pw-dry-run.txt","utf8"); const dirs=[]; for (const line of text.split("\n")) { const match=line.match(/Install location:\s+(\S+)/); if (match && match[1] !== "<system>") dirs.push(match[1]); } if (!dirs.length) { console.error(text); process.exit(1); } for (const dir of dirs) { if (!fs.existsSync(dir)) { console.error("missing " + dir); console.error(text); process.exit(1); } }' \
    && rm -rf /var/lib/apt/lists/* /tmp/pw-dry-run.txt
