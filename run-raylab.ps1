$ErrorActionPreference = 'Continue'

$gradleRoot = Join-Path $env:USERPROFILE '.gradle\wrapper\dists\gradle-9.8.2-bin'
$gradleCommand = Get-ChildItem -Path $gradleRoot -Recurse -Filter 'gradle.bat' -ErrorAction SilentlyContinue |
    Select-Object -First 1 -ExpandProperty FullName

if (-not $gradleCommand) {
    Write-Host 'Gradle 9.8.2 was not found in the expected Gradle wrapper cache.' -ForegroundColor Red
    Write-Host "Expected folder: $gradleRoot"
    Write-Host 'You can run the project with another installed Gradle 9.8.2+ by editing this script.'
    exit 1
}

Push-Location $PSScriptRoot
try {
    Write-Host "Using Gradle: $gradleCommand"
    & $gradleCommand clean run --stacktrace --console=plain 2>&1 | Tee-Object '.\raylab-error.txt'
    $buildExitCode = $LASTEXITCODE
    if ($buildExitCode -ne 0) {
        Write-Host "RayLab exited with code $buildExitCode. See raylab-error.txt." -ForegroundColor Red
        exit $buildExitCode
    }
}
finally {
    Pop-Location
}
