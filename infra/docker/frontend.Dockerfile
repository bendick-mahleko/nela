# syntax=docker/dockerfile:1
# NELA front end (container nela-web, Next.js standalone server).
# Build context: repository root (the build generates the API client from api/openapi.yaml).

FROM node:24-alpine AS base
RUN corepack enable
WORKDIR /src/frontend

FROM base AS deps
COPY frontend/package.json frontend/pnpm-lock.yaml frontend/pnpm-workspace.yaml ./
RUN --mount=type=cache,target=/root/.local/share/pnpm/store pnpm install --frozen-lockfile

FROM base AS build
COPY api/ /src/api/
COPY --from=deps /src/frontend/node_modules ./node_modules
COPY frontend/ ./
ENV NEXT_TELEMETRY_DISABLED=1
RUN pnpm build

FROM node:24-alpine AS runtime
WORKDIR /app
ENV NODE_ENV=production NEXT_TELEMETRY_DISABLED=1 PORT=3000 HOSTNAME=0.0.0.0
# Current Alpine fixes; npm isn't needed at run time.
RUN apk upgrade --no-cache \
    && rm -rf /usr/local/lib/node_modules/npm /usr/local/bin/npm /usr/local/bin/npx \
    && addgroup --system nela && adduser --system --ingroup nela nela
COPY --from=build --chown=nela:nela /src/frontend/.next/standalone ./
COPY --from=build --chown=nela:nela /src/frontend/.next/static ./.next/static
USER nela
EXPOSE 3000
CMD ["node", "server.js"]
