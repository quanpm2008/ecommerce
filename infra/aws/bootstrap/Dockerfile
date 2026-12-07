FROM python:3.12-slim-bookworm

RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates curl postgresql-client unzip \
    && rm -rf /var/lib/apt/lists/* \
    && curl -fsSLo /tmp/awscliv2.zip https://awscli.amazonaws.com/awscli-exe-linux-x86_64.zip \
    && unzip -q /tmp/awscliv2.zip -d /tmp \
    && /tmp/aws/install \
    && rm -rf /tmp/aws /tmp/awscliv2.zip

COPY scripts/aws/bootstrap-db.py /app/bootstrap-db.py
COPY infra/aws/sql/product-base.sql /app/product-base.sql
RUN chmod 0555 /app/bootstrap-db.py && chmod 0444 /app/product-base.sql
USER 10001:10001
ENTRYPOINT ["python3", "/app/bootstrap-db.py"]
