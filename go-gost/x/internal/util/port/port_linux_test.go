package port

import (
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestTCPKillReaped(t *testing.T) {
	dir := t.TempDir()
	t.Setenv("PATH", dir)
	t.Setenv("PID_DIR", dir)
	const script = `#!/bin/sh
echo "$$" > "$PID_DIR/$4.pid"
case "$4" in
 *0) exec /bin/sleep 30 ;;
 *1) exit 1 ;;
esac
exit 0
`
	if err := os.WriteFile(filepath.Join(dir, "tcpkill"), []byte(script), 0755); err != nil {
		t.Fatal(err)
	}
	const n = 30
	var wg sync.WaitGroup
	for i := 0; i < n; i++ {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			_ = ForceClosePortConnections(fmt.Sprintf("127.0.0.1:%d", 10000+i))
		}(i)
	}
	wg.Wait()
	deadline := time.Now().Add(5 * time.Second)
	for {
		started, live, zombies := 0, 0, 0
		for i := 0; i < n; i++ {
			data, err := os.ReadFile(filepath.Join(dir, fmt.Sprintf("%d.pid", 10000+i)))
			pid := strings.TrimSpace(string(data))
			if err != nil || pid == "" {
				continue
			}
			started++
			stat, err := os.ReadFile("/proc/" + pid + "/stat")
			if os.IsNotExist(err) {
				continue
			}
			if err != nil {
				t.Fatal(err)
			}
			live++
			if strings.Contains(string(stat), ") Z ") {
				zombies++
			}
		}
		if started == n && live == 0 {
			t.Logf("started=%d remaining=%d zombies=%d", started, live, zombies)
			return
		}
		if time.Now().After(deadline) {
			t.Fatalf("started=%d remaining=%d zombies=%d", started, live, zombies)
		}
		time.Sleep(20 * time.Millisecond)
	}
}
