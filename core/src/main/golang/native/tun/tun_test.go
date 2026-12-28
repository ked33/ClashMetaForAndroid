package tun

import (
	"testing"

	C "github.com/metacubex/mihomo/constant"
)

func TestController(t *testing.T) {
	for input, want := range map[string]string{
		"": "cubic", "unknown": "cubic", "CUBIC": "cubic", "BBR3": "bbr3", "reno": "reno", "bbr": "bbr",
	} {
		if got := controller(C.TunMips, input); got != want {
			t.Errorf("MIPS %q: got %q, want %q", input, got, want)
		}
	}
	for _, stack := range []C.TUNStack{C.TunSystem, C.TunMixed, C.TunGvisor} {
		if got := controller(stack, "bbr3"); got != "" {
			t.Errorf("unexpected controller for %s: %s", stack, got)
		}
	}
}
