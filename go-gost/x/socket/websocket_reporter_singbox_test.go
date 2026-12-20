package socket

import "testing"

func TestIsSystemdActiveOutput(t *testing.T) {
	for _, tc := range []struct{ name, output string; want bool }{
		{"plain", "active\n", true},
		{"running", "active (running)\n", true},
		{"status", "● sing-box.service - sing-box\n   Active: active (running) since today\n", true},
		{"inactive", "inactive\n", false},
		{"failed", "Active: failed (Result: exit-code)\n", false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			if got := isSystemdActiveOutput(tc.output); got != tc.want { t.Fatalf("got %v, want %v", got, tc.want) }
		})
	}
}
