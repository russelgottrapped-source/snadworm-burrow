package main

import (
	"os"
	"runtime"
	"time"
)

// bootAt is when this Burrow started, for the uptime the Health page shows.
var bootAt = time.Now()

// sysInfo is the live system reading the Health page pulls, in the spirit of Cockpit. Memory and disk are
// left at zero (and the card hidden) on a system we can't read them on, such as a Mac.
type sysInfo struct {
	Host     string `json:"host"`
	OS       string `json:"os"`
	Cores    int    `json:"cores"`
	Uptime   int64  `json:"uptime"` // seconds this Burrow has run
	MemUsed  uint64 `json:"memUsed"`
	MemAll   uint64 `json:"memAll"`
	DiskUsed uint64 `json:"diskUsed"`
	DiskAll  uint64 `json:"diskAll"`
}

func systemInfo(dir string) sysInfo {
	host, _ := os.Hostname()
	s := sysInfo{Host: host, OS: runtime.GOOS, Cores: runtime.NumCPU(), Uptime: int64(time.Since(bootAt).Seconds())}
	s.MemUsed, s.MemAll = sysMem()
	s.DiskUsed, s.DiskAll = sysDisk(dir)
	return s
}
