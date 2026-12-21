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

Before the first launch, copy `.env.example` to `.env`. For a fresh database, use `openssl rand -base64 16` to generate
`ARTE_MODEL_CREDENTIAL_KEY`. For an existing database, supply its original key. The backend entrypoint validates the
Base64-encoded 16-byte SM4 key when `ARTE_AI_ENABLED=true`. To let workers claim tool tasks, set the reviewed
`ARTE_AI_EXECUTION_SCHEDULING_TOOL_MANIFEST` in the same `.env`. Set `ARTE_AI_ENABLED=false` to run the basic features alone.
The script returns success after the database, Redis, Elasticsearch, backend and frontend are healthy. Open http://localhost:8000.

The example file contains local-development service passwords. Replace the MySQL, Elasticsearch and optional Kibana passwords before exposing the service publicly.

Both Compose variants enable AI, article writing, canvas, MCP, Elasticsearch indexing, semantic search, automation and
the agent by default. The homepage is `/Article` and attachments use `local` storage. See the
[configuration reference](#compose-env-reference) for dependencies and overrides.
The bundled Nginx streams `/arte/mcp` responses. Disable response buffering and compression for the same route
on any additional reverse proxy.

## First login and initialization

An empty database is seeded with the `admin` account (initial password: `Aa111111`), enabled roles and menus. Change
this password immediately after first login. Set `JWT_DEFAULT_PASSWORD` in the deployment environment before creating
users in the administration panel. It supplies the initial password for newly created users. Login sessions last two
hours by default and are renewed after successful authentication.

Fresh initialization starts with `mysql/sql/arte-current-schema.sql`, which loads site, RBAC, platform, AI and article
SQL in dependency order. Each RBAC, platform and arte-app AI seed file runs after its corresponding DDL.
The release bundle includes the referenced
SQL under its adjacent `backend/arte-*/scripts` paths. Preserve that layout when extracting or copying a deployment
bundle. SQL errors stop initialization. The bundled MySQL service creates the database and application user from
`MYSQL_DATABASE` and `MYSQL_USER`. The backend connection uses the same defaults.

Fresh initialization grants `aiConfiguration:manage` and `aiSecurity:manageEgress` directly to the built-in `admin`
account for initial AI setup. Assign these operations separately when delegating catalog or egress management.

Compose uses the packaged BGE Small model for local embeddings when AI is enabled.
Chat model connections, credentials,
publication, space enablement and user budgets are configured through the current model-management flow. Article
attachments use the article storage configuration and authenticated API.

Existing databases with the legacy article tag and folder membership tables must complete the
[article schema upgrade](readme.md#已有数据库升级文章标签与目录位置) before starting the new backend.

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

    docker compose -f docker-compose.yml -f docker-compose.https.yml -f docker-compose.logging.yml up -d --no-deps --force-recreate frontend

For local builds also include `-f docker-compose.build.yml` before the HTTPS file. Always include the HTTPS overlay when upgrading/recreating the frontend or HTTPS will be removed. See [Nginx HTTPS configuration](https://nginx.org/en/docs/http/configuring_https_servers.html).

## Build the current checkout

    .\compose-up.ps1 -BuildLocal

    ./compose-up.sh --build-local

docker-compose.build.yml replaces the published images with multi-stage source builds. Java, Node.js, Maven, and npm are not required on the host.

## Existing MySQL and Elasticsearch

External dependency mode starts the backend, frontend, Redis, and Draw.io. Import the base, RBAC and module schemas
into an existing empty MySQL database. Run the following from `deploy`, with `sh` and the `mysql` client available.
On Windows, WSL can provide the shell and client.

    sh ./mysql/init-external.sh arte --host=db.example.com --user=deploy_admin --password --ssl-mode=REQUIRED

Replace `arte` with the target database and use an account with permission to initialize its schema. Provide a reachable
Elasticsearch instance before starting the stack. Article indexing and search are enabled by default and require
`analysis-ik` matching the external Elasticsearch version. The backend imports `spring.r2dbc.*`, `elasticsearch.*`, the
article Elasticsearch namespace and the AI conversation search aliases, generation prefix and synchronization generation
from `backend/profile/app.properties` in a source checkout by default. Compose manages container secrets and storage
paths.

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

## Mount a BGE Large model

Place the ONNX weights and tokenizer in the same host directory, such as `deploy/models`. Use their actual filenames in `.env`.

```dotenv
ARTE_AI_LOCAL_EMBEDDING_PROVIDER=bge-large
ARTE_AI_LOCAL_EMBEDDING_MODEL_DIR=./models
ARTE_AI_LOCAL_EMBEDDING_MODEL_URI=file:/app/models/model.onnx
ARTE_AI_LOCAL_EMBEDDING_TOKENIZER_URI=file:/app/models/tokenizer.json
```

Run `./compose-up.sh --embedding-models` on Linux or macOS or `.\compose-up.ps1 -EmbeddingModels` on Windows.
The option mounts an existing host directory read-only at `/app/models`. It works with external dependency,
local build and HTTPS options. When invoking Compose directly, append `-f docker-compose.embedding.yml`
after the applicable base file.

<a id="compose-env-reference"></a>

## `.env` reference

The tables cover all 52 entries in [`.env.example`](.env.example). Defaults are the values in the source checkout example.
Blank values follow the behavior listed in their rows. Uncomment the three optional entries when needed.
The example passwords and Kibana keys are for local testing. Set distinct values for each production deployment.
After editing `.env`, rerun the startup script for your deployment mode to apply the changes.

### Images, ports and runtime resources

| Variable | Default | Purpose and when it applies |
| --- | --- | --- |
| `ARTE_REGISTRY` | `ghcr.io/cylj126` | Registry and namespace for published images. Used when running published images. |
| `ARTE_IMAGE_NAME` | `ai-rich-text-editor` | Prefix for published image names. Compose appends the backend, frontend or Elasticsearch suffix. |
| `ARTE_VERSION` | `latest` | Tag for published ARTE images. A release bundle defaults to its own `sha-<full commit SHA>` tag. To override it, use a published tag available for the images in the stack. |
| `ARTE_BIND_ADDRESS` | `0.0.0.0` | Host bind address for the frontend HTTP port and optional HTTPS port. Use `127.0.0.1` for local-only access. |
| `ARTE_PORT` | `8000` | Host HTTP port mapped to port `8080` in the frontend container. |
| `ARTE_HTTPS_PORT` | `8443` | Host HTTPS port mapped to frontend port `8443` when the HTTPS overlay is loaded. |
| `ARTE_TLS_CERT_FILE` | `./certs/fullchain.pem` | Host path to the full PEM certificate chain. Used with HTTPS only. Relative paths are resolved from `deploy`. |
| `ARTE_TLS_KEY_FILE` | `./certs/privkey.pem` | Host path to the unencrypted PEM private key matching the certificate. Used with HTTPS only. Relative paths are resolved from `deploy`. |
| `TZ` | `Asia/Shanghai` | Time zone for containers that receive this variable, such as the backend and frontend. MySQL and the R2DBC connection settings control the database session time zone. |
| `JAVA_OPTS` | `-Xms512m -Xmx2g` | Backend JVM options in both Compose modes. JVM system properties can follow the heap options. |
| `ES_JAVA_OPTS` | `-Xms1g -Xmx1g` | JVM options for bundled Elasticsearch. Tune an external Elasticsearch instance in its own deployment. |

### Database and platform

| Variable                       | Default           | Purpose and when it applies                                                                                                                                                                                                                                          |
|--------------------------------|-------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `ARTE_BACKEND_CONFIG_FILE`     | Commented out     | Host configuration file for external dependency mode. Defaults to `../backend/profile/app.properties` in a source checkout. The entrypoint imports database and Elasticsearch connections and the specified article and AI conversation search isolation properties. |
| `MYSQL_DATABASE`               | `arte`            | Database created when bundled MySQL starts with an empty volume. The default backend R2DBC URL uses the same name.                                                                                                                                                   |
| `MYSQL_ROOT_PASSWORD`          | `arte_root_2026`  | Root password for bundled MySQL. Set on the first start with an empty volume and used by health checks.                                                                                                                                                              |
| `MYSQL_USER`                   | `arte`            | Application user created on the first start of bundled MySQL with an empty volume. The standard backend connects as this user.                                                                                                                                       |
| `MYSQL_PASSWORD`               | `arte_mysql_2026` | Password for the bundled MySQL application user. Set on the first start with an empty volume and used by the standard backend. Keep it in sync with the actual account password for an existing database.                                                            |
| `ARTE_DB_R2DBC_MAX_SIZE`       | `12`              | Maximum R2DBC connections per backend instance, shared by the API and background workers. Both modes pass this setting. The external file can override it directly with `spring.r2dbc.pool.max-size`.                                                                |
| `ARTE_DB_R2DBC_URL`            | Commented out     | R2DBC URL for the standard backend. When omitted, it connects to `MYSQL_DATABASE` at `mysql:3306`, requires TLS and uses the `Asia/Shanghai` session time zone. External dependency mode uses `spring.r2dbc.url` from the external file.                             |
| `ARTE_PLATFORM_OUTBOX_ENABLED` | `true`            | Enables delivery from the platform Outbox in both modes. Set it according to the platform event consumers you use.                                                                                                                                                   |

### Elasticsearch and Kibana

| Variable | Default | Purpose and when it applies |
| --- | --- | --- |
| `ELASTIC_PASSWORD` | `arte_elastic_2026` | Password for the `elastic` user in bundled Elasticsearch. Used by the standard backend and Kibana setup service. External dependency mode reads its Elasticsearch credentials from the external file. |
| `KIBANA_PASSWORD` | `arte_kibana_2026` | Password for the `kibana_system` service account. Used to initialize the account and connect to Elasticsearch when the standard stack runs the `observability` profile. |
| `KB_ENC_KEY` | `arte-encrypted-saved-objects-key-2026` | Kibana encryption key for saved objects. Used with the `observability` profile. Keep it stable for the deployment. |
| `KB_REPORTING_KEY` | `arte-reporting-encryption-key-2026` | Kibana encryption key for reporting jobs. Used with the `observability` profile. Keep it stable for the deployment. |
| `KB_SEC_KEY` | `arte-security-encryption-key-2026` | Kibana encryption key for security sessions. Used with the `observability` profile. Keep it stable for the deployment. |
| `KIBANA_BIND_ADDRESS` | `127.0.0.1` | Host bind address for Kibana. Used only with the `observability` profile. |
| `KIBANA_PORT` | `5601` | Host port mapped to port `5601` in the Kibana container. Used only with the `observability` profile. |

### Article and AI features

| Variable                                    | Default  | Purpose and when it applies                                                                                                                                                         |
|---------------------------------------------|----------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `ARTE_AI_ENABLED`                           | `true`   | Main AI switch. The backend entrypoint requires `ARTE_MODEL_CREDENTIAL_KEY` when enabled. Basic article writing has its own switch.                                                 |
| `ARTE_ARTICLE_WRITING_ENABLED`              | `true`   | Enables the article workspace and basic SQL search. Article AI also requires `ARTE_AI_ENABLED=true`.                                                                                |
| `ARTE_ARTICLE_CANVAS_ENABLED`               | `true`   | Enables article canvas and handwriting when article writing is enabled. Canvas AI also requires AI to be enabled.                                                                   |
| `ARTE_ARTICLE_MCP_ENABLED`                  | `true`   | Enables the article MCP service and tools at `/arte/mcp`. Requires article writing and AI.                                                                                          |
| `ARTE_ARTICLE_SEARCH_ELASTICSEARCH_ENABLED` | `true`   | Enables Elasticsearch indexing and related article search. Requires article writing and a reachable Elasticsearch instance.                                                         |
| `ARTE_ARTICLE_SEARCH_SEMANTIC_ENABLED`      | `true`   | Enables semantic article search. Requires article writing, Elasticsearch indexing, AI and a working local embedding provider.                                                       |
| `ARTE_ARTICLE_SEARCH_CHAT_ENABLED`          | Unset    | Set to `true` or `false` to override `arte.article.search.chat.enabled`. Omit it to use the backend configuration.                                                                  |
| `ARTE_ARTICLE_SEARCH_FALLBACK_MODE`         | `LEGACY` | Controls automatic SQL fallback for private keyword search. `LEGACY` preserves existing behavior, `REJECT` returns HTTP 503, and `LIMITED` applies the per-instance settings below. |
| `ARTE_ARTICLE_SEARCH_FALLBACK_CONCURRENCY`  | Empty    | Required in `LIMITED` mode. Maximum automatic SQL fallbacks in flight per application instance.                                                                                     |
| `ARTE_ARTICLE_SEARCH_FALLBACK_INTERVAL`     | Empty    | Required in `LIMITED` mode. Minimum time between fallback starts per instance, expressed as a Spring duration such as `2s`.                                                         |
| `ARTE_AI_AUTOMATION_ENABLED`                | `true`   | Enables the AI workflow runtime when AI is enabled. The workflow entry in the article workspace also requires article writing.                                                      |
| `ARTE_AI_AUTOMATION_AGENT_ENABLED`          | `true`   | Enables the evidence review agent. Requires AI and AI automation.                                                                                                                   |

### AI events, embeddings and workers

| Variable | Default | Purpose and when it applies |
| --- | --- | --- |
| `ARTE_AI_EVENTS_TRANSPORT` | `local` | AI event notification transport. `local` publishes within a process. `redis` reuses the application's Redis client for delivery across instances. Used when AI is enabled. |
| `ARTE_AI_LOCAL_EMBEDDING_PROVIDER` | `bge-small` | Uses the packaged BGE Small model when AI is enabled. Set it to an empty value to disable local embeddings, or select `bge-large` for a mounted model and tokenizer. |
| `ARTE_AI_LOCAL_EMBEDDING_MODEL_DIR` | Commented out | Host directory used by the Embedding overlay. Defaults to `./models` relative to `deploy` and mounts read-only at `/app/models`. |
| `ARTE_AI_LOCAL_EMBEDDING_MODEL_URI` | Blank | URI for `bge-large` model weights. Use a local file readable in the container, such as `file:/app/models/model.onnx` after mounting it. |
| `ARTE_AI_LOCAL_EMBEDDING_TOKENIZER_URI` | Blank | URI for the `bge-large` tokenizer. Use a local file readable in the container, such as `file:/app/models/tokenizer.json` after mounting it. |
| `ARTE_AI_LOCAL_EMBEDDING_GPU_DEVICE_ID` | `-1` | Compute device for `bge-large`. `-1` selects the CPU. A GPU-capable runtime can use a device index such as `0`. |
| `ARTE_AI_EXECUTION_SCHEDULING_TOOL_MANIFEST` | Blank | Reviewed SHA-256 digest of the tool discovery manifest. An AI worker can claim tool tasks when this value matches its discovery digest. |

### Login and model credentials

| Variable | Default | Purpose and when it applies |
| --- | --- | --- |
| `ARTE_MODEL_CREDENTIAL_KEY` | Blank | Encryption key for model provider credentials in the database. Required with AI enabled. Supply a Base64-encoded 16-byte SM4 key and keep the original key for an existing database. |
| `JWT_BASE64_SECRET_KEY` | Blank | JWT signing key. When left blank, the backend generates a random 64-byte key on first start and saves it in `backend-secrets`. An explicit value must encode at least 64 bytes in Base64. |
| `JWT_DEFAULT_PASSWORD` | Blank | Initial password used when administrators create new users. Set it before using that operation. |
| `SECURITY_SM2_PRIVATE_KEY` | Blank | SM2 private key for login. When left blank, the backend generates and persists a key pair on first start. An explicit hexadecimal private key can be used to derive the public key. |
| `SECURITY_SM2_PUBLIC_KEY` | Blank | SM2 public key for login. Leave it blank to derive it from the private key. An explicit value must match the private key in use. |

### Nginx and news outbound proxy

| Variable | Default | Purpose and when it applies |
| --- | --- | --- |
| `NGINX_SERVER_NAME` | `_` | The frontend Nginx `server_name`. Set it for the domain used to access the frontend over HTTP or HTTPS. |
| `NGINX_CLIENT_MAX_BODY_SIZE` | `50m` | General Nginx request body limit. The attachment `completeUpload` route has its own `512m` limit. Outer proxies and the application can impose additional limits. |
| `NGINX_ROOT_REDIRECT` | `/Article` | Redirect target returned by the frontend for `/`. |
| `NGINX_SPA_FALLBACK` | `/Welcome/index.html` | HTML path inside the frontend image used when a route has no matching static file. |
| `HTTP_PROXY_HOST` | Blank | HTTP proxy host for the backend news fetcher. Set a host reachable from the container and a matching port for news sources that require a proxy. |
| `HTTP_PROXY_PORT` | `0` | HTTP proxy port for the backend news fetcher. Use a port from `1` through `65535` when configuring a proxy. |

### ICP filing

Both deployment modes read these optional settings from `deploy/.env`. Leave the entries in `.env.example` blank.

| Variable | Default | Purpose |
| --- | --- | --- |
| `ARTE_ICP_NUMBER` | Blank | Full ICP filing number, including the website suffix. |
| `ARTE_ICP_DOMAINS` | Blank | Comma-separated hostnames such as `example.com,www.example.com`. Omit schemes, ports and paths. |

The link appears on the login page, home page, article list and expanded sidebar only when both values are present
and the hostname matches a listed entry exactly. Matching ignores case and surrounding whitespace. List subdomains separately.
The frontend container writes only these two public values to `/scripts/arte-icp.js` on startup. Bypass caching for this path in any
outer proxy or CDN. For local development, see the [frontend guide](../frontend/README.zh-CN.md#本地预览-icp-备案号).

Upgrade to a frontend image with this feature once. For later edits, recreate the frontend container from `deploy/` and
refresh the page. No rebuild is needed. A plain restart leaves the container's environment unchanged.

```sh
# Bundled services with a published image
docker compose -f docker-compose.yml -f docker-compose.logging.yml up -d --no-deps --no-build --force-recreate frontend
# External services with a published image
docker compose -f docker-compose.external.yml -f docker-compose.logging.yml up -d --no-deps --no-build --force-recreate frontend
```

Keep the original project name and overlays. For local images, include `-f docker-compose.build.yml` or
`-f docker-compose.external.build.yml` after the base file. Keep `-f docker-compose.https.yml` when using HTTPS.

## Upgrade and operate

### Fresh database with historical data

For the S1a release, initialize the new database from the deploy manifest that matches the application build. Import
historical data from a fixed source snapshot using
the [migration tool](../materials/migration/README.md#新库发布与历史导入).
Configure a separate Redis session namespace for the new application. Complete import verification and validate
login, authorization, and session revocation before opening the new application to users.

### Account session readiness

For an existing database, run `./mysql/upgrade-rbac-sessions.sh --check DB [mysql client options]` before deployment.
Use a MySQL client option file for credentials. The check reads the account security epoch, its nonnegative constraint,
and the structured audit column from the schema. Fresh databases receive these definitions from the initialization
manifest.

All nodes must use the same `ARTE_RBAC_SESSION_NAMESPACE` and single-login configuration. Compose checks each node over
loopback for access to the account and audit columns on writable MySQL and for Redis session script access. The Redis
ACL must permit the probe key in the `v2:` session namespace. On a closed test ingress, verify that fresh login works
and a committed password change revokes sessions on both nodes.

After restoring an older database backup, reconcile account security facts and use a fresh session namespace on all
nodes before resuming traffic. Leave the affected ingress closed if the authoritative facts cannot be verified.

    docker compose pull
    docker compose -f docker-compose.yml -f docker-compose.logging.yml up -d --wait
    docker compose ps
    docker compose logs -f backend
    docker compose down

docker compose down -v permanently removes the database (including local attachments), indexes and generated security keys.

On its first start with an empty mysql-data volume, MySQL initializes the database named by `MYSQL_DATABASE`.

For article attachments, the bundled Nginx template accepts up to 512 MiB on `/arte/article/attachments/completeUpload`
and streams `/arte/article/attachments/read` with response buffering disabled. Apply the same route settings on any
additional reverse proxy. The [AC3 attachment guide](../backend/arte-article/AC3.md#私有附件上传和下载) covers MySQL
upgrades, private Qiniu storage, and download behavior.

## Container log rotation

The startup scripts load [`docker-compose.logging.yml`](docker-compose.logging.yml) for both bundled and external dependency deployments. Docker uses `json-file` for standard output and standard error from `backend`, `frontend`, `redis`, and `drawio`. Each log file rotates at `20m`, with up to `5` files per container. Application logging settings control the files written to the `backend-logs` volume.

When invoking Compose directly, append `-f docker-compose.logging.yml` after your existing Compose files. With source builds, `up --build` applies the logging settings when it creates or recreates the containers after building the images. When upgrading an existing deployment, rerun the original startup command with the same project name and other overlays. Compose recreates containers whose logging settings have changed, which may briefly interrupt those services.

Check the running container's logging configuration after deployment:

```sh
docker inspect --format '{{.Name}} {{json .HostConfig.LogConfig}}' CONTAINER_NAME
```

## Image publishing

.github/workflows/docker-publish.yml publishes:

- ghcr.io/cylj126/ai-rich-text-editor-backend
- ghcr.io/cylj126/ai-rich-text-editor-frontend
- ghcr.io/cylj126/ai-rich-text-editor-elasticsearch

Release tags include the full version, major/minor version, latest, and commit SHA. Builds include SBOM and provenance attestations. After the first release, set all three GitHub Packages to Public so anonymous Compose pulls work.
