param(
    [string]$OutputPath = (Join-Path $PSScriptRoot 'windows-ics-report.json')
)

# Read configuration only: no adapter, service, firewall or ICS changes.
$ErrorActionPreference = 'Stop'
$report = [ordered]@{
    captured_at = (Get-Date).ToString('o')
    purpose = 'TetherBack read-only Windows ICS diagnosis'
    errors = @()
}
try {
    $os = Get-CimInstance Win32_OperatingSystem
    $report.os = [ordered]@{ caption = $os.Caption; version = $os.Version }
} catch { $report.errors += 'OS: ' + $_.Exception.Message }
try {
    $report.adapters = @(Get-NetAdapter | ForEach-Object {
        [ordered]@{
            name = $_.Name
            description = $_.InterfaceDescription
            index = $_.ifIndex
            guid = [string]$_.InterfaceGuid
            status = [string]$_.Status
            link_speed = [string]$_.LinkSpeed
        }
    })
    $report.ipv4 = @(Get-NetIPAddress -AddressFamily IPv4 | ForEach-Object {
        [ordered]@{
            adapter = $_.InterfaceAlias
            index = $_.InterfaceIndex
            address = $_.IPAddress
            prefix = $_.PrefixLength
            state = [string]$_.AddressState
        }
    })
    $report.default_routes = @(Get-NetRoute -AddressFamily IPv4 -DestinationPrefix '0.0.0.0/0' | ForEach-Object {
        [ordered]@{ index = $_.InterfaceIndex; next_hop = $_.NextHop; metric = $_.RouteMetric }
    })
} catch { $report.errors += 'Network configuration: ' + $_.Exception.Message }
try {
    $service = Get-Service SharedAccess
    $report.shared_access_service = [string]$service.Status
} catch { $report.errors += 'SharedAccess: ' + $_.Exception.Message }
try {
    $manager = New-Object -ComObject HNetCfg.HNetShare
    $connections = @()
    foreach ($connection in $manager.EnumEveryConnection) {
        $properties = $manager.NetConnectionProps($connection)
        $configuration = $manager.INetSharingConfigurationForINetConnection($connection)
        $enabled = [bool]$configuration.SharingEnabled
        $role = 'disabled'
        if ($enabled) {
            if ([int]$configuration.SharingConnectionType -eq 0) { $role = 'public_internet_source' }
            else { $role = 'private_usb_destination' }
        }
        $connections += [ordered]@{
            name = $properties.Name
            device = $properties.DeviceName
            guid = [string]$properties.Guid
            sharing_enabled = $enabled
            sharing_role = $role
        }
    }
    $report.ics_connections = $connections
} catch { $report.errors += 'ICS configuration: ' + $_.Exception.Message }

$report | ConvertTo-Json -Depth 7 | Set-Content -LiteralPath $OutputPath -Encoding UTF8
Write-Output ('Saved read-only ICS report: ' + [IO.Path]::GetFullPath($OutputPath))
