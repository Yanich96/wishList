#!/bin/sh
set -eu
umask 077

# Java is PID 1 in every container. A timestamp prevents later crashes from
# colliding with an existing java_pid1.hprof after a restart.
diagnostic_stamp=$(date -u +%Y%m%dT%H%M%S%N)
exec java \
  "-XX:HeapDumpPath=/app/diagnostics/heap-${diagnostic_stamp}.hprof" \
  "-XX:ErrorFile=/app/diagnostics/hs_err-${diagnostic_stamp}-%p.log" \
  -jar /app/wishlist-service.jar "$@"
