package com.wannaverse.service;

import com.wannaverse.persistence.IngressCertificate;
import com.wannaverse.persistence.IngressConfig;
import com.wannaverse.persistence.IngressRoute;

import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;

/**
 * Generates the ingress proxy's nginx.conf.
 *
 * <p>Differences from the previous generator, each of which could break every route at once:
 *
 * <ul>
 *   <li>An HTTPS server block is only written when a usable certificate exists. Before, a route
 *       waiting for its certificate produced an {@code ssl} listener without a certificate, which
 *       nginx rejects, so the whole config failed to load.
 *   <li>Upstreams are resolved at request time through Docker's DNS, so a stopped or recreated
 *       container no longer makes nginx refuse the config ("host not found in upstream").
 *   <li>ACME challenges are served from files in the proxy container instead of being proxied to
 *       Docker Manager through host.docker.internal on a guessed port.
 *   <li>WebSocket upgrade headers are only sent when the client asked for an upgrade, so normal
 *       requests keep using keep-alive.
 * </ul>
 *
 * <p>All values written into the config (hostnames, paths, container names) are validated by {@link
 * IngressService} before they are stored.
 */
@Service
public class NginxConfigGenerator {
    public static final String ACME_ROOT = "/var/www/acme";
    public static final String CERT_DIR = "/etc/nginx/certs";

    /** Where a hostname's certificate goes in the proxy ("*" is kept out of file names). */
    public static String certDir(String hostname) {
        return CERT_DIR + "/" + hostname.replace("*", "_wildcard");
    }

    public static final String AUTH_DIR = "/etc/nginx/auth";
    public static final String NJS_DIR = "/etc/nginx/njs";
    public static final String AUTH_SCRIPT = "dm_auth.js";

    /** Where routes watched by a rollout log their requests (see {@link #trafficLogFile}). */
    public static final String TRAFFIC_LOG_DIR = "/var/log/nginx";

    /** Loopback-only port where the sign-in page has nginx check a password. */
    static final int AUTH_CHECK_PORT = 8088;

    /** True when the certificate can be served: it has a key and has not expired. */
    public static boolean usable(IngressCertificate cert) {
        return cert != null
                && cert.getCertificatePem() != null
                && !cert.getCertificatePem().isBlank()
                && cert.getPrivateKeyPem() != null
                && !cert.getPrivateKeyPem().isBlank()
                && (cert.getExpiresAt() == null
                        || cert.getExpiresAt() > System.currentTimeMillis());
    }

    public String generateFullConfig(
            IngressConfig config,
            List<IngressRoute> routes,
            Map<String, IngressCertificate> certificates) {
        StringBuilder sb = new StringBuilder();
        sb.append(header(config));

        Map<String, List<IngressRoute>> byHost = new TreeMap<>();
        for (IngressRoute route : routes) {
            if (route.isEnabled()) {
                byHost.computeIfAbsent(route.getHostname(), k -> new ArrayList<>()).add(route);
            }
        }
        sb.append(trafficBlocks(routes));
        for (var entry : byHost.entrySet()) {
            List<IngressRoute> hostRoutes = new ArrayList<>(entry.getValue());
            // Longest path first, so /api wins over /.
            hostRoutes.sort(
                    Comparator.comparingInt((IngressRoute r) -> path(r).length()).reversed());
            sb.append(
                    serverBlocks(
                            entry.getKey(), hostRoutes, certificates.get(entry.getKey()), config));
        }
        sb.append("}\n");
        return sb.toString();
    }

    private String header(IngressConfig config) {
        return """
        # Managed by Docker Manager. Changes made here are overwritten.
        # Generated %s for host %s

        load_module modules/ngx_http_js_module.so;

        user nginx;
        worker_processes auto;
        error_log /var/log/nginx/error.log warn;
        pid /run/nginx.pid;

        events {
            worker_connections 4096;
        }

        http {
            include /etc/nginx/mime.types;
            default_type application/octet-stream;
            log_format main '$remote_addr - $remote_user [$time_local] "$request" '
                            '$status $body_bytes_sent "$http_referer" '
                            '"$http_user_agent" "$http_x_forwarded_for"';
            access_log /var/log/nginx/access.log main;
            sendfile on;
            keepalive_timeout 65;
            server_tokens off;
            client_max_body_size 1g;
            # Room for large response headers (several Set-Cookie headers from session
            # cookies); the 4k default fails them with "upstream sent too big header".
            proxy_buffer_size 16k;
            proxy_buffers 8 16k;
            proxy_busy_buffers_size 32k;

            # Docker's embedded DNS: resolve containers at request time.
            resolver 127.0.0.11 valid=10s ipv6=off;
            resolver_timeout 5s;

            map $http_upgrade $connection_upgrade {
                default upgrade;
                ''      close;
            }

            # Sign-in pages for password-protected routes.
            js_path %s;
            js_import dmauth from %s;
            # Grafana routes: the Docker Manager sign-in token from the visitor's cookie, while valid.
            js_set $dm_grafana_token dmauth.grafanaToken;
            absolute_redirect off;
            limit_req_zone $binary_remote_addr zone=dm_login:1m rate=10r/m;
            limit_req_status 429;

            # Requests that send a username and password themselves (scripts) are limited per
            # address, which slows down guessing. Signed-in browsers send no header: no limit.
            map $http_authorization $dm_basic_client {
                ""      "";
                default $binary_remote_addr;
            }
            limit_req_zone $dm_basic_client zone=dm_basic:1m rate=5r/s;

            # The route's own username and password are not passed on to the app; any other
            # Authorization header (an app's own bearer token) still is.
            map $http_authorization $dm_upstream_authorization {
                "~*^basic " "";
                default     $http_authorization;
            }

            # Only reachable inside the proxy: the sign-in page asks nginx to check a password.
            server {
                listen 127.0.0.1:%d;
                location ~ ^/check/(?<dm_rid>[A-Za-z0-9-]+)$ {
                    auth_basic "check";
                    auth_basic_user_file %s/$dm_rid.htpasswd;
                    js_content dmauth.ok;
                }
                location / {
                    return 404;
                }
            }

            # Unknown hostnames: refuse TLS, 404 over HTTP (but still answer ACME).
            server {
                listen 443 ssl default_server;
                ssl_reject_handshake on;
            }
            server {
                listen 80 default_server;
                server_name _;
                location ^~ /.well-known/acme-challenge/ {
                    root %s;
                    default_type text/plain;
                }
                location / {
                    return 404;
                }
            }
        """
                .formatted(
                        Instant.now(),
                        config.getDockerHostId(),
                        NJS_DIR,
                        AUTH_SCRIPT,
                        AUTH_CHECK_PORT,
                        AUTH_DIR,
                        ACME_ROOT)
                .indent(0);
    }

    private String serverBlocks(
            String hostname,
            List<IngressRoute> routes,
            IngressCertificate cert,
            IngressConfig config) {
        boolean tls =
                usable(cert)
                        && routes.stream()
                                .anyMatch(r -> r.getTlsMode() != IngressRoute.TlsMode.NONE);
        boolean redirect = tls && routes.stream().anyMatch(IngressRoute::isForceHttpsRedirect);

        StringBuilder sb = new StringBuilder();
        sb.append("\n    # ").append(hostname).append('\n');
        sb.append("    server {\n");
        sb.append("        listen 80;\n");
        sb.append("        server_name ").append(hostname).append(";\n");
        sb.append("        location ^~ /.well-known/acme-challenge/ {\n");
        sb.append("            root ").append(ACME_ROOT).append(";\n");
        sb.append("            default_type text/plain;\n");
        sb.append("        }\n");
        if (redirect) {
            sb.append("        location / {\n");
            sb.append("            return 301 https://$host$request_uri;\n");
            sb.append("        }\n");
        } else {
            sb.append(locations(routes));
        }
        sb.append("    }\n");

        if (tls) {
            sb.append("    server {\n");
            sb.append("        listen 443 ssl;\n");
            sb.append("        http2 on;\n");
            sb.append("        server_name ").append(hostname).append(";\n");
            sb.append("        ssl_certificate ")
                    .append(certDir(hostname))
                    .append("/fullchain.pem;\n");
            sb.append("        ssl_certificate_key ")
                    .append(certDir(hostname))
                    .append("/privkey.pem;\n");
            sb.append("        ssl_protocols TLSv1.2 TLSv1.3;\n");
            sb.append("        ssl_prefer_server_ciphers off;\n");
            sb.append("        ssl_session_cache shared:SSL:10m;\n");
            sb.append("        ssl_session_timeout 1d;\n");
            if (redirect) {
                sb.append(
                        "        add_header Strict-Transport-Security \"max-age=31536000\""
                                + " always;\n");
            }
            sb.append(locations(routes));
            sb.append("    }\n");
        } else if (routes.stream().anyMatch(r -> r.getTlsMode() != IngressRoute.TlsMode.NONE)) {
            sb.append("    # HTTPS for ")
                    .append(hostname)
                    .append(" starts once its certificate is ready.\n");
        }
        return sb.toString();
    }

    static String path(IngressRoute route) {
        String p =
                route.getPathPrefix() == null || route.getPathPrefix().isBlank()
                        ? "/"
                        : route.getPathPrefix();
        return p.startsWith("/") ? p : "/" + p;
    }

    public String generateLocationBlock(IngressRoute route) {
        return location(route);
    }

    private static boolean protectedRoute(IngressRoute route) {
        return route.isAuthEnabled()
                && route.getAuthType() == IngressRoute.AuthType.BASIC
                && route.getId() != null;
    }

    private String locations(List<IngressRoute> routes) {
        StringBuilder sb = new StringBuilder();
        boolean anyAuth = false;
        boolean anySso = false;
        for (IngressRoute r : routes) {
            if (protectedRoute(r)) {
                sb.append(authLocations(r));
                anyAuth = true;
            } else if (r.grafanaSso()) {
                sb.append(ssoLocations(r));
                anySso = true;
            }
        }
        if (anySso) {
            sb.append(
                    """
                            location ^~ /.dm-sso/ {
                                return 404;
                            }
                    """);
        }
        if (anyAuth) {
            sb.append(
                    """
                            location ^~ /.dm-auth/ {
                                return 404;
                            }
                    """);
        }
        for (IngressRoute r : routes) sb.append(location(r));
        return sb.toString();
    }

    /** The sign-in page, sign-out and the session check for one protected route. */
    private static String authLocations(IngressRoute route) {
        String id = route.getId();
        return """
                # Sign-in for %2$s%3$s
                location = /.dm-auth/%1$s/login {
                    set $dm_route %1$s;
                    limit_req zone=dm_login burst=10 nodelay;
                    js_content dmauth.login;
                }
                location = /.dm-auth/%1$s/logout {
                    set $dm_route %1$s;
                    js_content dmauth.logout;
                }
                location = /.dm-auth/%1$s/verify {
                    internal;
                    set $dm_route %1$s;
                    js_content dmauth.verify;
                }
                location @%4$s {
                    set $dm_route %1$s;
                    js_content dmauth.challenge;
                }
        """
                .formatted(id, route.getHostname(), path(route), loginLocation(id));
    }

    /**
     * Docker Manager sign-in for a Grafana route. Docker Manager sends the browser to the callback
     * with a signed token, which is kept in a cookie; every request then carries it to Grafana in a
     * header and Grafana checks the signature itself. Grafana's sign-in page sends visitors without
     * a valid token to Docker Manager for a new one ({@code ?local} shows Grafana's own form).
     */
    private static String ssoLocations(IngressRoute route) {
        String id = route.getId();
        return """
                # Docker Manager sign-in for Grafana on %2$s%3$s
                location = /.dm-sso/%1$s/callback {
                    set $dm_route %1$s;
                    limit_req zone=dm_login burst=10 nodelay;
                    js_content dmauth.ssoCallback;
                }
                location = /.dm-sso/signed-out {
                    set $dm_route %1$s;
                    js_content dmauth.ssoSignedOut;
                }
                location = /.dm-sso/%1$s/check {
                    internal;
                    set $dm_route %1$s;
                    js_content dmauth.ssoCheck;
                }
                location @%4$s {
                    set $dm_route %1$s;
                    set $dm_sso_url "%5$s";
                    js_content dmauth.ssoChallenge;
                }
                location = %3$slogin {
                    set $dm_route %1$s;
                    auth_request /.dm-sso/%1$s/check;
                    error_page 401 = @%4$s;
                    set $%6$s http://%7$s:%8$d;
                    proxy_pass $%6$s;
                    proxy_set_header Host $host;
                    proxy_set_header X-Real-IP $remote_addr;
                    proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
                    proxy_set_header X-Forwarded-Proto $scheme;
                    proxy_set_header X-DM-Grafana-Token $dm_grafana_token;
                }
        """
                .formatted(
                        id,
                        route.getHostname(),
                        path(route).endsWith("/") ? path(route) : path(route) + "/",
                        "dm_sso_" + id.replaceAll("[^A-Za-z0-9_]", "_"),
                        route.getAuthConfig(),
                        sanitizeVar(id),
                        route.getTargetContainerName(),
                        route.getTargetPort());
    }

    private static String loginLocation(String id) {
        return "dm_login_" + id.replaceAll("[^A-Za-z0-9_]", "_");
    }

    /**
     * The {@code return} for a redirect route. The address is validated (no quotes, spaces or $),
     * and quoted so characters such as # and ; stay part of it.
     */
    static String redirectReturn(IngressRoute route) {
        String url = route.getRedirectUrl();
        boolean keepPath = Boolean.TRUE.equals(route.getRedirectKeepPath());
        if (keepPath) url = url.replaceFirst("/+$", "") + "$request_uri";
        int code = Boolean.TRUE.equals(route.getRedirectPermanent()) ? 301 : 302;
        return "return " + code + " \"" + url + "\";";
    }

    private String location(IngressRoute route) {
        String path = path(route);
        String where = path.equals("/") ? "/" : "^~ " + path;
        StringBuilder sb = new StringBuilder();
        if (route.kind() == IngressRoute.TargetType.REDIRECT) {
            sb.append("        # redirect to ").append(route.getRedirectUrl()).append('\n');
            sb.append("        location ").append(where).append(" {\n");
            sb.append("            ").append(redirectReturn(route)).append('\n');
            sb.append("        }\n");
            return sb.toString();
        }
        String scheme = route.getProtocol() == IngressRoute.Protocol.HTTPS ? "https" : "http";
        String var = sanitizeVar(route.getId() == null ? "new" : route.getId());
        String upstreamHost =
                route.kind() == IngressRoute.TargetType.ADDRESS
                        ? route.getTargetHost()
                        : upstreamContainer(route);
        sb.append("        # ")
                .append(describeUpstream(route))
                .append(':')
                .append(route.getTargetPort())
                .append('\n');
        sb.append("        location ").append(where).append(" {\n");
        if (protectedRoute(route)) {
            // A signed-in visitor (session cookie) or an Authorization: Basic header gets in;
            // anyone else is sent to the sign-in page (browsers) or gets a 401 (scripts).
            sb.append("            satisfy any;\n");
            sb.append("            auth_basic \"Restricted\";\n");
            sb.append("            auth_basic_user_file ")
                    .append(AUTH_DIR)
                    .append('/')
                    .append(route.getId())
                    .append(".htpasswd;\n");
            sb.append("            auth_request /.dm-auth/")
                    .append(route.getId())
                    .append("/verify;\n");
            sb.append("            error_page 401 = @")
                    .append(loginLocation(route.getId()))
                    .append(";\n");
            sb.append("            limit_req zone=dm_basic burst=40 nodelay;\n");
            sb.append("            proxy_set_header Authorization $dm_upstream_authorization;\n");
        }
        if (route.grafanaSso()) {
            // Only the token from the sign-in cookie reaches Grafana; one sent by the visitor is
            // replaced (an empty value drops the header).
            sb.append("            set $dm_route ").append(route.getId()).append(";\n");
            sb.append("            proxy_set_header X-DM-Grafana-Token $dm_grafana_token;\n");
        }
        if (logsTraffic(route)) {
            sb.append("            set $dm_variant ").append(upstreamHost).append(";\n");
            sb.append("            access_log /var/log/nginx/access.log main;\n");
            sb.append("            access_log ")
                    .append(trafficLogFile(route.getId()))
                    .append(" dm_traffic;\n");
        }
        // A variable makes nginx resolve the container at request time.
        sb.append("            set $")
                .append(var)
                .append(' ')
                .append(scheme)
                .append("://")
                .append(upstreamHost)
                .append(':')
                .append(route.getTargetPort())
                .append(";\n");
        sb.append("            proxy_pass $").append(var).append(";\n");
        sb.append("            proxy_http_version 1.1;\n");
        sb.append("            proxy_set_header Upgrade $http_upgrade;\n");
        sb.append("            proxy_set_header Connection $connection_upgrade;\n");
        sb.append("            proxy_set_header Host $host;\n");
        sb.append("            proxy_set_header X-Real-IP $remote_addr;\n");
        sb.append("            proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;\n");
        sb.append("            proxy_set_header X-Forwarded-Proto $scheme;\n");
        sb.append("            proxy_set_header X-Forwarded-Host $host;\n");
        sb.append("            proxy_read_timeout 3600s;\n");
        sb.append("            proxy_send_timeout 3600s;\n");
        if (Boolean.TRUE.equals(route.getUnlimitedUploads())) {
            // Image layers can be several GB; stream them straight through.
            sb.append("            client_max_body_size 0;\n");
            sb.append("            proxy_request_buffering off;\n");
            sb.append("            proxy_buffering off;\n");
        }
        if (scheme.equals("https")) {
            sb.append("            proxy_ssl_server_name on;\n");
        }
        sb.append("        }\n");
        return sb.toString();
    }

    private static String sanitizeVar(String id) {
        return "upstream_" + id.replaceAll("[^A-Za-z0-9_]", "_");
    }

    // --- traffic splitting (canary releases) -------------------------------------------------

    /** The file a watched route logs to. Route ids are UUIDs; anything else is replaced. */
    public static String trafficLogFile(String routeId) {
        return TRAFFIC_LOG_DIR + "/dm-traffic-" + routeId.replaceAll("[^A-Za-z0-9-]", "_") + ".log";
    }

    private static String suffix(IngressRoute route) {
        return (route.getId() == null ? "new" : route.getId()).replaceAll("[^A-Za-z0-9_]", "_");
    }

    /** Traffic split between two containers with a share for the canary below 100%. */
    private static boolean partialSplit(IngressRoute route) {
        return route.kind() == IngressRoute.TargetType.CONTAINER
                && route.splitsTraffic()
                && route.getCanaryWeight() < 100;
    }

    private static boolean logsTraffic(IngressRoute route) {
        return route.kind() == IngressRoute.TargetType.CONTAINER
                && Boolean.TRUE.equals(route.getTrafficLog())
                && route.getId() != null;
    }

    /** The container name, or the variable holding it when traffic is split. */
    private static String upstreamContainer(IngressRoute route) {
        if (partialSplit(route)) return "$dm_target_" + suffix(route);
        if (route.splitsTraffic()) return route.getCanaryContainerName(); // 100%
        return route.getTargetContainerName();
    }

    private static String describeUpstream(IngressRoute route) {
        if (route.kind() == IngressRoute.TargetType.ADDRESS) return route.getTargetHost();
        if (partialSplit(route)) {
            return route.getTargetContainerName()
                    + " ("
                    + (100 - route.getCanaryWeight())
                    + "%) and "
                    + route.getCanaryContainerName()
                    + " ("
                    + route.getCanaryWeight()
                    + "%)";
        }
        return upstreamContainer(route);
    }

    /**
     * http-level blocks for split routes: {@code split_clients} picks the canary for its share of
     * visitors (the same visitor keeps their version when sticky), a {@code dm_variant} cookie set
     * to "canary" or "stable" overrides the choice for testing, and a map turns the choice into a
     * container name.
     */
    String trafficBlocks(List<IngressRoute> routes) {
        StringBuilder sb = new StringBuilder();
        boolean anyLog = false;
        for (IngressRoute r : routes) {
            if (!r.isEnabled()) continue;
            if (logsTraffic(r)) anyLog = true;
            if (!partialSplit(r)) continue;
            String s = suffix(r);
            String key =
                    Boolean.FALSE.equals(r.getCanarySticky())
                            ? "${request_id}"
                            : "${remote_addr}${http_user_agent}" + s;
            sb.append("\n    # Canary for ")
                    .append(r.getHostname())
                    .append(path(r))
                    .append(": ")
                    .append(r.getCanaryWeight())
                    .append("% to ")
                    .append(r.getCanaryContainerName())
                    .append('\n');
            sb.append("    split_clients \"").append(key).append("\" $dm_split_").append(s);
            sb.append(" {\n");
            sb.append("        ").append(r.getCanaryWeight()).append("% canary;\n");
            sb.append("        * stable;\n");
            sb.append("    }\n");
            sb.append("    map $cookie_dm_variant $dm_pick_").append(s).append(" {\n");
            sb.append("        canary canary;\n");
            sb.append("        stable stable;\n");
            sb.append("        default $dm_split_").append(s).append(";\n");
            sb.append("    }\n");
            sb.append("    map $dm_pick_")
                    .append(s)
                    .append(" $dm_target_")
                    .append(s)
                    .append(" {\n");
            sb.append("        canary ").append(r.getCanaryContainerName()).append(";\n");
            sb.append("        default ").append(r.getTargetContainerName()).append(";\n");
            sb.append("    }\n");
        }
        if (anyLog) {
            sb.insert(
                    0,
                    "\n    # Requests of routes a rollout is watching: time, container, status,"
                            + " seconds.\n"
                            + "    log_format dm_traffic '$msec $dm_variant $status"
                            + " $request_time';\n");
        }
        return sb.toString();
    }

    /** A readable preview of the blocks a new route would add. */
    public String generateServerBlockPreview(IngressRoute route, IngressCertificate cert) {
        IngressConfig config = new IngressConfig();
        if (route.getId() == null) route.setId("preview");
        return serverBlocks(route.getHostname(), List.of(route), cert, config).indent(-4);
    }
}
