FROM nginx:1.28.3

COPY frontend/nginx.conf /etc/nginx/conf.d/default.conf
COPY api-gateway/src/main/resources/static/ /usr/share/nginx/html/
