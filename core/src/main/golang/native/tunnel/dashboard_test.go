package tunnel

import (
	"fmt"
	"testing"

	"cfa/native/progress"
	C "github.com/metacubex/mihomo/constant"
)

type dashboardProxy struct {
	C.Proxy
	name  string
	delay uint16
}

func (p *dashboardProxy) Name() string            { return p.name }
func (p *dashboardProxy) Adapter() C.ProxyAdapter { return p }
func (p *dashboardProxy) Type() C.AdapterType     { return C.Direct }
func (p *dashboardProxy) DelayHistory() []C.DelayHistory {
	return []C.DelayHistory{{Delay: p.delay}}
}

func TestGroupProgressAcrossBatches(t *testing.T) {
	test := &groupTest{delays: make(map[string]int), total: 28}
	batch := make([]progress.Delay, test.total)
	for i := range batch {
		batch[i].Name = fmt.Sprint(i)
		if i%4 != 0 && i != 27 {
			batch[i].Delay = 120
		}
	}
	test.record(batch[:13])
	if r := batch[12]; r.Completed != 13 || r.Total != 28 || r.Passed != 9 {
		t.Fatalf("wrong partial counts: %+v", r)
	}
	snapshot := test.snapshot()
	test.record(batch[13:])
	if r := batch[27]; r.Completed != 28 || r.Total != 28 || r.Passed != 20 || len(snapshot) != 13 {
		t.Fatalf("wrong final counts or mutated previous snapshot: %+v", r)
	}
}

func TestGroupDescendingDelayDuringCheck(t *testing.T) {
	q := DashboardQuery{Name: t.Name(), Sort: "-delay"}
	list := make([]C.Proxy, dashboardPageSize+2)
	for i := range list {
		list[i] = &dashboardProxy{name: fmt.Sprint(i), delay: 900}
	}
	last := len(list) - 1
	test := &groupTest{delays: make(map[string]int), total: len(list)}
	activeGroupTests.Store(q.Name, test)
	defer activeGroupTests.Delete(q.Name)

	test.record([]progress.Delay{{Name: list[last].Name(), Delay: 80}})
	if got := orderNodes(q, list, nil); got[0] != last {
		t.Fatal("old averages displaced the first result from the next page")
	}
	test.record([]progress.Delay{{Name: "0"}, {Name: "1", Delay: 150}, {Name: "2", Delay: 150}})
	q.Version++
	if got := orderNodes(q, list, nil); got[0] != 1 || got[1] != 2 || got[2] != last {
		t.Fatalf("expected stable descending averages before pending and failed nodes: %v", got)
	}
	q.Hide = true
	if got := orderNodes(q, list, nil); len(got) != len(list)-1 || got[0] != 1 {
		t.Fatal("hide must exclude the new failure without losing pending nodes with a history")
	}
	q.Hide = false
	q.Version++
	activeGroupTests.Delete(q.Name)
	list[0] = &dashboardProxy{name: "0"}
	if got := orderNodes(q, list, nil); got[len(got)-1] != 0 {
		t.Fatal("unavailable nodes must stay last after completion")
	}
}
