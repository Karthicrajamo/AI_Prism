#!/usr/bin/env sh
# Starts Prism (gateway on :8080 + mock providers alpha :9001 and beta :9002).
# Frontend: in another terminal run  cd frontend && npm install && npm run dev
cd "$(dirname "$0")"
exec ./mvnw spring-boot:run
