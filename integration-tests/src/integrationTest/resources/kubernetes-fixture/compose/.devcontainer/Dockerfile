FROM mcr.microsoft.com/devcontainers/base:bookworm AS dev
ARG GREETING
RUN echo "$GREETING" > /etc/orchard-e2e-compose

# Fails a build that ignores the target.
FROM dev AS unused
RUN false
