//go:build windows

package main

import (
	"net"
	"os"
	"testing"
)

func acceptOne(t *testing.T) (net.Conn, net.Conn) {
	t.Helper()
	l, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer l.Close()
	client, err := net.Dial("tcp4", l.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	server, err := l.Accept()
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { client.Close(); server.Close() })
	return client, server
}

func TestOwnerPIDFindsThisProcess(t *testing.T) {
	_, server := acceptOne(t)
	if got, want := ownerPID(server), uint32(os.Getpid()); got != want {
		t.Fatalf("ownerPID = %d, want %d", got, want)
	}
}

func TestOnlyFromAcceptsItsOwnerAndRefusesOthers(t *testing.T) {
	_, server := acceptOne(t)
	if !onlyFrom(uint32(os.Getpid()))(server) {
		t.Fatal("a connection from the owner was refused")
	}
	if onlyFrom(uint32(os.Getpid()) + 1)(server) {
		t.Fatal("a connection from another process was accepted")
	}
	if onlyFrom(0) != nil {
		t.Fatal("pid 0 should check nothing")
	}
}
