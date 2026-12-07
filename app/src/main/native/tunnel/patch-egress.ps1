param([string]$ModuleCache, [string]$PatchedTailscale, [string]$PatchRoot, [string]$ModFile, [string]$Go)
$ErrorActionPreference = 'Stop'
function Replace-Required([string]$Path, [string]$Before, [string]$After) {
    $text = [IO.File]::ReadAllText($Path)
    if (-not $text.Contains($Before)) { throw "Pinned APN3 patch anchor changed: $Path" }
    [IO.File]::WriteAllText($Path, $text.Replace($Before, $After), [Text.UTF8Encoding]::new($false))
}
$import = '"com.byd.extend/camera-tunnel/egress"'
$netns = Join-Path $PatchedTailscale 'net/netns/netns_android.go'
Replace-Required $netns '"fmt"' ('"fmt"' + "`n`t" + $import)
Replace-Required $netns 'return controlC' @'
return func(network, address string, c syscall.RawConn) error {
        if err := egress.Prepare(address); err != nil { return err }
        return controlC(network, address, c)
    }
'@
$magic = Join-Path $PatchedTailscale 'wgengine/magicsock/magicsock.go'
Replace-Required $magic '"tailscale.com/net/netns"' ('"tailscale.com/net/netns"' + "`n`t" + $import)
Replace-Required $magic 'func (c *Conn) sendUDPStd(addr netip.AddrPort, b []byte) (sent bool, err error) {' @'
func (c *Conn) sendUDPStd(addr netip.AddrPort, b []byte) (sent bool, err error) {
    if err := egress.Prepare(addr.Addr().String()); err != nil { return false, err }
'@
Replace-Required $magic 'func (c *Conn) sendUDPNetcheck(b []byte, addr netip.AddrPort) (int, error) {' @'
func (c *Conn) sendUDPNetcheck(b []byte, addr netip.AddrPort) (int, error) {
    if err := egress.Prepare(addr.Addr().String()); err != nil { return 0, err }
'@
Replace-Required $magic 'func (c *Conn) sendUDPBatch(addr epAddr, buffs [][]byte, offset int) (sent bool, err error) {' @'
func (c *Conn) sendUDPBatch(addr epAddr, buffs [][]byte, offset int) (sent bool, err error) {
    if err := egress.Prepare(addr.ap.Addr().String()); err != nil { return false, err }
'@
$netnsDialer = Join-Path $PatchedTailscale 'net/netns/netns.go'
Replace-Required $netnsDialer '"net"' ('"net"' + "`n`t" + $import)
Replace-Required $netnsDialer 'd.Control = control(logf, netMon)' 'd.Control = control(logf, netMon); if apn := egress.Resolver(); apn != nil { d.Resolver = apn }'
$dnsCache = Join-Path $PatchedTailscale 'net/dnscache/dnscache.go'
Replace-Required $dnsCache '"net"' ('"net"' + "`n`t" + $import)
Replace-Required $dnsCache 'func (r *Resolver) fwd() *net.Resolver {' 'func (r *Resolver) fwd() *net.Resolver { if apn := egress.Resolver(); apn != nil && (r.Forward == nil || r.Forward == net.DefaultResolver) { return apn }'
$netcheck = Join-Path $PatchedTailscale 'net/netcheck/netcheck.go'
Replace-Required $netcheck '"net"' ('"net"' + "`n`t" + $import)
Replace-Required $netcheck 'net.DefaultResolver.LookupIPAddr' 'egress.LookupIPAddr'
Replace-Required $netcheck 'Forward:     net.DefaultResolver,' 'Forward:     egress.Resolver(),'
foreach ($module in @('github.com/openziti/transport/v2@v2.0.194', 'github.com/openziti/edge-api@v0.26.48', 'github.com/openziti/sdk-golang@v1.2.8')) {
    $source = Join-Path $ModuleCache $module
    $destination = Join-Path $PatchRoot ($module.Split('/')[-1].Split('@')[0])
    New-Item -ItemType Directory -Force -Path $destination | Out-Null
    Get-ChildItem -LiteralPath $source -Force | Copy-Item -Destination $destination -Recurse -Force
    Get-ChildItem -LiteralPath $destination -Recurse -File | ForEach-Object { $_.IsReadOnly = $false }
    if ($module.Contains('transport')) {
        $file = Join-Path $destination 'dialer.go'
        Replace-Required $file '"net"' ('"net"' + "`n`t" + $import)
        Replace-Required $file 'Timeout: timeout,' 'Timeout: timeout, Control: egress.Control, Resolver: egress.Resolver(),'
    } elseif ($module.Contains('edge-api')) {
        $file = Join-Path $destination 'rest_util/util.go'
        Replace-Required $file '"net/http"' ('"net/http"' + "`n`t" + $import)
        Replace-Required $file 'httpClientTransport := &http.Transport{' 'httpClientTransport := &http.Transport{ DialContext: egress.DialContext,'
    } else {
        # Controller authentication uses this SDK factory, not edge-api/rest_util.
        $file = Join-Path $destination 'edge-apis/component.go'
        Replace-Required $file '"net/http"' ('"net/http"' + "`n`t" + $import)
        Replace-Required $file 'httpTransport := &http.Transport{' 'httpTransport := &http.Transport{ DialContext: egress.DialContext,'
    }
    & $Go mod edit "-modfile=$ModFile" "-replace=$($module.Split('@')[0])=$($destination.Replace('\','/'))"
    if ($LASTEXITCODE -ne 0) { throw "Could not prepare APN3 transport module: $module" }
}
