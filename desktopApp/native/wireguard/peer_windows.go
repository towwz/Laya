//go:build windows

package main

import (
	"encoding/binary"
	"net"
	"syscall"
	"unsafe"
)

// Which process opened a loopback connection, read from Windows' own TCP table
// (GetExtendedTcpTable, TCP_TABLE_OWNER_PID_CONNECTIONS). The engine's proxy
// listens on 127.0.0.1 only, but any program on the computer can reach that;
// this is what lets it tell Laya's connections from another program's.

var (
	iphlpapi            = syscall.NewLazyDLL("iphlpapi.dll")
	getExtendedTcpTable = iphlpapi.NewProc("GetExtendedTcpTable")
)

const (
	afInet                      = 2
	tcpTableOwnerPidConnections = 4
	errInsufficientBuffer       = 122
	tcpRowWords                 = 6 // MIB_TCPROW_OWNER_PID: state, local addr, local port, remote addr, remote port, pid
)

// ownerPID is the process that holds the client end of c (an accepted
// connection on the loopback listener), or 0 when Windows does not say.
func ownerPID(c net.Conn) uint32 {
	client, ok1 := c.RemoteAddr().(*net.TCPAddr)
	server, ok2 := c.LocalAddr().(*net.TCPAddr)
	if !ok1 || !ok2 || client.IP.To4() == nil {
		return 0
	}
	table := tcpTable()
	if len(table) < 4 {
		return 0
	}
	count := binary.LittleEndian.Uint32(table)
	rows := table[4:]
	clientIP := binary.LittleEndian.Uint32(client.IP.To4())
	serverIP := binary.LittleEndian.Uint32(server.IP.To4())
	for i := uint32(0); i < count; i++ {
		off := int(i) * tcpRowWords * 4
		if off+tcpRowWords*4 > len(rows) {
			break
		}
		word := func(n int) uint32 { return binary.LittleEndian.Uint32(rows[off+n*4:]) }
		// The client's row: its own end is the client address, its far end the listener.
		if word(1) == clientIP && netPort(word(2)) == client.Port &&
			word(3) == serverIP && netPort(word(4)) == server.Port {
			return word(5)
		}
	}
	return 0
}

// netPort reads a port the TCP table keeps in network byte order in the low 16 bits.
func netPort(raw uint32) int {
	return int(raw&0xff)<<8 | int(raw>>8&0xff)
}

func tcpTable() []byte {
	size := uint32(64 * 1024)
	for attempt := 0; attempt < 4; attempt++ {
		buf := make([]byte, size)
		ret, _, _ := getExtendedTcpTable.Call(
			uintptr(unsafe.Pointer(&buf[0])),
			uintptr(unsafe.Pointer(&size)),
			0,
			afInet,
			tcpTableOwnerPidConnections,
			0,
		)
		switch ret {
		case 0:
			return buf[:size]
		case errInsufficientBuffer:
			size += 16 * 1024 // the table may grow between the two calls
		default:
			return nil
		}
	}
	return nil
}

// onlyFrom accepts connections opened by process pid; with pid 0, it accepts all.
func onlyFrom(pid uint32) func(net.Conn) bool {
	if pid == 0 {
		return nil
	}
	return func(c net.Conn) bool { return ownerPID(c) == pid }
}
