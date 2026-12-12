#!/bin/bash
set -e
psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" <<-EOSQL
    CREATE DATABASE users_db;
    CREATE DATABASE auth_db;
    CREATE DATABASE problems_db;
    CREATE DATABASE submissions_db;
    CREATE DATABASE contests_db;
    CREATE DATABASE leaderboard_db;
    CREATE DATABASE notifications_db;
EOSQL
