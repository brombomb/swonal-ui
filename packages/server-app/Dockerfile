FROM node:22-slim

RUN apt-get update && apt-get install -y --no-install-recommends openssl ca-certificates && rm -rf /var/lib/apt/lists/*

WORKDIR /app

COPY package.json package-lock.json ./
RUN npm ci

COPY prisma ./prisma
RUN npx prisma generate

COPY tsconfig.json tsconfig.server.json vite.config.ts tailwind.config.js postcss.config.js ./
COPY src ./src
# Built-in exercises (packages/catalog, shared with the Android kiosk). They come in as the named
# build context "catalog" and land at /catalog, where src/server/services/exerciseCatalog.ts imports
# them; the build inlines them into dist. docker compose passes the context (additional_contexts,
# Compose v2.17+); plain BuildKit from the repo root:
#   docker build --build-context catalog=packages/catalog packages/server-app
COPY --from=catalog . /catalog

RUN npm run build && mkdir -p /data

LABEL org.opencontainers.image.source="https://github.com/brombomb/swonal-ui" \
      org.opencontainers.image.description="Swonal Home/Cloud Sync & 24/7 MCP Server" \
      org.opencontainers.image.licenses="MIT"

ENV NODE_ENV=production
ENV PORT=3000
ENV DATABASE_URL="file:/data/swonal.db"
ENV SWONAL_SERVER_MODE=sync-hub

EXPOSE 3000

HEALTHCHECK --interval=30s --timeout=5s --start-period=15s --retries=3 \
  CMD node -e "const port = process.env.PORT || '3000'; fetch('http://127.0.0.1:' + port + '/api/health').then((r) => process.exit(r.ok ? 0 : 1)).catch(() => process.exit(1))"

CMD ["sh", "-c", "npx prisma db push --skip-generate && node dist/server/index.js"]
