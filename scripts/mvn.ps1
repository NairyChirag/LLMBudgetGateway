# Runs Maven inside Docker, so no local Java is needed. Example: .\scripts\mvn.ps1 test
$root = Split-Path -Parent $PSScriptRoot
docker run --rm `
    -v "${root}:/work" -w /work `
    -v budget-gateway-m2:/root/.m2 `
    -v /var/run/docker.sock:/var/run/docker.sock `
    -e TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal `
    --add-host host.docker.internal:host-gateway `
    maven:3.9-eclipse-temurin-21 mvn -B -ntp @args
exit $LASTEXITCODE
