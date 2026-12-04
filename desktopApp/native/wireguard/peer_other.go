//go:build !windows

package main

import "net"

// The app-wide tunnel is built for Windows only; elsewhere nothing is checked.
func onlyFrom(pid uint32) func(net.Conn) bool { return nil }
