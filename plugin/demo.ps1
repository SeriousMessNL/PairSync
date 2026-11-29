param(
    [Parameter(Mandatory)][ValidateSet('A','B')][string] $Instance,
    [switch] $Exercise,
    [switch] $ProjectExercise,
    [switch] $PresenceExercise,
    [switch] $UiExercise,
    [switch] $UiRestart,
    [string] $IdeHome = "$env:LOCALAPPDATA\Programs\RustRover",
    [string] $SandboxRoot = "$env:TEMP\PairSync-demo"
)
$ErrorActionPreference = 'Stop'
if (@($Exercise, $ProjectExercise, $PresenceExercise, $UiExercise, $UiRestart).Where({ $_ }).Count -gt 1) { throw 'Choose one exercise mode.' }
$root = [IO.Path]::GetFullPath((Join-Path $SandboxRoot $Instance))
$project = Join-Path $root 'rust-project'
$info = Get-Content -Raw -LiteralPath (Join-Path $IdeHome 'product-info.json') | ConvertFrom-Json
if ($info.buildNumber -ne '263.7307.313') { throw 'This demo targets RustRover 2026.3.1 (263.7307.313).' }
$zip = Join-Path $PSScriptRoot 'build\distributions\plugin-0.1.0-SNAPSHOT.zip'
if (!(Test-Path -LiteralPath $zip)) { throw 'Run .\gradlew.bat :plugin:buildPlugin first.' }
if ($UiRestart) {
    if ($Instance -ne 'A' -or !(Test-Path -LiteralPath (Join-Path $SandboxRoot 'A-settings-applied'))) {
        throw 'Use -UiRestart A with a completed UI exercise sandbox.'
    }
} elseif (Test-Path -LiteralPath $root) { throw "Sandbox already exists. Use a fresh -SandboxRoot to keep prior files intact." }
if (!$UiRestart) {
    foreach ($sub in 'config','system','plugins','log','rust-project\src') {
        [void][IO.Directory]::CreateDirectory((Join-Path $root $sub))
    }
    Expand-Archive -LiteralPath $zip -DestinationPath (Join-Path $root 'plugins')
    [IO.File]::WriteAllText((Join-Path $project 'Cargo.toml'), "[package]`nname = `"pairsync_demo`"`nversion = `"0.1.0`"`nedition = `"2021`"`n")
    [IO.File]::WriteAllText((Join-Path $project 'src/main.rs'), "fn main() {`n    let value = 1;`n    println!(`"{value}`");`n}`n")
}
$options = Join-Path $root 'demo.vmoptions'
$lines = @(Get-Content -LiteralPath (Join-Path $IdeHome 'bin/rustrover64.exe.vmoptions'))
$newExercise = $Exercise -or $ProjectExercise -or $PresenceExercise -or $UiExercise
if (($ProjectExercise -or $PresenceExercise -or $UiExercise) -and $Instance -eq 'A') {
    $second = "pub const EXAMPLE: u32 = 10;`n"
    if ($PresenceExercise) { $second += (1..200 | ForEach-Object { "// Shared line $_`n" }) -join '' }
    [IO.File]::WriteAllText((Join-Path $project 'src/second.rs'), $second)
    [IO.File]::WriteAllBytes((Join-Path $project 'data.bin'), [byte[]](0..255))
}
if ($Exercise -or $ProjectExercise -or $PresenceExercise -or $UiExercise -or $UiRestart) {
    $helper = Join-Path $PSScriptRoot 'build/libs/sandbox-exercise.jar'
    $dest = [IO.Directory]::CreateDirectory((Join-Path $root 'plugins/exercise/lib'))
    Copy-Item -LiteralPath $helper -Destination $dest.FullName
    if ($newExercise) { $lines += "-Dpairsync.newSandboxProject=$project" }
    if ($UiRestart) { $lines += "-Dpairsync.uiRestart=$Instance" }
    elseif ($UiExercise) { $lines += "-Dpairsync.uiExercise=$Instance" }
    elseif ($PresenceExercise) { $lines += "-Dpairsync.presenceExercise=$Instance" }
    elseif ($ProjectExercise) { $lines += "-Dpairsync.projectExercise=$Instance" }
    else { $lines += "-Dpairsync.exercise=$Instance" }
}
foreach ($sub in 'config','system','plugins','log') {
    $lines += "-Didea.$sub.path=$(Join-Path $root $sub)"
}
[IO.File]::WriteAllLines($options, [string[]]$lines)
$previous = $env:RUSTROVER_VM_OPTIONS
try {
    $env:RUSTROVER_VM_OPTIONS = $options
    if ($newExercise) {
        $process = Start-Process -FilePath (Join-Path $IdeHome 'bin/rustrover64.exe') -PassThru
    } else {
        $process = Start-Process -FilePath (Join-Path $IdeHome 'bin/rustrover64.exe') -ArgumentList ('"' + $project + '"') -PassThru
    }
    Write-Host "Started RustRover $Instance (PID $($process.Id)) with project $project"
} finally {
    $env:RUSTROVER_VM_OPTIONS = $previous
}
