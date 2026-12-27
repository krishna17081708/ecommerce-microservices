#!/bin/bash
# Runs once when the MySQL volume is empty.
# One MySQL server, one database per service, and one user per service that can touch ONLY its own database.
# That keeps the "database per service" rule enforced by MySQL itself, while using one container to save memory.
set -euo pipefail

for svc in order inventory payment notification auth admin; do
  mysql -uroot -p"$MYSQL_ROOT_PASSWORD" <<SQL
CREATE DATABASE IF NOT EXISTS ${svc}_db CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE USER IF NOT EXISTS '${svc}_svc'@'%' IDENTIFIED BY '${SERVICE_DB_PASSWORD}';
GRANT ALL PRIVILEGES ON ${svc}_db.* TO '${svc}_svc'@'%';
SQL
done
mysql -uroot -p"$MYSQL_ROOT_PASSWORD" -e "FLUSH PRIVILEGES;"
echo "Created databases and users for: order inventory payment notification auth admin"
