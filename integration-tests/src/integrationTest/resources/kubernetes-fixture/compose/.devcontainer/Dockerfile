FROM mcr.microsoft.com/devcontainers/base:bookworm AS dev
ARG GREETING
RUN echo "$GREETING" > /etc/orchard-e2e-compose
# A number with no /etc/passwd entry, which the pod's own user then is.
USER 1001

# Fails a build that ignores the target.
FROM dev AS unused
RUN false
