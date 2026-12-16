FROM node:22.16.0-bookworm-slim AS target_tests
FROM node:24-bookworm-slim
RUN apt-get update && apt-get install -y --no-install-recommends bubblewrap python3-pytest util-linux \
    && rm -rf /var/lib/apt/lists/*
# pi runs under /usr/local/bin/node 24. The managed sandbox masks /usr/local;
# Node 22 can run its target tests within the existing 1 GiB address-space cap.
COPY --from=target_tests /usr/local/bin/node /usr/bin/node
WORKDIR /app/coding-agent
COPY coding-agent/package*.json ./
RUN npm ci --ignore-scripts --no-audit --no-fund
WORKDIR /app
COPY coding-agent/src/ coding-agent/src/
COPY coding-agent/test/ coding-agent/test/
COPY evaluation/repair-pairs/*.py evaluation/repair-pairs/*.mjs evaluation/repair-pairs/*.json evaluation/repair-pairs/
ENV PYTHONDONTWRITEBYTECODE=1
