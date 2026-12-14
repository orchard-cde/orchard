FROM eclipse-temurin:25-jre@sha256:daac5882d913911e9e6a8636545b89fa774963a97a2f18f57825d288246ff15a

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
