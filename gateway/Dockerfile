# Schlankes nginx-Image fuer das Gateway und die statische Chat-Oberflaeche (web-ui)
FROM nginx:1.27-alpine

# Eigene Reverse-Proxy-Konfiguration (inkl. SSE proxy_buffering off) kopieren
COPY gateway/nginx.conf /etc/nginx/conf.d/default.conf

# Statische Frontend-Dateien aus web-ui in das Web-Root von nginx kopieren (ohne Testdateien)
COPY web-ui/index.html web-ui/styles.css web-ui/app.js /usr/share/nginx/html/

EXPOSE 80
