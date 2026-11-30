#!/usr/bin/env sh

# 从项目根目录启动：sh deploy/start-external-local.sh
# 使用外部依赖并从本地源码构建镜像；同一 Compose 项目已有容器时会按需重建。
# 连接同一数据库的其他后端节点需使用一致的调度配置和工具清单。

set -eu

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
export COMPOSE_PROJECT_NAME="${COMPOSE_PROJECT_NAME:-arte-profile-try}"
exec sh "$SCRIPT_DIR/compose-up.sh" --external --build-local "$@"
