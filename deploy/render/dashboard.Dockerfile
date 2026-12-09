# Dashboard for the hosted (Render) deployment: the React build behind nginx, with Prometheus
# in the same container (listening on localhost only). Build context: the repository root.
FROM node:22-alpine AS ui
WORKDIR /app
COPY ui/package.json ui/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY ui/ .
RUN npm run build

FROM prom/prometheus:v2.55.1 AS prom

FROM nginx:1.27-alpine
COPY --from=prom /bin/prometheus /bin/prometheus
COPY deploy/prometheus/alerts.yml /etc/prometheus/alerts.yml
COPY deploy/render/dashboard/prometheus.tmpl.yml /etc/prometheus/prometheus.tmpl.yml
COPY deploy/render/dashboard/nginx.conf /etc/nginx/templates/default.conf.template
COPY deploy/render/dashboard/start-prometheus.sh /docker-entrypoint.d/40-start-prometheus.sh
RUN chmod +x /docker-entrypoint.d/40-start-prometheus.sh
COPY --from=ui /app/dist /usr/share/nginx/html
