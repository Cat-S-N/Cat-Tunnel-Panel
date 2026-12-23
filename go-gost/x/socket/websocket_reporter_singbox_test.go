package socket

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestSingboxRunning(t *testing.T) {
	dir := t.TempDir()
	script := `#!/bin/sh
case "$*" in
"show -p ActiveState -p SubState sing-box.service") printf '%s\n' "$SHOW"; exit "$SHOW_RC";;
"is-active sing-box.service"|"is-active sing-box") printf '%s\n' "$STATE"; exit "$STATE_RC";;
status*) printf 'Active: failed\nactive (running)\n'; exit 3;;
esac
exit 1
`
	if err := os.WriteFile(filepath.Join(dir, "systemctl"), []byte(script), 0755); err != nil {
		t.Fatal(err)
	}
	t.Setenv("PATH", dir)
	for _, tc := range []struct{ name, show, showRC, state, stateRC, want string }{
		{"plain", "ActiveState=active\nSubState=running", "0", "active", "0", "true"},
		{"legacy failure", "SubState=running\nActiveState=active", "0", "", "1", "true"},
		{"exited", "ActiveState=active\nSubState=exited", "0", "active", "0", "false"},
		{"failed", "ActiveState=failed\nSubState=failed", "0", "failed", "3", "false"},
		{"inactive", "", "1", "inactive", "3", "false"},
		{"compat", "", "1", "active (running)", "0", "true"},
		{"ambiguous", "", "1", "active", "0", ""},
		{"history", "", "1", "", "1", ""},
		{"probe error", "ActiveState=active\nSubState=running", "1", "active (running)", "1", ""},
	} {
		t.Run(tc.name, func(t *testing.T) {
			t.Setenv("SHOW", tc.show)
			t.Setenv("SHOW_RC", tc.showRC)
			t.Setenv("STATE", tc.state)
			t.Setenv("STATE_RC", tc.stateRC)
			data, err := json.Marshal(SystemInfo{SingboxRunning: isSingboxRunning()})
			if err != nil {
				t.Fatal(err)
			}
			var fields map[string]json.RawMessage
			if err = json.Unmarshal(data, &fields); err != nil {
				t.Fatal(err)
			}
			if got := string(fields["singbox_running"]); got != tc.want {
				t.Fatalf("got %q want %q", got, tc.want)
			}
		})
	}
}

func TestConfiguredSingboxRestarts(t *testing.T) {
	dir := t.TempDir()
	log := filepath.Join(dir, "calls")
	t.Setenv("PATH", dir)
	t.Setenv("CALLS", log)
	script := `#!/bin/sh
echo "$1" >> "$CALLS"
case "$1" in
show) printf '%s\n' "$SHOW"; exit "$SHOW_RC";;
is-active) echo inactive; exit 1;;
enable|restart) exit 0;;
esac
exit 1
`
	if err := os.WriteFile(filepath.Join(dir, "systemctl"), []byte(script), 0755); err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct{ name, show, rc, want string }{
		{"failed probe", "", "1", "show\nis-active\n"},
		{"bad exit", "ActiveState=inactive", "2", "show\n"},
		{"transition", "ActiveState=activating\nSubState=start", "0", "show\n"},
		{"stopped", "ActiveState=inactive\nSubState=dead", "0", "show\nenable\nrestart\n"},
		{"failed service", "ActiveState=failed\nSubState=failed", "0", "show\nenable\nrestart\n"},
		{"apply new config", "ActiveState=active\nSubState=running", "0", "show\nenable\nrestart\n"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			t.Setenv("SHOW", tc.show)
			t.Setenv("SHOW_RC", tc.rc)
			if err := os.WriteFile(log, nil, 0600); err != nil {
				t.Fatal(err)
			}
			err := restartConfiguredSingbox()
			calls, readErr := os.ReadFile(log)
			if readErr != nil || string(calls) != tc.want || (err == nil) != strings.Contains(tc.want, "restart") {
				t.Fatalf("calls=%q err=%v read=%v", calls, err, readErr)
			}
		})
	}
}
