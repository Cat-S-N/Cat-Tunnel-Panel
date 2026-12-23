package port

import (
	"context"
	"fmt"
	"net"
	"os/exec"
	"strconv"
	"time"
)

func ForceClosePortConnections(addr string) (err error) {
	defer func() {
		if r := recover(); r != nil {
			fmt.Printf("⚠️ ForceClosePortConnections panic recovered: %v\n", r)
			err = nil // 永远返回 nil
		}
	}()

	if addr == "" {
		fmt.Println("⚠️ 地址为空")
		return nil
	}

	_, portStr, err := net.SplitHostPort(addr)
	if err != nil {
		fmt.Printf("⚠️ 地址解析失败: %v\n", err)
		return nil
	}

	port, err := strconv.Atoi(portStr)
	if err != nil {
		fmt.Printf("⚠️ 端口非法: %v\n", err)
		return nil
	}

	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	cmd := exec.CommandContext(ctx, "tcpkill", "-i", "any", "port", strconv.Itoa(port))
	if err := cmd.Start(); err != nil {
		cancel()
		fmt.Printf("⚠️ 启动 tcpkill 失败: %v\n", err)
		return nil
	}
	// 一次 Start 只有一个 Wait。自然退出立即回收，超时由 CommandContext 终止后回收。
	go func() {
		defer cancel()
		_ = cmd.Wait()
	}()

	fmt.Printf("✅ 正在断开端口 %d 上的所有连接...\n", port)
	return nil
}
