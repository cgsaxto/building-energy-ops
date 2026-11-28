# syntax=docker/dockerfile:1
# The staff console: built with Node, served by nginx, which also proxies /api to core-api so the console and
# the API share an origin (no CORS). Build context: web/.
FROM node:24-alpine AS build
WORKDIR /src
COPY package.json package-lock.json .npmrc ./
RUN npm ci --no-audit --no-fund
COPY . .
# Where the browser finds Keycloak. Baked in at build time; the CSP below names the same origin.
ARG VITE_OIDC_AUTHORITY=http://localhost:8180/realms/energyops
ENV VITE_OIDC_AUTHORITY=$VITE_OIDC_AUTHORITY
RUN npm run build

FROM nginx:1.30-alpine
# nginx's entrypoint fills ${...} in templates from the environment (CORE_API_URL, KEYCLOAK_ORIGIN, NGINX_RESOLVER).
COPY nginx.conf.template /etc/nginx/templates/default.conf.template
COPY --from=build /src/dist /usr/share/nginx/html
ENV CORE_API_URL=http://core-api:8080 \
    KEYCLOAK_ORIGIN=http://localhost:8180 \
    NGINX_RESOLVER=127.0.0.11
HEALTHCHECK --interval=5s --timeout=3s --retries=10 CMD wget -q -O /dev/null http://127.0.0.1/healthz || exit 1
