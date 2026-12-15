package egress

import (
	"context"
	"errors"
	"net"
	"syscall"
	"testing"
	"testing/synctest"
)

func TestMeasurementsDoNotQueueAheadOfLiveSockets(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		Reset()
		oldGate, oldSource := measuring, Source
		measuring = make(chan struct{}, 1)
		Source = func() string { return "192.0.2.111" }
		defer func() {
			measuring, Source = oldGate, oldSource
			SetPrepare(nil)
			Reset()
		}()
		ctx := context.Background()
		release := make(chan struct{})
		calls := make(chan string, 8)
		results := make(chan error, 3)
		failure := errors.New("route read interrupted")
		SetPrepare(func(ip string) error {
			calls <- ip
			if ip == "192.0.2.1" {
				<-release
				return failure
			}
			return nil
		})
		go func() { results <- PrepareNetcheck(ctx, "192.0.2.1") }()
		if ip := <-calls; ip != "192.0.2.1" {
			t.Fatal(ip)
		}

		// A queued HTTPS probe for the same IP must not prevent a real dial.
		dial := NetcheckControl(func(network, address string, c syscall.RawConn) error {
			return Prepare(address)
		})
		go func() { results <- dial(NetcheckContext(ctx), "tcp4", "192.0.2.2:443", nil) }()
		cancelled, cancel := context.WithCancel(ctx)
		go func() { results <- PrepareNetcheck(cancelled, "192.0.2.3") }()
		synctest.Wait()
		if len(calls) != 0 {
			t.Fatal("background probes entered the route owner concurrently")
		}
		if err := dial(ctx, "tcp4", "192.0.2.2:443", nil); err != nil {
			t.Fatal(err)
		}
		if ip := <-calls; ip != "192.0.2.2" {
			t.Fatal(ip)
		}
		cancel()
		if err := <-results; !errors.Is(err, context.Canceled) {
			t.Fatal(err)
		}
		close(release)
		a, b := <-results, <-results
		if !(a == failure && b == nil || b == failure && a == nil) {
			t.Fatalf("lost route error or failed cache reuse: %v / %v", a, b)
		}
		if len(calls) != 0 {
			t.Fatal("expired or already served probe requested a route")
		}
	})
}

func TestNetcheckOnlyLimitsIPv6OnApn3(t *testing.T) {
	old := Source
	defer func() { Source = old }()
	Source = func() string { return "192.0.2.1" }
	address := "[2001:db8::1]:443"
	var addrErr *net.AddrError
	if !errors.As(PrepareNetcheck(context.Background(), address), &addrErr) {
		t.Fatal("IPv6 probe submitted to IPv4 owner")
	}
	Source = func() string { return "" }
	if err := PrepareNetcheck(context.Background(), address); err != nil {
		t.Fatal("ordinary IPv6 affected", err)
	}
}
