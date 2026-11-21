# syntax=docker/dockerfile:1
FROM docker.elastic.co/elasticsearch/elasticsearch:9.4.9@sha256:c8383efdb3af3bd32fad8604989d31db92c41f5d05fb85b52537cbe672dff8c2

ADD --chown=1000:0 --chmod=0644 --checksum=sha256:07b2868b6b7e9e034c587a8bde336a2357b27b7428b03e8c24082fd2baf85279 https://get.infini.cloud/elasticsearch/analysis-ik/9.4.9 /tmp/analysis-ik.zip
RUN bin/elasticsearch-plugin install --batch file:///tmp/analysis-ik.zip \
    && test "$(bin/elasticsearch-plugin list)" = analysis-ik \
    && rm /tmp/analysis-ik.zip

LABEL org.opencontainers.image.source="https://github.com/CYLJ126/ai-rich-text-editor" \
      org.opencontainers.image.licenses="MIT" \
      org.opencontainers.image.title="AIRichTextEditor Elasticsearch"
