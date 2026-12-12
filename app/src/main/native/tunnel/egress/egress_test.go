package egress

import "testing"

func TestPrepareCannotSurviveNetworkChange(t *testing.T) {
	Reset()
	defer func() { SetPrepare(nil); Reset() }()
	calls := 0
	SetPrepare(func(ip string) error {
		calls++
		if calls == 1 {
			Reset()
		}
		return nil
	})
	if Prepare("192.0.2.1:443") == nil {
		t.Fatal("accepted stale preparation")
	}
	for _, ip := range []string{"192.0.2.1", "192.0.2.1:443", "192.0.2.2", "127.0.0.1:443"} {
		if err := Prepare(ip); err != nil {
			t.Fatal(err)
		}
	}
	if calls != 3 {
		t.Fatal("unexpected number of per-address callbacks", calls)
	}
	Reset()
	if err := Prepare("192.0.2.1"); err != nil || calls != 4 {
		t.Fatal("network change did not invalidate the cache", calls, err)
	}
}
