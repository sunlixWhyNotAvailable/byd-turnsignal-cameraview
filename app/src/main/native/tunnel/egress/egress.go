// Package egress connects physical transport destinations to the viewing helper's route owner.
package egress

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"sync"
	"syscall"
	"time"
)

var mu sync.Mutex
var prepare func(string) error
var epoch uint64
var prepared = map[string]uint64{}

func Reset() { mu.Lock(); epoch++; prepared = map[string]uint64{}; mu.Unlock() }

// SetPrepare is installed once by JNI initialization. It does not replace a VPN protection hook.
func SetPrepare(f func(string) error) { mu.Lock(); prepare = f; mu.Unlock() }

// Only one background measurement may enter the route owner at a time. Real dials
// (including live DERP traffic) bypass this gate and share the same per-IP cache.
var measuring = make(chan struct{}, 1)

type netcheckKey struct{}

func NetcheckContext(ctx context.Context) context.Context {
	return context.WithValue(ctx, netcheckKey{}, true)
}

// Preserve Android's existing socket control, including VPN protection.
func NetcheckControl(control func(string, string, syscall.RawConn) error) func(context.Context, string, string, syscall.RawConn) error {
	return func(ctx context.Context, network, address string, c syscall.RawConn) error {
		if ctx.Value(netcheckKey{}) == true {
			if err := PrepareNetcheck(ctx, address); err != nil {
				return err
			}
		}
		return control(network, address, c)
	}
}

func PrepareNetcheck(ctx context.Context, address string) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	if Source == nil || Source() == "" {
		// The regular socket hook still performs the normal network checks.
		return nil
	}
	return prepareAddress(ctx, address)
}

// Preserve the exact denial on the dial that failed, including wrapped net.OpError values.
type routeDenied struct{ ip string }

func (e *routeDenied) Error() string { return "Destination still routed through APN3: " + e.ip }

func BlockedIP(err error) string {
	var denied *routeDenied
	if errors.As(err, &denied) {
		return denied.ip
	}
	return ""
}

func Prepare(address string) error { return prepareAddress(nil, address) }

func prepareAddress(probe context.Context, address string) error {
	host, _, err := net.SplitHostPort(address)
	if err == nil {
		address = host
	}
	ip, err := netip.ParseAddr(address)
	ip = ip.Unmap()
	if err != nil || ip.IsLoopback() || ip.IsUnspecified() {
		return nil
	}
	// APN3 only owns IPv4 routes. Reject this candidate before consulting the
	// per-address cache or asking the Java route owner to install it.
	if ip.Is6() && (probe != nil || Source != nil && Source() != "") {
		return &net.AddrError{Err: "APN3 requires IPv4", Addr: address}
	}
	if ip.Zone() != "" {
		return nil // Interface-scoped addresses stay with the ordinary socket's interface.
	}
	mu.Lock()
	f := prepare
	generation := epoch
	done, ok := prepared[address]
	mu.Unlock()
	if ok && done == generation {
		return nil
	}
	if probe != nil {
		select {
		case <-probe.Done():
			return probe.Err()
		case measuring <- struct{}{}:
		}
		defer func() { <-measuring }()
		if err := probe.Err(); err != nil {
			return err
		}
		mu.Lock()
		changed := epoch != generation
		done, ok = prepared[address]
		mu.Unlock()
		if changed {
			return errors.New("network changed while waiting for APN3 netcheck")
		}
		if ok && done == generation {
			return nil
		}
	}
	if f != nil {
		if err := f(address); err != nil {
			denied := &routeDenied{ip.String()}
			if ip.Is4() && err.Error() == denied.Error() {
				return denied
			}
			return err
		}
		mu.Lock()
		if epoch != generation {
			mu.Unlock()
			return errors.New("network changed during destination preparation")
		}
		prepared[address] = generation
		mu.Unlock()
	}
	return nil
}

func Control(network, address string, c syscall.RawConn) error { return Prepare(address) }

var Source func() string
var ApnResolver *net.Resolver

func Resolver() *net.Resolver {
	if Source != nil && Source() != "" {
		return ApnResolver
	}
	return nil
}

func LookupIPAddr(ctx context.Context, host string) ([]net.IPAddr, error) {
	r := Resolver()
	if r == nil {
		return net.DefaultResolver.LookupIPAddr(ctx, host)
	}
	addresses, err := r.LookupIPAddr(ctx, host)
	if err != nil {
		return nil, err
	}
	return ipv4Candidates(host, addresses)
}

func ipv4Candidates(host string, addresses []net.IPAddr) ([]net.IPAddr, error) {
	out := addresses[:0]
	for _, addr := range addresses {
		if addr.IP.To4() != nil {
			out = append(out, addr)
		}
	}
	if len(out) == 0 {
		return nil, &net.AddrError{Err: "APN3 requires IPv4", Addr: host}
	}
	return out, nil
}

func DialContext(ctx context.Context, network, address string) (net.Conn, error) {
	return (&net.Dialer{Timeout: 30 * time.Second, KeepAlive: 30 * time.Second,
		Resolver: Resolver(), Control: Control}).DialContext(ctx, network, address)
}
