#!/usr/bin/env bash
set -euo pipefail

# The MySQL image's initialization server listens on its Unix socket only.
export MYSQL_HOST=localhost
export MYSQL_USER=root
export MYSQL_PASSWORD="${MYSQL_ROOT_PASSWORD:?MYSQL_ROOT_PASSWORD is required}"
export MIGRATE_CLIENT=mysql

exec /opt/admin-platform/scripts/db-migrate.sh
