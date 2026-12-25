# Runs the T9 load test against the running compose stack. Takes about a minute.
$root = Split-Path -Parent $PSScriptRoot
$token = if ($env:GATEWAY_ADMIN_TOKEN) { $env:GATEWAY_ADMIN_TOKEN } else { "local-admin-token" }
docker run --rm --network budget-gateway_default -v "${root}/load:/load:ro" `
    -e GATEWAY_URL=http://gateway:8080 -e ADMIN_TOKEN=$token grafana/k6 run --quiet /load/overhead.js
exit $LASTEXITCODE
