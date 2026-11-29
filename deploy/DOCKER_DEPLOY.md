# Docker Deployment

This deployment follows the release-image pattern used by established open-source projects:

- Publishing a GitHub Release builds linux/amd64 and linux/arm64 images and pushes them to GHCR.
- The release includes a complete deploy bundle.
- End users only need Docker Engine or Docker Desktop with the Compose plugin.
- Contributors can switch the same stack to local source builds with one flag.

## Start

Run from the deploy directory:

    # Windows PowerShell
    .\compose-up.ps1

    # Linux / macOS
    ./compose-up.sh

Before the first launch, copy `.env.example` to `.env` and set `ARTE_MODEL_CREDENTIAL_KEY` to the output of `openssl rand -base64 16`. Keep this key in the environment secret store and reuse it when recreating containers. The script returns success after the database, Redis, Elasticsearch, backend and frontend are healthy. Open http://localhost:8000.

The example file contains local-development service passwords. Replace the MySQL, Elasticsearch and optional Kibana passwords before exposing the service publicly.

## First login and initialization

An empty database is seeded with the `admin` account (initial password: `Aa111111`), enabled roles and menus. Change
this password immediately after first login. Set `JWT_DEFAULT_PASSWORD` in the deployment environment before creating
users in the administration panel. It supplies the initial password for newly created users. Login sessions last two
hours by default and are renewed after successful authentication.

Fresh initialization uses base and RBAC seed files followed by `mysql/sql/arte-current-schema.sql`. That manifest
sources the platform, AI and article module schemas in dependency order. The release bundle includes the referenced
SQL under its adjacent `backend/arte-*/scripts` paths. Preserve that layout when extracting or copying a deployment
bundle. SQL errors stop initialization.

Assign `aiConfiguration:manage` to model catalog operators and `aiSecurity:manageEgress` to model egress policy operators before configuring models.

Local embedding is disabled by default. Enable the packaged BGE Small model through
`ARTE_AI_LOCAL_EMBEDDING_ENABLED` and `ARTE_AI_LOCAL_EMBEDDING_PROVIDER`. Chat model connections, credentials,
publication, space enablement and user budgets are configured through the current model-management flow. Article
attachments use the article storage configuration and authenticated API.

## Persistent encryption keys

Leave `SECURITY_SM2_PRIVATE_KEY`, `SECURITY_SM2_PUBLIC_KEY` and `JWT_BASE64_SECRET_KEY` empty. At first backend startup, the container generates an SM2 key pair and a random 64-byte JWT signing secret in the `backend-secrets` volume. Rebuilds, restarts and container recreation reuse them; each new installation gets independent keys. Private files are owner-readable only and are not baked into images or printed in logs.

Existing explicit values in `.env` are still imported and persisted; upgrading does not silently rotate old keys. A private key alone is sufficient to derive its public key. When both are supplied, they must match. Back up `backend-secrets` together with the database. Deleting it without supplying the original keys rotates credentials and invalidates existing tokens; changing the Compose project name also selects different volumes.

When running the JAR directly, set `jwt.base64-secret-key` in `config/application.properties` under the working
directory or inject `JWT_BASE64_SECRET_KEY`. Use `openssl rand 64 | openssl base64 -A` to generate a single-line key for
a fresh installation. To create users, supply `jwt.default-password` or `JWT_DEFAULT_PASSWORD`. Set `jwt.session-ttl` in
the external configuration to override the default, for example with `2h`.

## HTTPS with your own certificate (HTTP remains available)

Place a PEM certificate chain and its unencrypted private key in `deploy/certs/` (ignored by Git), then set these values in `.env`:

```dotenv
ARTE_PORT=8000
ARTE_HTTPS_PORT=8443
ARTE_TLS_CERT_FILE=./certs/fullchain.pem
ARTE_TLS_KEY_FILE=./certs/privkey.pem
```

Use absolute paths (forward slashes on Windows) for certificates outside `deploy`. The certificate must cover the hostname you use.

    .\compose-up.ps1 -Https
    ./compose-up.sh --https

For local source builds, add `-BuildLocal` / `--build-local`. Open `http://localhost:8000` or `https://your-domain:8443`. HTTP stays available without a forced redirect; TLS 1.2/1.3 is served by the same Nginx server, including API and WebSocket proxying. Restrict the HTTP port with a firewall if it should be internal-only. Without the HTTPS flag, no certificate is needed.

Certificate renewal is managed by the user, not by this stack. After replacing certificate files, recreate the frontend to refresh read-only bind mounts:

    docker compose -f docker-compose.yml -f docker-compose.https.yml up -d --no-deps --force-recreate frontend

For local builds also include `-f docker-compose.build.yml` before the HTTPS file. Always include the HTTPS overlay when upgrading/recreating the frontend or HTTPS will be removed. See [Nginx HTTPS configuration](https://nginx.org/en/docs/http/configuring_https_servers.html).

## Build the current checkout

    .\compose-up.ps1 -BuildLocal

    ./compose-up.sh --build-local

docker-compose.build.yml replaces the published images with multi-stage source builds. Java, Node.js, Maven, and npm are not required on the host.

## Existing MySQL and Elasticsearch

External dependency mode starts the backend, frontend, Redis, and Draw.io. Prepare the external MySQL database with the current initialization scripts and provide a reachable Elasticsearch instance. The backend imports `spring.r2dbc.*` and `elasticsearch.*` from `backend/profile/app.properties` in a source checkout by default. Compose manages container secrets and storage paths.

    .\compose-up.ps1 -External
    ./compose-up.sh --external

For a local source build:

    .\compose-up.ps1 -External -BuildLocal
    ./compose-up.sh --external --build-local

Set `ARTE_BACKEND_CONFIG_FILE` in `.env` when the file is elsewhere. A release bundle does not include private backend configuration, so that path must be supplied. The container must be able to reach the configured database and Elasticsearch addresses. For services on the Docker host, use `host.docker.internal` or a LAN address instead of `localhost`.

## Optional Kibana

    .\compose-up.ps1 -Observability

    ./compose-up.sh --observability

Kibana binds to 127.0.0.1:5601 by default. Compose configures the kibana_system password automatically.

Use both flags to build locally and start Kibana:

    .\compose-up.ps1 -BuildLocal -Observability

## Upgrade and operate

    docker compose pull
    docker compose up -d --wait
    docker compose ps
    docker compose logs -f backend
    docker compose down

docker compose down -v permanently removes the database, indexes, uploaded files and generated security keys.

MySQL initializes the single arte database when mysql-data is empty.

For article attachments, the bundled Nginx template accepts up to 512 MiB on `/arte/article/attachments/completeUpload`
and streams `/arte/article/attachments/read` with response buffering disabled. Apply the same route settings on any
additional reverse proxy. The [AC3 attachment guide](../backend/arte-article/AC3.md#私有附件上传和下载) covers MySQL
upgrades, private Qiniu storage, and download behavior.

## Image publishing

.github/workflows/docker-publish.yml publishes:

- ghcr.io/cylj126/ai-rich-text-editor-backend
- ghcr.io/cylj126/ai-rich-text-editor-frontend
- ghcr.io/cylj126/ai-rich-text-editor-elasticsearch

Release tags include the full version, major/minor version, latest, and commit SHA. Builds include SBOM and provenance attestations. After the first release, set all three GitHub Packages to Public so anonymous Compose pulls work.
