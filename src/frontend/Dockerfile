# Frontend image: Angular PWA served as static files by nginx.
#
# Pattern: MULTI-STAGE BUILD.
# Analogy: a print shop. The printing press (Node + Angular CLI, ~1 GB with node_modules) is only
# needed to print the menu once. The restaurant (the VM) only needs the printed menu and a waiter.
# Stage 1 is the press, stage 2 is the waiter; only stage 2 ships, so the final image is a few tens
# of MB instead of a gigabyte. That matters on the small always-on host (T119 gives `web` ~32m RAM).
#
# Pattern: BUILD ONCE, DEPLOY MANY. Nothing here is specific to one server. CI (T122) tags the image
# with the commit SHA and picks the target platform (--platform). This file hardcodes no platform.
#
# Pattern: BUILD-TIME CONFIGURATION (twelve-factor applied to a static site). A browser app cannot
# read server env vars at runtime, so the API base ("/api") is baked in by the `cloud` build
# configuration in angular.json (esbuild `define`). Nothing is read at runtime: no envsubst, no
# config.json fetch.
#
# Why the `cloud` configuration is modeled on `tunnel-prod` and not `production`: `production`
# enforces size budgets (initial bundle error at 1 MB) which the maplibre-gl map work is likely to
# exceed. `tunnel-prod` has the same optimization, hashing and service worker without budgets, so
# `cloud` copies that shape and changes only API_BASE_URL.

# ---- Stage 1: build ---------------------------------------------------------------------------
# $BUILDPLATFORM: the Node build runs natively on the CI machine even when the target image is
# another CPU architecture. That is safe because its output (HTML/JS/CSS) is architecture-neutral.
# Node 22 is supported by Angular 19 (^18.19.1 || ^20.11.1 || >=22.0.0) and matches local dev.
FROM --platform=$BUILDPLATFORM node:22-alpine AS build
WORKDIR /app

# Copy only the dependency manifests first so Docker's layer cache can skip `npm ci` when only
# source files changed (layer caching: order instructions from least to most frequently changing).
COPY package.json package-lock.json ./
RUN npm ci

COPY . .
RUN npx ng build --configuration cloud

# ---- Stage 2: runtime -------------------------------------------------------------------------
# No platform flag: this stage takes the target platform from the build command (multi-arch image).
FROM nginx:alpine AS runtime

# Replace the stock site config with ours (SPA fallback, cache rules, gzip, /healthz).
COPY nginx.conf /etc/nginx/conf.d/default.conf

# `application` builder output lands in dist/<project>/browser.
COPY --from=build /app/dist/frontend/browser /usr/share/nginx/html

# Port 80, internal network only: the reverse proxy (T120) terminates TLS and is the only thing
# exposed to the internet.
EXPOSE 80

# Note for T119's compose healthcheck: nginx:alpine has no curl, only busybox wget. Use e.g.
#   test: ["CMD", "wget", "-qO-", "http://127.0.0.1/healthz"]
# (127.0.0.1 rather than localhost: busybox wget may resolve localhost to IPv6 ::1 first.)
