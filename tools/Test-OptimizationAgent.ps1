param(
    [string]$AgentJar = (Join-Path $PSScriptRoot '../target/apocbr-agent.jar'),
    [string]$GameJar = 'Z:/SteamLibrary/steamapps/common/ProjectZomboid/projectzomboid.jar',
    [string]$GameHome = '',
    [string]$Jdk = (Join-Path $PSScriptRoot '../jdk'),
    [switch]$LegacyHotspots,
    [switch]$ZombieRelayOnly
)

$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$original = (Resolve-Path -LiteralPath $GameJar).Path
$jdkBin = (Resolve-Path -LiteralPath (Join-Path $Jdk 'bin')).Path
if (-not $GameHome) { $GameHome = Split-Path -Parent $original }
$runtimeHome = (Resolve-Path -LiteralPath $GameHome).Path
$run = Join-Path $repo ('target/optimization-validation/run-' + [guid]::NewGuid().ToString('N'))
$classes = Join-Path $run 'classes'
New-Item -ItemType Directory -Path $classes -Force | Out-Null
$agent = Join-Path $run 'agent.jar'
Copy-Item -LiteralPath $AgentJar -Destination $agent
$classpath = $original + [IO.Path]::PathSeparator + $agent
$testRoot = Join-Path $repo 'src/test/java/cloud/apocalipse/pz/agent'
$probeMain = 'cloud.apocalipse.pz.agent.integration.probe.HookProbe'
$smokeMain = 'cloud.apocalipse.pz.agent.features.optimization.OptimizationOriginalSmokeMain'
& (Join-Path $jdkBin 'javac') -cp $classpath -sourcepath (Join-Path $repo 'src/test/java') -d $classes `
    (Join-Path $testRoot 'features/optimization/OptimizationOriginalSmokeMain.java') `
    (Join-Path $testRoot 'features/optimization/LegacyHotspotsOriginalSmoke.java') `
    (Join-Path $testRoot 'integration/probe/HookProbe.java')
if ($LASTEXITCODE -ne 0) { throw 'Optimization fixture compilation failed' }

$probe = Join-Path $run 'probe.jar'
$manifest = Join-Path $run 'probe.mf'
[IO.File]::WriteAllText($manifest, "Premain-Class: $probeMain`r`n")
& (Join-Path $jdkBin 'jar') --create --file $probe --manifest $manifest `
    -C $classes 'cloud/apocalipse/pz/agent/integration/probe'
if ($LASTEXITCODE -ne 0) { throw 'Optimization hook observer packaging failed' }

@{
    originalJar = $original
    originalSha256 = (Get-FileHash -LiteralPath $original -Algorithm SHA256).Hash
    agentSha256 = (Get-FileHash -LiteralPath $agent -Algorithm SHA256).Hash
} | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $run 'evidence.json') -Encoding UTF8
Write-Output "Evidence directory $run"

function Invoke-OptimizationFixture([string]$State, [bool]$CheckHotspots = $false) {
    $evidence = Join-Path $run $State
    $cache = Join-Path $evidence 'cache'
    New-Item -ItemType Directory -Path $cache -Force | Out-Null
    $start = [Diagnostics.ProcessStartInfo]::new()
    $start.FileName = Join-Path $jdkBin 'java'
    $start.WorkingDirectory = $runtimeHome
    $start.UseShellExecute = $false
    $start.CreateNoWindow = $true
    $start.RedirectStandardOutput = $true
    $start.RedirectStandardError = $true
    foreach ($key in @($start.EnvironmentVariables.Keys)) {
        if ($key -match '^(APOCBR_|PZMANAGER_)' -or
            $key -in @('CLASSPATH', 'JAVA_TOOL_OPTIONS', '_JAVA_OPTIONS', 'JDK_JAVA_OPTIONS')) {
            $start.EnvironmentVariables.Remove($key)
        }
    }

    $fixture = if ($ZombieRelayOnly) { 'zombie-relay' } else { $CheckHotspots.ToString().ToLowerInvariant() }
    $arguments = @(
        '--enable-native-access=ALL-UNNAMED',
        '-Dapocbr.postgres.enabled=false',
        ('-Dapocbr.npc.enabled=' + $ZombieRelayOnly.ToString().ToLowerInvariant()),
        '-Dapocbr.restart.enabled=false',
        '-Dapocbr.apiKey=',
        ('-javaagent:' + $agent),
        ('-javaagent:' + $probe + '=' + $evidence),
        '-cp', ($classpath + [IO.Path]::PathSeparator + $classes), $smokeMain,
        $original, $(if ($State -eq 'sync') { 'true' } else { $State }), $cache, $evidence, $fixture
    )
    if ($ZombieRelayOnly) { $arguments = @('-Dapocbr.npc.logLevel=DEBUG','-Dapocbr.npc.zombieHandoffTrace=true') + $arguments }
    if ($State -eq 'sync') {
        $arguments[-1] = 'zombie-relay-sync'
        $arguments = @('-Dapocbr.optimization.zombieAsyncSend.enabled=false') + $arguments
    }
    if ($State -eq 'false') {
        $switches = @('zombieCulling', 'luaDispatch', 'playerNearVehicle', 'zombiePacket', 'thermalClothing', 'characterStats', 'actorUpdateAllocation', 'animalPerception', 'regionCellLookup', 'animalGrowthGene', 'blendDirections', 'perceptionBuckets',
            'serverLos', 'entityRemoval', 'entitySimulation', 'zombieAsyncSend', 'parkedVehicle', 'chunkContainers', 'chunkAdjacency') |
            ForEach-Object { "-Dapocbr.optimization.$_.enabled=false" }
        $arguments = $switches + $arguments
    }
    $start.Arguments = ($arguments | ForEach-Object { '"' + $_ + '"' }) -join ' '

    $child = [Diagnostics.Process]::new()
    $child.StartInfo = $start
    $log = Join-Path $evidence 'console.log'
    try {
        $child.Start() | Out-Null
        $stdout = $child.StandardOutput.ReadToEndAsync()
        $stderr = $child.StandardError.ReadToEndAsync()
        if (-not $child.WaitForExit(45000)) {
            $child.Kill()
            $child.WaitForExit()
            throw "Optimization fixture timed out ($State)"
        }
        $output = $stdout.GetAwaiter().GetResult() + $stderr.GetAwaiter().GetResult()
        [IO.File]::WriteAllText($log, $output)
        $expectedState = if ($State -eq 'sync') { 'true' } else { $State }
        if ($child.ExitCode -ne 0 -or -not $output.Contains("ORIGINAL_OPTIMIZATION_SMOKE_PASS enabled=$expectedState")) {
            throw "Optimization fixture failed ($State). See $log"
        }
        if ($ZombieRelayOnly) {
            $phases = @('revocation_submitted', 'vanilla_owner_assigned', 'authorization_submitted',
                'authorization_received', 'revocation_received', 'became_remote',
                'became_local', 'first_owner_update_encoded', 'first_owner_update_accepted')
            foreach ($phase in $phases) {
                if (-not $output.Contains("phase=$phase")) { throw "Missing handoff trace $phase. See $log" }
            }
            $removal = 'zombie world removal id=708;[^\r\n]*phase=delete_queued;[^\r\n]*caller=[^\r\n]*\.sendsWorldRemoval\([^\r\n]*clientOwnerPresent=false; lastAccepted=predicted=\(8\.5,9\.25,1\),actual=\(1\.5,2\.25,0\),predictionType=2,squarePresentAfterApply=false'
            if ($output -notmatch $removal) { throw "Missing accepted movement and caller in removal trace. See $log" }
        }
        return [regex]::Matches($output, '(?m)^OPTIMIZATION_PACKET_(?:true|false)=[0-9a-f]+') |
            ForEach-Object Value
    } finally {
        $child.Dispose()
    }
}

if ($ZombieRelayOnly) {
    Invoke-OptimizationFixture 'true' | Out-Null
    Invoke-OptimizationFixture 'sync' | Out-Null
    Write-Output 'Original-JAR zombie handoff, world removal and async retry fixture passed.'
    return
}

$vanillaPackets = @(Invoke-OptimizationFixture 'false' $LegacyHotspots.IsPresent)
$optimizedPackets = @(Invoke-OptimizationFixture 'true' $LegacyHotspots.IsPresent)
if ($vanillaPackets.Count -ne 2 -or ($vanillaPackets -join '|') -ne ($optimizedPackets -join '|')) {
    throw "Serialized zombie packets differ. See $run"
}
Write-Output 'Original-JAR optimization fixtures passed with defaults and explicit opt-outs. Zombie packet bytes match.'
if ($LegacyHotspots) {
    Write-Output 'Original-JAR ServerLOS, entity catch-up, removal and async zombie fixtures passed.'
}
