FROM eclipse-temurin:25-jre@sha256:dfc3c9a1ed9f76349636383b3d207457dbf79738a392d6318a02a4f893931658

ARG PORTS
ARG VERSION=unknown
ARG REVISION=unknown
ARG BASE_DIGEST=unknown

LABEL org.opencontainers.image.source="https://github.com/orchard-cde/orchard" \
      org.opencontainers.image.version="${VERSION}" \
      org.opencontainers.image.revision="${REVISION}" \
      org.opencontainers.image.base.digest="${BASE_DIGEST}"

COPY app.jar /app/app.jar

USER 10001:10001

EXPOSE ${PORTS}

ENTRYPOINT ["java", "-jar", "/app/app.jar"]
