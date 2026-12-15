package main

import (
	"context"
	"testing"
	"testing/synctest"
	"time"
)

func TestZrokStartupSeparatesShareDeadlineAndListener(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		var ops zrokOperations
		lifetime, api, finish := ops.beginStart()
		defer finish()
		if zrokListenTimeout != 5*time.Minute {
			t.Fatal("unexpected listener timeout", zrokListenTimeout)
		}
		// Elapsed times of the two late listeners in the vehicle journals.
		time.Sleep(31760 * time.Millisecond)
		if api.Err() != context.DeadlineExceeded || lifetime.Err() != nil {
			t.Fatalf("share deadline leaked into startup: %v / %v", api.Err(), lifetime.Err())
		}
		time.Sleep(694 * time.Millisecond)
		if lifetime.Err() != nil {
			t.Fatal(lifetime.Err())
		}
		ops.cancelOperation()
		if lifetime.Err() != context.Canceled {
			t.Fatal("explicit cancellation must still reach the listener")
		}
	})
}

func TestZrokCancellationBeforeOrDuringShare(t *testing.T) {
	var ops zrokOperations
	ops.cancelOperation()
	start, api, finish := ops.beginStart()
	if start.Err() != context.Canceled || api.Err() != context.Canceled {
		t.Fatal("pending cancellation was lost")
	}
	finish()
	start, api, finish = ops.beginStart()
	defer finish()
	if start.Err() != nil || api.Err() != nil {
		t.Fatal("previous cancellation leaked into the next start")
	}
	ops.cancelOperation()
	if start.Err() != context.Canceled || api.Err() != context.Canceled {
		t.Fatal("in-flight API call not cancelled")
	}
}
