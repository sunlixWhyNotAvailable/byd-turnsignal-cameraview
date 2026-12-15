// Package egress connects physical transport destinations to the viewing helper's route owner.
package egress

import (
	"context"
	"errors"
	"net"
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

func Prepare(address string) error { return prepareAddress(nil, address) }

func prepareAddress(probe context.Context, address string) error {
	host, _, err := net.SplitHostPort(address)
	if err == nil {
		address = host
	}
	ip := net.ParseIP(address)
	if ip == nil || ip.IsLoopback() || ip.IsUnspecified() {
		return nil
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
		if ip.To4() == nil {
			return &net.AddrError{Err: "APN3 netcheck requires IPv4", Addr: address}
		}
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
		r = net.DefaultResolver
	}
	return r.LookupIPAddr(ctx, host)
}

func DialContext(ctx context.Context, network, address string) (net.Conn, error) {
	return (&net.Dialer{Timeout: 30 * time.Second, KeepAlive: 30 * time.Second,
		Resolver: Resolver(), Control: Control}).DialContext(ctx, network, address)
}
