# Runs once on an empty data directory (postgres image entrypoint).
# Creates Keycloak's role and database from the keycloak-runtime Secret.
psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" \
  -v kc_user="$KC_DB_USERNAME" -v kc_pass="$KC_DB_PASSWORD" <<'EOSQL'
CREATE ROLE :"kc_user" LOGIN PASSWORD :'kc_pass';
CREATE DATABASE keycloak OWNER :"kc_user";
EOSQL
