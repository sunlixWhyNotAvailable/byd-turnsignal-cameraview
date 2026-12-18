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
Replace-Required $netnsDialer 'd.Control = control(logf, netMon)' 'd.Control = control(logf, netMon); if apn := egress.Resolver(); apn != nil { d.Resolver = apn; if d.ControlContext == nil { d.ControlContext = egress.NetcheckControl(d.Control) } }'
$dnsCache = Join-Path $PatchedTailscale 'net/dnscache/dnscache.go'
Replace-Required $dnsCache '"net"' ('"net"' + "`n`t" + $import)
Replace-Required $dnsCache 'func (r *Resolver) fwd() *net.Resolver {' 'func (r *Resolver) fwd() *net.Resolver { if apn := egress.Resolver(); apn != nil && (r.Forward == nil || r.Forward == net.DefaultResolver) { return apn }'
$netcheck = Join-Path $PatchedTailscale 'net/netcheck/netcheck.go'
Replace-Required $netcheck '"net"' ('"net"' + "`n`t" + $import)
# Classify the caller, not the address: an active DERP session can use the same IP.
Replace-Required $netcheck 'txID := stun.NewTxID()' @'
if err := egress.PrepareNetcheck(ctx, addr.Addr().String()); err != nil {
        c.vlogf("APN3 STUN preparation: %v", err)
        return
    }
    txID := stun.NewTxID()
'@
Replace-Required $netcheck 'dc.DialRegionTLS(ctx, reg)' 'dc.DialRegionTLS(egress.NetcheckContext(ctx), reg)'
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
        # SDK v1.2.8 waits only on timeout/establishment, even after Close() stops its router loop.
        # Make provider cancellation interrupt the wait and stop further bind attempts.
        $sdk = Join-Path $destination 'ziti/ziti.go'
        Replace-Required $sdk '"errors"' ('"errors"' + "`n`t" + 'stdctx "context"')
        Replace-Required $sdk 'case <-time.After(timeout):' @'
case <-self.mgr.context.closeNotify:
        return stdctx.Canceled
    case <-time.After(timeout):
'@
        Replace-Required $sdk 'only had %v", self.count, self.mgr.listener.GetEstablishedCount())' 'only had %v: %w", self.count, self.mgr.listener.GetEstablishedCount(), stdctx.DeadlineExceeded)'
        Replace-Required $sdk 'for mgr.session == nil {' 'for mgr.session == nil { if mgr.context.closed.Load() || mgr.listener.IsClosed() { return }'
        Replace-Required $sdk 'latestSvc, _ := context.services.Get(*service.Name)' @'
if context.closed.Load() { return backoff.Permanent(stdctx.Canceled) }
        latestSvc, _ := context.services.Get(*service.Name)
'@
        # A dial can finish after Close has already walked routerConnections.
        Replace-Required $sdk 'type ContextImpl struct {' @'
type ContextImpl struct {
    routerRegistration sync.Mutex
'@
        Replace-Required $sdk 'if context.closed.CompareAndSwap(false, true) {' @'
context.routerRegistration.Lock()
    closing := context.closed.CompareAndSwap(false, true)
    context.routerRegistration.Unlock()
    if closing {
'@
        Replace-Required $sdk 'useConn := context.routerConnections.Upsert(ingressUrl, edgeConn,' @'
context.routerRegistration.Lock()
    if context.closed.Load() {
        context.routerRegistration.Unlock()
        return &edgeRouterConnResult{routerName: routerName, routerUrl: ingressUrl, err: errors.Join(stdctx.Canceled, edgeConn.Close())}
    }
    useConn := context.routerConnections.Upsert(ingressUrl, edgeConn,
'@
        Replace-Required $sdk 'if useConn == edgeConn {' @'
context.routerRegistration.Unlock()
    if useConn == edgeConn {
'@
        # Report the first failed dial/bind through the existing redacted listener error chain.
        Replace-Required $sdk 'type listenerManager struct {' @'
type listenerManager struct {
    firstRouterError atomic.Pointer[error]
'@
        Replace-Required $sdk 'routerConnection := result.routerConnection' @'
if result.err != nil {
        cause := fmt.Errorf("router connect: %w", result.err)
        mgr.firstRouterError.CompareAndSwap(nil, &cause)
    }
    routerConnection := result.routerConnection
'@
        Replace-Required $sdk 'mgr.listener.NotifyOfChildError(err)' @'
cause := fmt.Errorf("router bind: %w", err)
        mgr.firstRouterError.CompareAndSwap(nil, &cause)
        mgr.listener.NotifyOfChildError(err)
'@
        Replace-Required $sdk 'errList = append(errList, err)' @'
errList = append(errList, err)
            if first := listenerMgr.firstRouterError.Load(); first != nil {
                errList = append(errList, *first)
            }
'@
        # Controller authentication uses this SDK factory, not edge-api/rest_util.
        $file = Join-Path $destination 'edge-apis/component.go'
        Replace-Required $file '"net/http"' ('"net/http"' + "`n`t" + $import)
        Replace-Required $file 'httpTransport := &http.Transport{' 'httpTransport := &http.Transport{ DialContext: egress.DialContext,'
    }
    & $Go mod edit "-modfile=$ModFile" "-replace=$($module.Split('@')[0])=$($destination.Replace('\','/'))"
    if ($LASTEXITCODE -ne 0) { throw "Could not prepare APN3 transport module: $module" }
}
