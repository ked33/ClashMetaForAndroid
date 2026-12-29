package tunnel

import (
	"encoding/json"
	"regexp"
	"sort"
	"strings"
	"sync"
	"time"

	"github.com/metacubex/mihomo/adapter/outboundgroup"
	providers "github.com/metacubex/mihomo/adapter/provider"
	"github.com/metacubex/mihomo/component/profile/cachefile"
	C "github.com/metacubex/mihomo/constant"
	P "github.com/metacubex/mihomo/constant/provider"
	"github.com/metacubex/mihomo/tunnel"
	"github.com/metacubex/mihomo/tunnel/statistic"
)

// A catalogue contains identities only. Details are bounded separately so opening
// the screen never serializes every proxy (or its delay history) across JNI.
type DashboardQuery struct {
	Kind     string   `json:"kind"`
	Name     string   `json:"name"`
	Names    []string `json:"names"`
	Provider bool     `json:"provider"`
	Search   string   `json:"search"`
	Local    string   `json:"local"`
	Sort     string   `json:"sort"`
	Hide     bool     `json:"hide"`
	Sections bool     `json:"sections"`
	Offset   int      `json:"offset"`
	Focus    string   `json:"focus"`
	Version  int64    `json:"version"`
}

type dashboardResult struct {
	Groups    []string         `json:"groups,omitempty"`
	Providers []string         `json:"providers,omitempty"`
	Rows      []summary        `json:"rows,omitempty"`
	Nodes     []node           `json:"nodes,omitempty"`
	Speeds    map[string]int64 `json:"speeds,omitempty"`
	Icon      string           `json:"icon,omitempty"`
	Total     int              `json:"total,omitempty"`
	Offset    int              `json:"offset,omitempty"`
	Position  int              `json:"position"`
	Error     string           `json:"error,omitempty"`
}

type summary struct {
	Name      string   `json:"name"`
	Type      string   `json:"type"`
	Now       string   `json:"now,omitempty"`
	Fixed     bool     `json:"fixed,omitempty"`
	Icon      bool     `json:"icon,omitempty"`
	Hidden    bool     `json:"hidden,omitempty"`
	HasGroups bool     `json:"hasGroups,omitempty"`
	Delay     int      `json:"delay,omitempty"`
	Count     int      `json:"count"`
	Available int      `json:"available,omitempty"`
	Preview   [4]int   `json:"preview"`
	Dots      []string `json:"dots,omitempty"`
	Levels    []int    `json:"levels,omitempty"`
	Updated   int64    `json:"updated,omitempty"`
	Used      int64    `json:"used,omitempty"`
	Quota     int64    `json:"quota,omitempty"`
	Expiry    int64    `json:"expiry,omitempty"`
}

type node struct {
	Name     string `json:"name"`
	Type     string `json:"type"`
	Now      string `json:"now,omitempty"`
	Provider string `json:"provider,omitempty"`
	Delay    int    `json:"delay"`
	Section  bool   `json:"section,omitempty"`
	Group    bool   `json:"group,omitempty"`
}

func catalogue() dashboardResult {
	proxies := tunnel.Proxies()
	seen := map[string]bool{"GLOBAL": true}
	var result dashboardResult
	if global := proxies["GLOBAL"]; global != nil {
		if g, ok := global.Adapter().(outboundgroup.ProxyGroup); ok {
			for _, p := range g.Proxies() {
				if _, group := p.Adapter().(outboundgroup.ProxyGroup); group && !seen[p.Name()] {
					seen[p.Name()] = true
					result.Groups = append(result.Groups, p.Name())
				}
			}
		}
	}
	start := len(result.Groups)
	for name, p := range proxies {
		if _, group := p.Adapter().(outboundgroup.ProxyGroup); group && !seen[name] {
			result.Groups = append(result.Groups, name)
		}
	}
	sort.Strings(result.Groups[start:])
	if proxies["GLOBAL"] != nil {
		result.Groups = append(result.Groups, "GLOBAL")
	}
	for name, p := range tunnel.Providers() {
		if name != "default" && p.VehicleType() != P.Compatible {
			result.Providers = append(result.Providers, name)
		}
	}
	sort.Strings(result.Providers)
	return result
}

func members(name string, provider bool) ([]C.Proxy, outboundgroup.ProxyGroup) {
	if provider {
		if p := tunnel.Providers()[name]; p != nil {
			return p.Proxies(), nil
		}
	} else if p := tunnel.Proxies()[name]; p != nil {
		if g, ok := p.Adapter().(outboundgroup.ProxyGroup); ok {
			return g.Proxies(), g
		}
	}
	return nil, nil
}

func average(history []C.DelayHistory) int {
	if len(history) == 0 || history[len(history)-1].Delay == 0 {
		return 0
	}
	sum, n := 0, 0
	for _, h := range history {
		if h.Delay > 0 {
			sum += int(h.Delay)
			n++
		}
	}
	return (sum + n/2) / n
}

func delayFor(p C.Proxy, cache map[C.Proxy]int) int {
	if d, ok := cache[p]; ok {
		return d
	}
	leaf := p
	for i := 0; i < 32 && leaf != nil; i++ {
		switch leaf.Type() {
		case C.Selector, C.Fallback, C.URLTest:
			leaf = leaf.Unwrap(nil, false)
			continue
		}
		if d, ok := cache[leaf]; ok {
			cache[p] = d
			return d
		}
		d := average(leaf.DelayHistory())
		cache[p], cache[leaf] = d, d
		return d
	}
	return 0
}

func level(d int) int {
	switch {
	case d <= 0:
		return 3
	case d < 400:
		return 0
	case d < 800:
		return 1
	default:
		return 2
	}
}

type matcher []*regexp.Regexp

func compileSearch(keyword string) (matcher, error) {
	var m matcher
	for _, s := range strings.Fields(keyword) {
		re, err := regexp.Compile("(?i)" + s)
		if err != nil {
			return nil, err
		}
		m = append(m, re)
	}
	return m, nil
}
func (m matcher) matches(name string) bool {
	for _, re := range m {
		if !re.MatchString(name) {
			return false
		}
	}
	return true
}

// Stop after the first matching node. A search does not need histories or previews.
func matchingGroups(q DashboardQuery, filter matcher) dashboardResult {
	var result dashboardResult
	for _, name := range q.Names {
		list, _ := members(name, q.Provider)
		for _, p := range list {
			if filter.matches(p.Name()) {
				result.Groups = append(result.Groups, name)
				break
			}
		}
	}
	return result
}

func summaries(q DashboardQuery) dashboardResult {
	var result dashboardResult
	cache := make(map[C.Proxy]int)
	for _, name := range q.Names {
		list, g := members(name, q.Provider)
		s := summary{Name: name, Count: len(list)}
		if g != nil {
			s.Type, s.Now, s.Hidden, s.Icon = g.Type().String(), g.Now(), g.Hidden(), g.Icon() != ""
			if g.Type() == C.URLTest || g.Type() == C.Fallback {
				var info struct{ Fixed string }
				if data, err := g.MarshalJSON(); err == nil {
					_ = json.Unmarshal(data, &info)
					s.Fixed = info.Fixed != "" && info.Fixed == s.Now
				}
			}
		} else if p := tunnel.Providers()[name]; q.Provider && p != nil {
			s.Type = p.VehicleType().String()
			if u, ok := p.(UpdatableProvider); ok && !u.UpdatedAt().IsZero() {
				s.Updated = u.UpdatedAt().UnixMilli()
			}
			if raw := cachefile.Cache().GetSubscriptionInfo(name); raw != "" {
				info := providers.NewSubscriptionInfo(raw)
				s.Used, s.Quota, s.Expiry = info.Upload+info.Download, info.Total, info.Expire
			}
		} else {
			continue
		}
		for _, p := range list {
			_, group := p.Adapter().(outboundgroup.ProxyGroup)
			s.HasGroups = s.HasGroups || group
			d := delayFor(p, cache)
			if p.Name() == s.Now {
				s.Delay = d
			}
			if d > 0 {
				s.Available++
			}
			if q.Hide && !group && d == 0 {
				continue
			}
			s.Preview[level(d)]++
			if len(list) <= 48 {
				s.Dots = append(s.Dots, p.Name())
				s.Levels = append(s.Levels, level(d))
			}
		}
		result.Rows = append(result.Rows, s)
	}
	return result
}

// Cache only integer positions, never adapters, histories or service handles.
// A new view version invalidates the ordering after edits, refreshes or tests.
type pageKey struct {
	name, search, local, order string
	provider, hide, sections   bool
	version                    int64
	size                       int
}
type indexEntry struct {
	key     pageKey
	indices []int
}

var nodeIndexes struct {
	sync.Mutex
	entries []indexEntry
}

// Take one snapshot for the entire sort, including nodes beyond the visible page.
// Do not hold up the test callbacks while matching, sorting or serving pages.
func (t *groupTest) snapshot() map[string]int {
	t.mu.Lock()
	defer t.mu.Unlock()
	result := make(map[string]int, len(t.delays))
	for name, delay := range t.delays {
		result[name] = delay
	}
	return result
}

func orderNodes(q DashboardQuery, list []C.Proxy, filter matcher) []int {
	key := pageKey{q.Name, q.Search, q.Local, q.Sort, q.Provider, q.Hide, q.Sections, q.Version, len(list)}
	nodeIndexes.Lock()
	defer nodeIndexes.Unlock()
	for i, e := range nodeIndexes.entries {
		if e.key == key {
			nodeIndexes.entries[i], nodeIndexes.entries[0] = nodeIndexes.entries[0], e
			return e.indices
		}
	}
	indices := make([]int, 0, len(list))
	delays := make(map[C.Proxy]int)
	var live map[string]int
	if q.Sort == "-delay" && !q.Provider {
		if test, ok := activeGroupTests.Load(q.Name); ok {
			live = test.(*groupTest).snapshot()
		}
	}
	for i, p := range list {
		if !filter.matches(p.Name()) {
			continue
		}
		_, group := p.Adapter().(outboundgroup.ProxyGroup)
		if q.Hide && !group {
			d, done := live[p.Name()]
			if !done {
				d = delayFor(p, delays)
			}
			if d == 0 {
				continue
			}
		}
		indices = append(indices, i)
	}
	if q.Sort != "" {
		sort.SliceStable(indices, func(i, j int) bool {
			a, b := list[indices[i]], list[indices[j]]
			if q.Sort == "-delay" {
				// Zero (failed or pending) belongs after every measured average.
				if live != nil {
					return live[a.Name()] > live[b.Name()]
				}
				return delayFor(a, delays) > delayFor(b, delays)
			}
			_, ga := a.Adapter().(outboundgroup.ProxyGroup)
			_, gb := b.Adapter().(outboundgroup.ProxyGroup)
			if ga != gb {
				return ga
			}
			if ga {
				return false
			}
			switch q.Sort {
			case "name":
				return a.Name() < b.Name()
			case "-name":
				return a.Name() > b.Name()
			default:
				da, db := delayFor(a, delays), delayFor(b, delays)
				if da == 0 {
					da = 1 << 30
				}
				if db == 0 {
					db = 1 << 30
				}
				return da < db
			}
		})
	}
	if q.Sections {
		// Keep providers in first appearance order, with unassigned nodes first.
		sections := make(map[string][]int)
		order := []string{""}
		for _, i := range indices {
			name := list[i].ProxyInfo().ProviderName
			if name != "" && sections[name] == nil {
				order = append(order, name)
			}
			sections[name] = append(sections[name], i)
		}
		indices = indices[:0]
		for _, name := range order {
			items := sections[name]
			if name != "" {
				indices = append(indices, ^items[0])
			}
			indices = append(indices, items...)
		}
	}
	if len(indices) <= 65536 {
		if len(nodeIndexes.entries) >= 8 {
			nodeIndexes.entries = nodeIndexes.entries[:7]
		}
		nodeIndexes.entries = append([]indexEntry{{key, indices}}, nodeIndexes.entries...)
	}
	return indices
}

const dashboardPageSize = 64

func nodes(q DashboardQuery, filter matcher) dashboardResult {
	list, _ := members(q.Name, q.Provider)
	indices := orderNodes(q, list, filter)
	r := dashboardResult{Total: len(indices), Position: -1, Offset: q.Offset}
	if r.Offset < 0 || r.Offset >= r.Total {
		r.Offset = 0
	}
	if q.Focus != "" {
		for i, idx := range indices {
			if idx >= 0 && list[idx].Name() == q.Focus {
				r.Position = i
				r.Offset = i / dashboardPageSize * dashboardPageSize
				break
			}
		}
	}
	cache := make(map[C.Proxy]int)
	for i := r.Offset; i < len(indices) && i < r.Offset+dashboardPageSize; i++ {
		idx := indices[i]
		if idx < 0 {
			r.Nodes = append(r.Nodes, node{Name: list[^idx].ProxyInfo().ProviderName, Section: true})
			continue
		}
		p := list[idx]
		n := node{Name: p.Name(), Type: p.Type().String(), Provider: p.ProxyInfo().ProviderName, Delay: delayFor(p, cache)}
		if child, ok := p.Adapter().(outboundgroup.ProxyGroup); ok {
			n.Now, n.Group = child.Now(), true
		} else if p.SupportUDP() {
			if p.ProxyInfo().XUDP {
				n.Type += " / xudp"
			} else {
				n.Type += " / udp"
			}
		}
		r.Nodes = append(r.Nodes, n)
	}
	return r
}

var trafficSample struct {
	sync.Mutex
	at     time.Time
	totals map[string]int64
}

func speeds(names []string) map[string]int64 {
	trafficSample.Lock()
	defer trafficSample.Unlock()
	wanted := make(map[string]int64, len(names))
	for _, name := range names {
		wanted[name] = 0
	}
	next := make(map[string]int64)
	now := time.Now()
	elapsed := now.Sub(trafficSample.at).Seconds()
	if len(names) > 0 {
		statistic.DefaultManager.Range(func(t statistic.Tracker) bool {
			total := t.Info().DownloadTotal.Load()
			old, ok := trafficSample.totals[t.ID()]
			next[t.ID()] = total
			if ok && elapsed > 0 && elapsed < 3 && total > old {
				chain := t.Chains()
				for i, name := range chain {
					if _, ok := wanted[name]; !ok {
						continue
					}
					repeated := false
					for _, prev := range chain[:i] {
						if prev == name {
							repeated = true
							break
						}
					}
					if !repeated {
						wanted[name] += int64(float64(total-old) / elapsed)
					}
				}
			}
			return true
		})
	}
	trafficSample.at, trafficSample.totals = now, next
	return wanted
}

func Dashboard(q DashboardQuery) dashboardResult {
	switch q.Kind {
	case "catalogue":
		return catalogue()
	case "speeds":
		return dashboardResult{Speeds: speeds(q.Names)}
	case "icon":
		_, g := members(q.Name, false)
		if g != nil && len(g.Icon()) <= 131072 {
			return dashboardResult{Icon: g.Icon()}
		}
	case "summary":
		return summaries(q)
	case "matches", "nodes":
		m, err := compileSearch(q.Search + " " + q.Local)
		if err != nil {
			return dashboardResult{Error: err.Error()}
		}
		if q.Kind == "nodes" {
			return nodes(q, m)
		}
		return matchingGroups(q, m)
	}
	return dashboardResult{}
}

func ClearProxyFixed(name string) bool {
	p := tunnel.Proxies()[name]
	if p == nil || (p.Type() != C.Fallback && p.Type() != C.URLTest) {
		return false
	}
	s, ok := p.Adapter().(outboundgroup.SelectAble)
	if ok {
		s.ForceSet("")
	}
	return ok
}
