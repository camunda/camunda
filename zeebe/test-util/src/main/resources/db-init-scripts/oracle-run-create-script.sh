# Sourced by the container entrypoint, which has already created the database and the user.
sqlplus -s -L "${APP_USER}/\"${APP_USER_PASSWORD}\"@//localhost/${ORACLE_DATABASE}" <<SQL
WHENEVER SQLERROR EXIT FAILURE
@/tmp/oracle_master.sql
SQL
