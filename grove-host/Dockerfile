FROM docker:dind@sha256:2e5afaf0dca61bfd7da2939d4d446772b9fdcd2f9da0d18a4613d4a454dfb30c

# Must equal orchard.nursery.devcontainer-cli.version (GroveHostImagePinTest).
ARG DEVCONTAINER_CLI_VERSION=0.93.0
ARG VERSION=unknown
ARG REVISION=unknown
ARG BASE_DIGEST=unknown

LABEL org.opencontainers.image.source="https://github.com/orchard-cde/orchard" \
      org.opencontainers.image.version="${VERSION}" \
      org.opencontainers.image.revision="${REVISION}" \
      org.opencontainers.image.base.digest="${BASE_DIGEST}"

# coreutils and setpriv replace BusyBox applets, which cannot do what PodCommandRunner asks of them.
RUN apk add --no-cache coreutils git nodejs npm openssh-client setpriv \
    && npm install -g "@devcontainers/cli@${DEVCONTAINER_CLI_VERSION}" \
    && npm cache clean --force \
    && addgroup -g 1000 orchard \
    && adduser -D -u 1000 -G orchard orchard \
    && addgroup orchard docker

COPY --chmod=0755 entrypoint.sh /usr/local/bin/orchard-entrypoint.sh

# The base entrypoint adds a TCP listener to dockerd when it is given no command; drop it.
ENTRYPOINT []
CMD ["/usr/local/bin/orchard-entrypoint.sh"]
