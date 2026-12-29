package tunnel

import (
	"context"
	"encoding/json"
	"errors"
	"strings"
	"sync"
	"time"

	"cfa/native/progress"
	"github.com/metacubex/mihomo/adapter/outboundgroup"
	"github.com/metacubex/mihomo/common/utils"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/constant/provider"
	"github.com/metacubex/mihomo/tunnel"
)

type testOptions struct {
	TestURL        string `json:"testUrl"`
	ExpectedStatus string `json:"expectedStatus"`
}

func groupTestOptions(g outboundgroup.ProxyGroup) (testOptions, error) {
	options := testOptions{}
	data, err := g.MarshalJSON()
	if err == nil {
		err = json.Unmarshal(data, &options)
	}
	options.TestURL = strings.TrimSpace(options.TestURL)
	if options.TestURL == "" {
		options.TestURL = C.DefaultTestURL
	}
	return options, err
}

type TestSettings struct {
	Provider bool   `json:"provider"`
	All      bool   `json:"all"`
	URL      string `json:"url"`
	Timeout  int    `json:"timeout"`
}

func globalNodes() []C.Proxy {
	seen := make(map[C.Proxy]bool)
	var nodes []C.Proxy
	add := func(p C.Proxy) {
		if _, group := p.Adapter().(outboundgroup.ProxyGroup); group || seen[p] {
			return
		}
		if p.Type() == C.Reject || p.Type() == C.RejectDrop {
			return
		}
		seen[p] = true
		nodes = append(nodes, p)
	}
	for _, p := range tunnel.Proxies() {
		add(p)
	}
	for _, pr := range tunnel.Providers() {
		for _, p := range pr.Proxies() {
			add(p)
		}
	}
	return nodes
}

// Bound simultaneous dials across groups, providers and individual tests.
var manualSlots = make(chan struct{}, 5)

// Only active whole-group checks need a separate ordering from historical delays.
var activeGroupTests sync.Map // group name -> *groupTest

type groupTest struct {
	mu        sync.Mutex
	delays    map[string]int
	total     int
	completed int
	passed    int
}

func (t *groupTest) record(batch []progress.Delay) {
	t.mu.Lock()
	defer t.mu.Unlock()
	for i := range batch {
		r := &batch[i]
		t.delays[r.Name] = r.Delay
		t.completed++
		if r.Delay > 0 {
			t.passed++
		}
		// Binder can merge batches by name. Each result carries the counts so far.
		r.Completed, r.Total, r.Passed = t.completed, t.total, t.passed
	}
}

func HealthCheck(name string, report func([]progress.Delay) bool, target *string, settings TestSettings) error {
	options := testOptions{TestURL: C.DefaultTestURL}
	var list []C.Proxy
	if settings.All {
		list = globalNodes()
	} else {
		var group outboundgroup.ProxyGroup
		list, group = members(name, settings.Provider)
		if group != nil {
			var err error
			options, err = groupTestOptions(group)
			if err != nil {
				return err
			}
		} else if p, ok := tunnel.Providers()[name].(interface{ HealthCheckURL() string }); settings.Provider && ok && p.HealthCheckURL() != "" {
			options.TestURL = p.HealthCheckURL()
		}
	}
	if settings.URL != "" {
		options.TestURL = settings.URL
	}
	if target != nil {
		var selected C.Proxy
		for _, p := range list {
			if p.Name() == *target {
				selected = p
				break
			}
		}
		if selected == nil {
			return errors.New("proxy is no longer a member")
		}
		list = []C.Proxy{selected}
	}
	if len(list) == 0 {
		return errors.New("no proxies to test")
	}
	expected, err := utils.NewUnsignedRanges[uint16](options.ExpectedStatus)
	if err != nil {
		return err
	}
	timeout := settings.Timeout
	if timeout < 250 || timeout > 60000 {
		timeout = 5000
	}
	if report != nil && target == nil && !settings.All && !settings.Provider {
		test := &groupTest{delays: make(map[string]int), total: len(list)}
		activeGroupTests.Store(name, test)
		defer activeGroupTests.CompareAndDelete(name, test)
		notify := report
		report = func(batch []progress.Delay) bool {
			test.record(batch)
			return notify(batch)
		}
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	results := make(chan progress.Delay, 64)
	work := make(chan C.Proxy)
	var wg sync.WaitGroup
	for i := 0; i < cap(manualSlots) && i < len(list); i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for p := range work {
				select {
				case manualSlots <- struct{}{}:
				case <-ctx.Done():
					return
				}
				test, stop := context.WithTimeout(ctx, time.Duration(timeout)*time.Millisecond)
				_, err := p.URLTest(test, options.TestURL, expected)
				stop()
				<-manualSlots
				delay := 0
				if err == nil && p.LastDelayForTestUrl(options.TestURL) != 65535 {
					delay = average(p.DelayHistory())
				}
				results <- progress.Delay{Name: p.Name(), Delay: delay}
			}
		}()
	}
	go func() {
	feed:
		for _, p := range list {
			select {
			case work <- p:
			case <-ctx.Done():
				break feed
			}
		}
		close(work)
		wg.Wait()
		close(results)
	}()
	progress.Stream(results, report, cancel)
	return nil
}

// Automatic provider health checks remain independent of manual dashboard tests.
func HealthCheckAll() {
	for _, name := range QueryProxyGroupNames(false) {
		_, g := members(name, false)
		if g == nil {
			continue
		}
		for _, pr := range g.Providers() {
			go func(p provider.ProxyProvider) { p.HealthCheck() }(pr)
		}
	}
}
