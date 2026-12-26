# Runs once on an empty data directory (postgres image entrypoint), and can be
# run by hand in the running pod. Creates the read-only role for backups.
psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" \
  -v bk_user="$BACKUP_DB_USERNAME" -v bk_pass="$BACKUP_DB_PASSWORD" <<'EOSQL'
CREATE ROLE :"bk_user" LOGIN PASSWORD :'bk_pass' IN ROLE pg_read_all_data;
EOSQL
