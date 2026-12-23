#!/bin/bash
set -euo pipefail
psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" <<'SQL'
CREATE ROLE identity_app LOGIN PASSWORD 'smoke-only';
CREATE ROLE product_app LOGIN PASSWORD 'smoke-only';
CREATE ROLE cart_app LOGIN PASSWORD 'smoke-only';
CREATE ROLE order_app LOGIN PASSWORD 'smoke-only';
CREATE ROLE payment_app LOGIN PASSWORD 'smoke-only';
CREATE ROLE finance_app LOGIN PASSWORD 'smoke-only';
CREATE ROLE notification_app LOGIN PASSWORD 'smoke-only';
CREATE ROLE simulator_app LOGIN PASSWORD 'smoke-only';
CREATE ROLE assistant_app LOGIN PASSWORD 'smoke-only';
CREATE SCHEMA identity AUTHORIZATION identity_app;
CREATE SCHEMA cart AUTHORIZATION cart_app;
CREATE SCHEMA orders AUTHORIZATION order_app;
CREATE SCHEMA payment_service AUTHORIZATION payment_app;
CREATE SCHEMA finance AUTHORIZATION finance_app;
CREATE SCHEMA notification AUTHORIZATION notification_app;
CREATE SCHEMA payment_simulator AUTHORIZATION simulator_app;
CREATE SCHEMA assistant AUTHORIZATION assistant_app;
GRANT CREATE ON SCHEMA public TO product_app;
-- The first Payment migration declares its schema before runtime CREATE is revoked.
GRANT CREATE ON DATABASE ecommerce TO payment_app;
SQL
psql -v ON_ERROR_STOP=1 --username product_app --dbname "$POSTGRES_DB" -f /smoke/product-base.sql
