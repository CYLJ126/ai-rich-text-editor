#!/usr/bin/env sh

# 从项目根目录停止并移除本地外部依赖部署：sh deploy/stop-external-local.sh
# 同时移除 HTTPS 配置中的服务：sh deploy/stop-external-local.sh --https
# 同时移除本地嵌入模型配置中的服务：sh deploy/stop-external-local.sh --embedding-models
# 同时使用 HTTPS 和本地嵌入模型配置：sh deploy/stop-external-local.sh --https --embedding-models
# 查看帮助：sh deploy/stop-external-local.sh --help
# 默认保留镜像和数据卷；仅操作对应 Compose 项目，不停止其他后端节点或外部依赖。

set -eu

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
cd "$SCRIPT_DIR"
export COMPOSE_PROJECT_NAME="${COMPOSE_PROJECT_NAME:-arte-profile-try}"

https=false
embedding_models=false

while [ "$#" -gt 0 ]; do
  case "$1" in
    --external|--build-local) ;;
    --https) https=true ;;
    --embedding-models) embedding_models=true ;;
    -h|--help)
      cat <<'EOF'
Usage: ./stop-external-local.sh [--external] [--build-local] [--https] [--embedding-models] [-- DOWN_OPTIONS]
Stops and removes the external Compose deployment started by ./start-external-local.sh.
Defaults to project arte-profile-try. Images and data volumes are preserved by default.
EOF
      exit 0
      ;;
    --)
      shift
      break
      ;;
    *)
      echo "Unknown option: $1. Use --help for usage." >&2
      exit 1
      ;;
  esac
  shift
done

set -- -f docker-compose.logging.yml down "$@"
if [ "$https" = true ]; then set -- -f docker-compose.https.yml "$@"; fi
if [ "$embedding_models" = true ]; then set -- -f docker-compose.embedding.yml "$@"; fi
exec docker compose -f docker-compose.external.yml -f docker-compose.external.build.yml "$@"
