# Windows PowerShell 5.1+ or PowerShell 7. Uses one already authorized USB device.
# Never saves adb output or reads subscriptions, logcat or app data.
param(
    [string]$Adb = 'adb',
    [ValidateRange(5,120)][int]$Seconds = 20,
    [ValidateSet('Dash','Happ')][string]$Label = 'Dash'
)
$ErrorActionPreference = 'Stop'
function Read-DeviceText([string[]]$Arguments) {
    $text = & $Adb -d shell @Arguments 2>$null
    if ($LASTEXITCODE -ne 0) { return '' }
    return ($text -join "`n")
}
function Read-TunnelCounters([string]$Interface) {
    $raw = Read-DeviceText @('ip','-s','link','show','dev',$Interface)
    $numbers = @{}
    foreach ($direction in 'rx','tx') {
        if ($raw -match "(?im)^\s*${direction}:\s*bytes\s+packets[^\n]*\n\s*(\d+)\s+(\d+)") {
            $numbers[$direction] = [long]$Matches[1]
            $numbers[$direction+'Packets'] = [long]$Matches[2]
        } else {
            foreach ($unit in 'bytes','packets') {
                $value = Read-DeviceText @('cat',"/sys/class/net/$Interface/statistics/${direction}_$unit")
                if ($value -match '^\d+$') {
                    $key = if ($unit -eq 'bytes') { $direction } else { $direction+'Packets' }
                    $numbers[$key] = [long]$value
                }
            }
        }
    }
    return $numbers
}
$api = Read-DeviceText @('getprop','ro.build.version.sdk')
if ($api -notmatch '^\d+$') { throw 'Connect one authorized Android device by USB.' }
$mode = Read-DeviceText @('settings','get','global','private_dns_mode')
if ($mode -notin 'off','opportunistic','hostname') { $mode = 'default/unknown' }
$version = 'unknown'
if ($Label -eq 'Dash') {
    $info = Read-DeviceText @('dumpsys','package','app.dash')
    if ($info -match 'versionName=(\d+\.\d+\.\d+(?:-beta\.\d+)?)\s') { $version = $Matches[1] }
}
Write-Output "Test=$Label AndroidAPI=$api PrivateDNS=$mode DashVersion=$version"
$links = Read-DeviceText @('ip','link','show')
$interfaces = @([regex]::Matches($links,'(?m)^\d+: (tun\d+):') | ForEach-Object { $_.Groups[1].Value })
if ($interfaces.Count -ne 1) { throw 'No unique tun interface visible to adb. Check the VPN or OS permissions.' }
$tunnel = $interfaces[0]
if ($links -match "(?m)^\d+: ${tunnel}: .*mtu (\d+)") { Write-Output "MTU=$($Matches[1])" }
$start = Read-TunnelCounters $tunnel
Write-Output "Open a fresh web page in the phone browser now. Keep the VPN connected for $Seconds seconds."
Start-Sleep -Seconds $Seconds
$finish = Read-TunnelCounters $tunnel
foreach ($key in 'rx','tx','rxPackets','txPackets') {
    if ($start.ContainsKey($key) -and $finish.ContainsKey($key) -and $finish[$key] -ge $start[$key]) {
        Write-Output "$key delta=$($finish[$key]-$start[$key])"
    } else { Write-Output "$key unavailable" }
}
