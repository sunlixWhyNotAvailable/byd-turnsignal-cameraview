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

func Prepare(address string) error {
	host, _, err := net.SplitHostPort(address)
	if err == nil {
		address = host
	}
	if ip := net.ParseIP(address); ip == nil || ip.IsLoopback() || ip.IsUnspecified() {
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
