# Builds the WAR and (re)starts the Compose stack with a fresh app image.
#
# The Dockerfile only copies target/itsm-demo.war, it doesn't run Maven.
# "docker compose up --build" alone would package an old WAR: build it first.
#
#   .\scripts\compose-up.ps1                  # whole stack
#   .\scripts\compose-up.ps1 itsm-service     # only the app (Postgres and Keycloak keep running)

param([string[]]$Services = @())

$ErrorActionPreference = 'Stop'
Set-Location (Split-Path $PSScriptRoot)          # project root

docker info --format '{{.ServerVersion}}' | Out-Null
if ($LASTEXITCODE) { throw 'Docker is not running: start Docker Desktop first' }

mvn -q clean package                              # target/itsm-demo.war + target/dependency/postgresql.jar
if ($LASTEXITCODE) { throw 'maven failed' }

docker compose up -d --build @Services
if ($LASTEXITCODE) { throw 'docker compose up failed' }

docker compose ps
