package tunnel

import (
	"encoding/json"
	"net/netip"
	"testing"
	"time"

	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/tunnel/statistic"
)

type testConnection struct {
	C.Connection
	id   string
	info statistic.TrackerInfo
}

func (c *testConnection) ID() string                   { return c.id }
func (c *testConnection) Info() *statistic.TrackerInfo { return &c.info }
func (c *testConnection) Close() error {
	statistic.DefaultManager.Leave(c)
	return nil
}

func TestConnections(t *testing.T) {
	a, b := &testConnection{id: "first"}, &testConnection{id: "second"}
	a.info.Metadata = &C.Metadata{
		Host: "example.org", DstPort: 443, SrcPort: 3210,
		SrcIP: netip.MustParseAddr("2001:db8::1"), DstIP: netip.MustParseAddr("192.0.2.2"),
		DstGeoIP: []string{"test"},
	}
	a.info.Start = time.UnixMilli(1234)
	a.info.Chain = C.Chain{"node", "group"}
	a.info.UploadTotal.Store(1 << 34)
	a.info.DownloadTotal.Store(17)
	for _, c := range []*testConnection{a, b} {
		statistic.DefaultManager.Join(c)
		defer statistic.DefaultManager.Leave(c)
	}

	list := QueryConnections()
	if len(list.Connections) != 2 {
		t.Fatal("missing connections")
	}
	row := connectionRow(a)
	if row.Host != "example.org" || row.Destination != "192.0.2.2" || row.Port != 443 ||
		row.SourceIP != "2001:db8::1" || row.Start != 1234 || row.Upload != 1<<34 ||
		row.Download != 17 || row.Chains[0] != "node" {
		t.Fatal("incorrect row")
	}
	if connectionRow(b).ID != b.id {
		t.Fatal("missing metadata must not drop the connection")
	}
	if data := QueryConnection(a.id); data == nil || data.Metadata.DstGeoIP[0] != "test" {
		t.Fatal("full metadata unavailable")
	}
	if !CloseConnection(a.id) || CloseConnection(a.id) || QueryConnection(a.id) != nil ||
		QueryConnection(b.id) == nil {
		t.Fatal("disconnect must apply only to the selected live ID")
	}
	CloseAllConnections()
	data, err := json.Marshal(QueryConnections().Connections)
	if err != nil || string(data) != "[]" {
		t.Fatal("empty snapshot must contain a JSON array")
	}
}
