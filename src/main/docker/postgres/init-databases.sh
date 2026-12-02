#!/bin/sh
# Runs once, on the first start of an empty volume: one PostgreSQL instance,
# one database for the application and one for Keycloak.
set -e

psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname postgres <<SQL
CREATE DATABASE "$APP_DB_NAME";
CREATE DATABASE "$KEYCLOAK_DB_NAME";
SQL
