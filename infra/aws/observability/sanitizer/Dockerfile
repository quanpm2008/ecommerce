ARG BASE_IMAGE
FROM ${BASE_IMAGE}
COPY config.yaml /etc/otelcol-contrib/config.yaml
ENV GOMEMLIMIT=128MiB GOMAXPROCS=2
