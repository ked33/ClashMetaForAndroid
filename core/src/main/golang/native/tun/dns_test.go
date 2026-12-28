package tun_test

import (
	"context"
	"net/netip"
	"os"
	"os/exec"
	"path/filepath"
	"testing"
	"time"

	"cfa/native/config"

	"github.com/metacubex/bbolt"
	"github.com/metacubex/mihomo/component/profile/cachefile"
	"github.com/metacubex/mihomo/component/resolver"
	C "github.com/metacubex/mihomo/constant"
	"github.com/miekg/dns"
)

func TestTunFakeIPRoundTrip(t *testing.T) {
	// Mihomo opens the cache once per process, including a failed open.
	mode := os.Getenv("CMFA_TEST_DNS_CACHE")
	if mode == "" {
		for _, scenario := range []string{"available", "locked"} {
			t.Run(scenario, func(t *testing.T) {
				cmd := exec.Command(os.Args[0], "-test.run=^TestTunFakeIPRoundTrip$")
				cmd.Env = append(os.Environ(), "CMFA_TEST_DNS_CACHE="+scenario)
				if out, err := cmd.CombinedOutput(); err != nil {
					t.Fatalf("%v\n%s", err, out)
				}
			})
		}
		return
	}

	dir := t.TempDir()
	C.SetHomeDir(dir)
	// Test both pools even on runners without a public IPv6 address.
	t.Setenv("SKIP_SYSTEM_IPV6_CHECK", "true")
	config.LoadDefault()
	if _, err := os.Stat(C.Path.Cache()); !os.IsNotExist(err) {
		t.Fatalf("idle core touched the service cache: %v", err)
	}
	if mode == "locked" {
		other, err := bbolt.Open(C.Path.Cache(), 0600, &bbolt.Options{Timeout: time.Second})
		if err != nil {
			t.Fatal(err)
		}
		defer other.Close()
	}

	const profile = `proxies:
  - {name: test, type: direct}
ipv6: true
dns:
  enable: true
  ipv6: true
  enhanced-mode: fake-ip
  fake-ip-range: 198.18.0.0/16
  fake-ip-range6: 2001:db8::/64
  nameserver: [192.0.2.1]
`
	if err := os.WriteFile(filepath.Join(dir, "config.yaml"), []byte(profile), 0600); err != nil {
		t.Fatal(err)
	}
	if err := config.Load(dir); err != nil {
		t.Fatal(err)
	}
	db := cachefile.Cache().DB
	if (db != nil) != (mode == "available") {
		t.Fatalf("unexpected database state for %s", mode)
	}
	if db != nil {
		defer db.Close()
	}

	const host = "roundtrip.test"
	for _, qtype := range []uint16{dns.TypeA, dns.TypeAAAA} {
		var first netip.Addr
		for i := 0; i < 2; i++ {
			query := new(dns.Msg).SetQuestion(host+".", qtype)
			reply, err := resolver.ServeMsg(context.Background(), query)
			if err != nil || reply == nil || len(reply.Answer) != 1 {
				t.Fatalf("query type %d failed: %v", qtype, err)
			}
			var ip netip.Addr
			switch rr := reply.Answer[0].(type) {
			case *dns.A:
				ip, _ = netip.AddrFromSlice(rr.A)
			case *dns.AAAA:
				ip, _ = netip.AddrFromSlice(rr.AAAA)
			}
			ip = ip.Unmap()
			if !resolver.IsFakeIP(ip) || ip.Is4() != (qtype == dns.TypeA) {
				t.Fatalf("unexpected Fake-IP %v for type %d", ip, qtype)
			}
			if first.IsValid() && first != ip {
				t.Fatalf("repeated query changed address from %v to %v", first, ip)
			}
			first = ip
			if got, ok := resolver.FindHostByIP(ip); !ok || got != host {
				t.Fatalf("reverse mapping for %v returned %q, found=%v", ip, got, ok)
			}
		}
	}
}
