# Runs once on an empty data directory (postgres image entrypoint), and can be
# run by hand in the running pod. Creates the app's own role (no superuser).
psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" \
  -v app_user="$APP_DB_USERNAME" -v app_pass="$APP_DB_PASSWORD" -v db="$POSTGRES_DB" <<'EOSQL'
CREATE ROLE :"app_user" LOGIN PASSWORD :'app_pass';
GRANT CREATE ON DATABASE :"db" TO :"app_user";
EOSQL
