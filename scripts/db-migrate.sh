#!/usr/bin/env bash
set -euo pipefail
export LC_ALL=C

repo_root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
migrations_dir="${DB_MIGRATIONS_DIR:-$repo_root/db/migrations}"
modules_dir="${DB_MIGRATION_MODULES_DIR:-$migrations_dir/modules}"
database="${MYSQL_DATABASE:?MYSQL_DATABASE is required}"
user="${MYSQL_USER:?MYSQL_USER is required}"
port="${MYSQL_PORT:-3306}"
export MYSQL_PWD="${MYSQL_PASSWORD:-}"

die() {
  printf '%s\n' "$*" >&2
  exit 1
}

case "${MIGRATE_CLIENT:-auto}" in
  auto)
    if command -v mysql >/dev/null 2>&1; then
      client=mysql
    else
      client=compose
    fi
    ;;
  mysql|compose) client="$MIGRATE_CLIENT" ;;
  *) die 'MIGRATE_CLIENT must be auto, mysql, or compose' ;;
esac

case "$client" in
  mysql)
    command -v mysql >/dev/null 2>&1 || die 'mysql CLI is unavailable'
    host="${MYSQL_HOST:-127.0.0.1}"
    mysql_cmd=(mysql)
    ;;
  compose)
    command -v docker >/dev/null 2>&1 || die 'mysql CLI and Docker Compose are unavailable'
    host="${MYSQL_HOST:-localhost}"
    mysql_cmd=(docker compose -f "$repo_root/deploy/docker-compose.yml" exec -T -e MYSQL_PWD mysql mysql)
    ;;
esac
mysql_cmd+=(--batch --raw --skip-column-names --unbuffered --skip-force --skip-reconnect --default-character-set=utf8mb4
  "--host=$host" "--port=$port" "--user=$user" "--database=$database")

shopt -s nullglob
migrations=("$migrations_dir"/V*.sql)
(( ${#migrations[@]} > 0 )) || die 'No versioned SQL migrations found'

# Fixed-width versions make the C-locale glob order numeric.
declare -A descriptions checksums applied
versions=()
for migration in "${migrations[@]}"; do
  filename="${migration##*/}"
  [[ "$filename" =~ ^(V[0-9]{3})__([a-zA-Z0-9_]+)\.sql$ ]] || die "Invalid migration filename: $filename"
  version="${BASH_REMATCH[1]}"
  description="${BASH_REMATCH[2]}"
  (( ${#description} <= 255 )) || die "Migration description is too long: $filename"
  [[ ! ${checksums[$version]+present} ]] || die "Duplicate migration version: $version"
  checksum="$(sha256sum < "$migration")"
  versions+=("$version")
  descriptions[$version]="$description"
  checksums[$version]="${checksum%% *}"
done
[[ "${versions[0]}" == V001 ]] || die 'Missing initial migration V001'

# Keep the lock, discovery, scripts and ledger updates on one MySQL connection.
coproc MIGRATION_SESSION { exec "${mysql_cmd[@]}"; }
session_pid="$MIGRATION_SESSION_PID"
exec {sql_in}>&"${MIGRATION_SESSION[1]}" {sql_out}<&"${MIGRATION_SESSION[0]}"
original_in="${MIGRATION_SESSION[1]}"
original_out="${MIGRATION_SESSION[0]}"
exec {original_in}>&- {original_out}<&-

finish() {
  exec {sql_in}>&- {sql_out}<&-
  wait "$session_pid" || return "$?"
}
trap 'finish || true' EXIT

send_sql() {
  printf '%s\n' "$1" >&"$sql_in"
}

read_row() {
  IFS= read -r -u "$sql_out" row || die 'MySQL stopped before completing migration'
}

send_sql "SET time_zone = '+00:00';
SET @migration_lock = SHA2(CONCAT('admin-platform:migrations:', DATABASE()), 256);
SELECT GET_LOCK(@migration_lock, 30);"
read_row
[[ "$row" == 1 ]] || die 'Unable to acquire the database migration lock'

send_sql "SELECT COUNT(*) FROM information_schema.tables
WHERE table_schema = DATABASE() AND table_name = 'schema_migrations' AND table_type = 'BASE TABLE';"
read_row
case "$row" in
  1)
    send_sql "SELECT COUNT(*) FROM information_schema.columns
    WHERE table_schema = DATABASE() AND table_name = 'schema_migrations' AND column_name = 'module';"
    read_row
    case "$row" in
      1)
        send_sql "SELECT module, version, checksum FROM schema_migrations ORDER BY module, version; SELECT 'END OF MIGRATION HISTORY';"
        read_row
        while [[ "$row" != 'END OF MIGRATION HISTORY' ]]; do
          IFS=$'\t' read -r mod version checksum <<< "$row"
          [[ "$mod" =~ ^[a-z0-9][a-z0-9_-]{0,31}$ && "$version" =~ ^V[0-9]{3}$ && "$checksum" =~ ^[a-f0-9]{64}$ ]] || die 'Invalid schema_migrations record'
          applied["$mod:$version"]="$checksum"
          read_row
        done
        ;;
      0)
        send_sql "SELECT version, checksum FROM schema_migrations ORDER BY version; SELECT 'END OF MIGRATION HISTORY';"
        read_row
        while [[ "$row" != 'END OF MIGRATION HISTORY' ]]; do
          IFS=$'\t' read -r version checksum <<< "$row"
          [[ "$version" =~ ^V[0-9]{3}$ && "$checksum" =~ ^[a-f0-9]{64}$ ]] || die 'Invalid schema_migrations record'
          applied["legacy:$version"]="$checksum"
          read_row
        done
        ;;
      *) die 'Could not determine whether schema_migrations.module exists' ;;
    esac
    ;;
  0) ;;
  *) die 'Could not determine whether schema_migrations exists' ;;
esac

for version in "${versions[@]}"; do
  if [[ ${applied["legacy:$version"]+present} && "${applied["legacy:$version"]}" != "${checksums[$version]}" ]]; then
    # Accept the V002 recorded by installations that predate configurable bootstrap credentials.
    if [[ "$version" == V002 && "${applied["legacy:$version"]}" == 2f372c88c6ac065fb9b976b59d5151df0f67b46122f26cfc3b7c43808a2ffe28 &&
          "${checksums[$version]}" == 4ca9f3df0d2c46d9cdf2ecf8fb274cb9aa9d652cbfea4a4ea22005f76e50a58f ]]; then
      continue
    fi
    die "Checksum mismatch for legacy:$version"
  fi
done

if [[ ! ${applied["legacy:V002"]+present} ]]; then
  bootstrap_hash="${BOOTSTRAP_ADMIN_PASSWORD_HASH:-}"
  bcrypt_pattern='^\$2[aby]\$(0[4-9]|[12][0-9]|30)\$[./A-Za-z0-9]{53}$'
  [[ "$bootstrap_hash" =~ $bcrypt_pattern ]] || die 'Set BOOTSTRAP_ADMIN_PASSWORD_HASH to a BCrypt hash before applying V002'
  send_sql "SET @bootstrap_admin_password_hash = '$bootstrap_hash';"
fi

for index in "${!migrations[@]}"; do
  version="${versions[$index]}"
  if [[ ${applied["legacy:$version"]+present} ]]; then
    printf 'Skipped %s\n' "$version"
    continue
  fi

  send_sql 'START TRANSACTION;'
  cat -- "${migrations[$index]}" >&"$sql_in"
  send_sql "
INSERT INTO schema_migrations (version, description, checksum)
VALUES ('$version', '${descriptions[$version]//_/ }', '${checksums[$version]}');
COMMIT;
SELECT 'APPLIED legacy:$version';"
  read_row
  while [[ "$row" != "APPLIED legacy:$version" ]]; do
    read_row
  done
  applied["legacy:$version"]="${checksums[$version]}"
  printf 'Applied %s\n' "$version"
done

modules_csv="${DB_MIGRATION_MODULES:-}"
if [[ -n "$modules_csv" ]]; then
  send_sql "SELECT COUNT(*) FROM information_schema.columns
  WHERE table_schema = DATABASE() AND table_name = 'schema_migrations' AND column_name = 'module';"
  read_row
  [[ "$row" == 1 ]] || die 'schema_migrations.module column is missing; apply V012 before running modular migrations'

  declare -A seen_modules
  IFS=',' read -ra raw_modules <<< "$modules_csv"
  for raw_mod in "${raw_modules[@]}"; do
    mod="${raw_mod#"${raw_mod%%[![:space:]]*}"}"
    mod="${mod%"${mod##*[![:space:]]}"}"
    [[ -n "$mod" ]] || continue
    [[ "$mod" =~ ^[a-z0-9][a-z0-9_-]{0,31}$ ]] || die "Invalid migration module name: $mod"
    [[ "$mod" != 'legacy' ]] || die "Module name 'legacy' is reserved for root migrations"
    [[ ! ${seen_modules[$mod]+present} ]] || die "Duplicate module in DB_MIGRATION_MODULES: $mod"
    seen_modules[$mod]=1

    mod_dir="$modules_dir/$mod"
    [[ -d "$mod_dir" ]] || die "Migration directory not found for module $mod: $mod_dir"

    mod_migrations=("$mod_dir"/V*.sql)
    if (( ${#mod_migrations[@]} == 0 )); then
      printf 'No migrations found for module %s\n' "$mod"
      continue
    fi

    unset mod_descriptions mod_checksums
    declare -A mod_descriptions mod_checksums
    mod_versions=()
    for migration in "${mod_migrations[@]}"; do
      filename="${migration##*/}"
      [[ "$filename" =~ ^(V[0-9]{3})__([a-zA-Z0-9_]+)\.sql$ ]] || die "Invalid migration filename in module $mod: $filename"
      version="${BASH_REMATCH[1]}"
      description="${BASH_REMATCH[2]}"
      (( ${#description} <= 255 )) || die "Migration description is too long in module $mod: $filename"
      [[ ! ${mod_checksums[$version]+present} ]] || die "Duplicate migration version in module $mod: $version"
      checksum="$(sha256sum < "$migration")"
      mod_versions+=("$version")
      mod_descriptions[$version]="$description"
      mod_checksums[$version]="${checksum%% *}"
    done

    for version in "${mod_versions[@]}"; do
      if [[ ${applied["$mod:$version"]+present} && "${applied["$mod:$version"]}" != "${mod_checksums[$version]}" ]]; then
        die "Checksum mismatch for $mod:$version"
      fi
    done

    for index in "${!mod_migrations[@]}"; do
      version="${mod_versions[$index]}"
      if [[ ${applied["$mod:$version"]+present} ]]; then
        printf 'Skipped %s:%s\n' "$mod" "$version"
        continue
      fi

      send_sql 'START TRANSACTION;'
      cat -- "${mod_migrations[$index]}" >&"$sql_in"
      send_sql "
INSERT INTO schema_migrations (module, version, description, checksum)
VALUES ('$mod', '$version', '${mod_descriptions[$version]//_/ }', '${mod_checksums[$version]}');
COMMIT;
SELECT 'APPLIED $mod:$version';"
      read_row
      while [[ "$row" != "APPLIED $mod:$version" ]]; do
        read_row
      done
      applied["$mod:$version"]="${mod_checksums[$version]}"
      printf 'Applied %s:%s\n' "$mod" "$version"
    done
  done
fi

trap - EXIT
finish
