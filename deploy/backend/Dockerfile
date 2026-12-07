FROM maven:3.9.11-eclipse-temurin-21 AS build
WORKDIR /workspace/backend

ARG BUILD_PROXY_HOST
ARG BUILD_PROXY_PORT=3128

COPY backend/ ./
# 部署镜像跳过测试编译和执行；测试应在独立验证中运行。
RUN --mount=type=cache,target=/root/.m2 \
    cp profile/app.properties.example profile/app.properties \
    && if [ -n "$BUILD_PROXY_HOST" ]; then \
         export MAVEN_OPTS="-Dhttp.proxyHost=$BUILD_PROXY_HOST -Dhttp.proxyPort=$BUILD_PROXY_PORT -Dhttps.proxyHost=$BUILD_PROXY_HOST -Dhttps.proxyPort=$BUILD_PROXY_PORT"; \
       fi \
    && mvn -B -ntp -pl arte-app -am package -Dmaven.test.skip=true

COPY deploy/backend/DeploymentSecrets.java /workspace/DeploymentSecrets.java
RUN app_jar=arte-app/target/arte-app-boot.jar \
    && provider_jar="$(jar tf "$app_jar" | sed -n '/^BOOT-INF\/lib\/bcprov-jdk18on-[0-9][^/]*\.jar$/p')" \
    && [ -n "$provider_jar" ] \
    && mkdir -p /workspace/bootstrap \
    && jar xf "$app_jar" "$provider_jar" \
    && mv "$provider_jar" /workspace/bootstrap/ \
    && javac -cp '/workspace/bootstrap/*' -d /workspace/bootstrap /workspace/DeploymentSecrets.java

FROM eclipse-temurin:21-jre-noble
WORKDIR /app

LABEL org.opencontainers.image.source="https://github.com/CYLJ126/ai-rich-text-editor" \
      org.opencontainers.image.licenses="MIT" \
      org.opencontainers.image.title="AIRichTextEditor Backend"

RUN sed -i 's@http://@https://@g' /etc/apt/sources.list.d/ubuntu.sources \
    && apt-get -o APT::Update::Error-Mode=any update \
    && apt-get install -y --no-install-recommends librsvg2-bin libheif-examples libheif-plugin-libde265 fonts-dejavu-core util-linux \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 10001 arte \
    && useradd --uid 10001 --gid 10001 --no-create-home --shell /usr/sbin/nologin arte \
    && mkdir -p /app/config /app/secrets /usr/local/data/log/AIRichTextEditor \
    && install -d -m 0700 -o arte -g arte /var/lib/arte/ai-images \
    && chown -R arte:arte /app /usr/local/data/log

COPY --from=build --chown=arte:arte /workspace/backend/arte-app/target/arte-app-boot.jar /app/arte-app-boot.jar
COPY --from=build /workspace/bootstrap/ /app/bootstrap/
COPY --chown=arte:arte deploy/backend/docker-entrypoint.sh /app/docker-entrypoint.sh
COPY --chown=arte:arte deploy/backend/filter-external-config.awk /app/filter-external-config.awk
RUN chmod +x /app/docker-entrypoint.sh

USER arte
ENV ARTE_LOG_PATH=/usr/local/data/log/AIRichTextEditor \
    ARTE_AI_IMAGES_LOCAL_ROOT=/var/lib/arte/ai-images
EXPOSE 12636

ENTRYPOINT ["/app/docker-entrypoint.sh"]
