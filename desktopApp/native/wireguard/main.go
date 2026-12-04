package main

// laya-wg is the desktop build of the app-local WireGuard engine.
//
// Laya starts it as a child process, writes ONE JSON line to its stdin and reads
// ONE JSON line back from its stdout:
//
//	in:  {"profile":"<contents of a WireGuard .conf>","openConnect":true,"check":false,"ownerPid":1234}
//	out: {"ok":true,"port":51234}                      (engine is listening on 127.0.0.1:port)
//	     {"ok":false,"error":"..."}
//
// With "check" set, the engine also resolves a hostname through the tunnel and
// reports "tunnel":true and "lookupMs" when the peer answered.
//
// The process runs until its stdin is closed, which is what happens when Laya
// exits or ends the sign-in, so it can never outlive the app. No TUN device, no
// route and no system VPN is created: the only sockets are the WireGuard UDP
// socket and the loopback listener.

import (
	"bufio"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"io"
	"os"
	"time"
)

type helperRequest struct {
	Profile     string `json:"profile"`
	OpenConnect bool   `json:"openConnect"`
	Check       bool   `json:"check"`
	// OwnerPid is Laya's process id. With it set, an HTTP CONNECT without
	// credentials is taken only from a connection Laya itself opened.
	OwnerPid uint32 `json:"ownerPid"`
}

type helperReply struct {
	OK       bool   `json:"ok"`
	Port     int    `json:"port,omitempty"`
	Error    string `json:"error,omitempty"`
	Tunnel   *bool  `json:"tunnel,omitempty"`
	LookupMs int64  `json:"lookupMs,omitempty"`
}

func reply(r helperReply) {
	line, _ := json.Marshal(r)
	os.Stdout.Write(append(line, '\n'))
}

func randomSecret() string {
	b := make([]byte, 24)
	if _, err := rand.Read(b); err != nil {
		// Never fall back to something guessable.
		os.Exit(3)
	}
	return hex.EncodeToString(b)
}

func main() {
	in := bufio.NewReaderSize(os.Stdin, 128*1024)
	line, err := in.ReadBytes('\n')
	if err != nil && len(line) == 0 {
		reply(helperReply{Error: "no request received"})
		os.Exit(2)
	}
	var req helperRequest
	if err := json.Unmarshal(line, &req); err != nil {
		reply(helperReply{Error: "request was not valid"})
		os.Exit(2)
	}
	profile, err := ParseProfile(req.Profile)
	if err != nil {
		reply(helperReply{Error: err.Error()})
		os.Exit(1)
	}
	// SOCKS5 always needs these; HTTP CONNECT may skip them with OpenConnect.
	engine, err := StartEngine(profile, "laya", randomSecret(), EngineOptions{
		OpenConnect: req.OpenConnect,
		AllowPeer:   onlyFrom(req.OwnerPid),
	})
	if err != nil {
		reply(helperReply{Error: err.Error()})
		os.Exit(1)
	}
	out := helperReply{OK: true, Port: engine.Port()}
	if req.Check {
		count, took, lookupErr := engine.Lookup("www.google.com", 10*time.Second)
		tunnel := lookupErr == nil && count > 0
		out.Tunnel = &tunnel
		out.LookupMs = took.Milliseconds()
	}
	reply(out)

	// Held open by the parent; closing it (or the parent dying) ends the tunnel.
	io.Copy(io.Discard, in)
	engine.Close()
}
