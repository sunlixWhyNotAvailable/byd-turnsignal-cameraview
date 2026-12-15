package main

import (
	"context"
	"sync"
	"time"
)

const (
	zrokOperationTimeout = 30 * time.Second
	// Same listener budget as zrok v2.0.5 endpoints/proxy.NewBackend.
	zrokListenTimeout = 5 * time.Minute
)

type zrokOperations struct {
	operationMu     sync.Mutex
	operationCancel context.CancelFunc
	cancelPending   bool
}

// The API deadline ends with share preparation. Shutdown can cancel either phase.
func (p *zrokOperations) beginStart() (lifetime, api context.Context, finish func()) {
	lifetime, cancel := context.WithCancel(context.Background())
	finishStart := p.trackOperation(cancel)
	api, cancelAPI := context.WithTimeout(lifetime, zrokOperationTimeout)
	return lifetime, api, func() {
		cancelAPI()
		finishStart()
	}
}

func (p *zrokOperations) beginOperation() (context.Context, func()) {
	ctx, cancel := context.WithTimeout(context.Background(), zrokOperationTimeout)
	return ctx, p.trackOperation(cancel)
}

func (p *zrokOperations) trackOperation(cancel context.CancelFunc) func() {
	p.operationMu.Lock()
	cancelPending := p.cancelPending
	p.cancelPending = false
	p.operationCancel = cancel
	p.operationMu.Unlock()
	if cancelPending {
		cancel()
	}
	return func() {
		cancel()
		p.operationMu.Lock()
		p.operationCancel = nil
		p.operationMu.Unlock()
	}
}

func (p *zrokOperations) cancelOperation() {
	p.operationMu.Lock()
	cancel := p.operationCancel
	if cancel == nil {
		p.cancelPending = true
	}
	p.operationMu.Unlock()
	if cancel != nil {
		cancel()
	}
}

func (p *zrokOperations) clearPendingCancellation() {
	p.operationMu.Lock()
	p.cancelPending = false
	p.operationMu.Unlock()
}
