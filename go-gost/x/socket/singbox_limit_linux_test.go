package socket

import (
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"testing"

	"golang.org/x/sys/unix"
)

// 仅限制测试子进程。root 可绕过 RLIMIT_NPROC，不在宿主机制造 PID 压力。
func TestSingboxForkLimit(t *testing.T) {
	if os.Geteuid() == 0 {
		t.Skip("root bypasses RLIMIT_NPROC")
	}
	if os.Getenv("SINGBOX_LIMIT_TEST") != "child" {
		cmd := exec.Command(os.Args[0], "-test.run=^TestSingboxForkLimit$", "-test.v")
		cmd.Env = append(os.Environ(), "SINGBOX_LIMIT_TEST=child", "GOMAXPROCS=1")
		out, err := cmd.CombinedOutput()
		if err != nil {
			t.Fatalf("%v: %s", err, out)
		}
		t.Log(string(out))
		return
	}
	dir := t.TempDir()
	ctl := filepath.Join(dir, "systemctl")
	if err := os.WriteFile(ctl, []byte("#!/bin/sh\nexit 0\n"), 0755); err != nil {
		t.Fatal(err)
	}
	t.Setenv("PATH", dir)
	if err := exec.Command(ctl).Run(); err != nil {
		t.Fatal(err)
	}
	var lim unix.Rlimit
	if err := unix.Getrlimit(unix.RLIMIT_NPROC, &lim); err != nil {
		t.Fatal(err)
	}
	low := lim
	low.Cur = 0
	if err := unix.Setrlimit(unix.RLIMIT_NPROC, &low); err != nil {
		t.Fatal(err)
	}
	err := exec.Command(ctl).Run()
	state := isSingboxRunning()
	restartErr := restartConfiguredSingbox()
	if e := unix.Setrlimit(unix.RLIMIT_NPROC, &lim); e != nil {
		t.Fatal(e)
	}
	if !errors.Is(err, unix.EAGAIN) || state != nil || restartErr == nil {
		t.Fatalf("control=%v state=%v restart=%v", err, state, restartErr)
	}
}
