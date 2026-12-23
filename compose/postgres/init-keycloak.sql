-- Runs once, when the bundled PostgreSQL volume is created.
-- Keycloak keeps its users here, so they survive container upgrades.
CREATE DATABASE keycloak;
