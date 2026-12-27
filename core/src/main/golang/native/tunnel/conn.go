package tunnel

import (
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/tunnel/statistic"
)

// Only copy fields needed for the list. QueryConnection returns the full tracker on demand.
type ConnectionRow struct {
	ID          string   `json:"id"`
	Network     string   `json:"network,omitempty"`
	Type        string   `json:"type,omitempty"`
	SourceIP    string   `json:"sourceIP,omitempty"`
	SourcePort  uint16   `json:"sourcePort,omitempty"`
	Host        string   `json:"host,omitempty"`
	Destination string   `json:"destinationIP,omitempty"`
	Port        uint16   `json:"destinationPort,omitempty"`
	Process     string   `json:"process,omitempty"`
	Rule        string   `json:"rule,omitempty"`
	RulePayload string   `json:"rulePayload,omitempty"`
	Chains      []string `json:"chains,omitempty"`
	Start       int64    `json:"start"`
	Upload      int64    `json:"upload"`
	Download    int64    `json:"download"`
}

type ConnectionsSnapshot struct {
	DownloadTotal int64           `json:"downloadTotal"`
	UploadTotal   int64           `json:"uploadTotal"`
	Connections   []ConnectionRow `json:"connections"`
}

func connectionRow(c statistic.Tracker) ConnectionRow {
	info := c.Info()
	row := ConnectionRow{
		ID:          c.ID(),
		Rule:        info.Rule,
		RulePayload: info.RulePayload,
		Chains:      info.Chain,
		Start:       info.Start.UnixMilli(),
		Upload:      info.UploadTotal.Load(),
		Download:    info.DownloadTotal.Load(),
	}
	if m := info.Metadata; m != nil {
		row.Network = m.NetWork.String()
		row.Type = m.Type.String()
		if m.SrcIP.IsValid() {
			row.SourceIP = m.SrcIP.String()
		}
		if m.DstIP.IsValid() {
			row.Destination = m.DstIP.String()
		}
		row.SourcePort = m.SrcPort
		row.Host = m.Host
		if row.Host == "" {
			row.Host = m.SniffHost
		}
		row.Port = m.DstPort
		row.Process = m.Process
		if row.Process == "" {
			row.Process = m.ProcessPath
		}
	}
	return row
}

func QueryConnections() *ConnectionsSnapshot {
	result := &ConnectionsSnapshot{Connections: make([]ConnectionRow, 0)}
	result.UploadTotal, result.DownloadTotal = statistic.DefaultManager.Total()
	statistic.DefaultManager.Range(func(c statistic.Tracker) bool {
		result.Connections = append(result.Connections, connectionRow(c))
		return true
	})
	return result
}

func QueryConnection(id string) *statistic.TrackerInfo {
	if c := statistic.DefaultManager.Get(id); c != nil {
		return c.Info()
	}
	return nil
}

func CloseConnection(id string) bool {
	if c := statistic.DefaultManager.Get(id); c != nil {
		return c.Close() == nil
	}
	return false
}

func CloseAllConnections() {
	statistic.DefaultManager.Range(func(c statistic.Tracker) bool {
		_ = c.Close()
		return true
	})
}

func closeMatch(filter func(conn C.Connection) bool) {
	statistic.DefaultManager.Range(func(c statistic.Tracker) bool {
		if filter(c) {
			_ = c.Close()
		}
		return true
	})
}

func closeConnByGroup(name string) {
	closeMatch(func(conn C.Connection) bool {
		for _, c := range conn.Chains() {
			if c == name {
				return true
			}
		}

		return false
	})
}
