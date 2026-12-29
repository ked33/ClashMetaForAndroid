package tunnel

import (
	"context"
	"encoding/json"
	"testing"
	"time"
)

func TestManualConcurrencySettings(t *testing.T) {
	slots := newTestSlots()
	for _, tc := range []struct {
		raw  string
		want int
	}{
		{`{}`, 10},
		{`{"concurrency":1}`, 1},
		{`{"concurrency":30}`, 30},
		{`{"concurrency":0}`, 10},
		{`{"concurrency":7}`, 7},
		{`{"concurrency":31}`, 10},
	} {
		var settings TestSettings
		if err := json.Unmarshal([]byte(tc.raw), &settings); err != nil {
			t.Fatal(err)
		}
		if got := slots.setLimit(settings.Concurrency); got != tc.want {
			t.Fatalf("%s: got limit %d, want %d", tc.raw, got, tc.want)
		}
		if !slots.TryAcquire(int64(tc.want)) || slots.TryAcquire(1) {
			t.Fatalf("%s: expected exactly %d free slots", tc.raw, tc.want)
		}
		slots.Release(int64(tc.want))
	}
}

func TestManualConcurrencySharedAcrossRequests(t *testing.T) {
	slots := newTestSlots()
	slots.setLimit(2)
	if !slots.TryAcquire(2) {
		t.Fatal("first request could not use both slots")
	}
	slots.setLimit(3)
	if !slots.TryAcquire(1) || slots.TryAcquire(1) {
		t.Fatal("raising the limit must account for the two running nodes")
	}
	done := make(chan struct{})
	go func() {
		slots.setLimit(1)
		close(done)
	}()
	slots.Release(2)
	select {
	case <-done:
	case <-time.After(2 * time.Second):
		t.Fatal("lowering the limit blocked after two nodes finished")
	}
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if err := slots.Acquire(ctx, 1); err != context.Canceled || slots.TryAcquire(1) {
		t.Fatal("the remaining node should occupy the only slot")
	}
	slots.Release(1)
	if !slots.TryAcquire(1) || slots.TryAcquire(1) {
		t.Fatal("expected one free slot after the last node finished")
	}
	slots.Release(1)
}
