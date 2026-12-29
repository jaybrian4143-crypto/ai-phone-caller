package tunnel

import (
	"bytes"
	"context"
	"crypto/tls"
	"encoding/pem"
	"errors"
	"io"
	"net"
	"net/netip"
	"syscall"
	"time"
)

// Tailscale can take the phone for connected, and so can the phone, while nothing that comes in from outside is passed on
// (seen on 2026-12-29 after a restart of the phone, for at least 15 minutes, until the tunnel was opened anew). Only a look
// from outside shows that.

const (
	lookSoon      = 20 * time.Second // after opening, when the network is another one, and when it was not reached
	lookSeldom    = 10 * time.Minute
	leastPatience = 40 * time.Second
	mostPatience  = time.Hour
)

// answeredWithin is how long a relay may take to get an answer from this phone. Shorter in the test.
var answeredWithin = 12 * time.Second

// outside decides what follows from such looks.
type outside struct {
	lost     time.Time     // since when it is not reached, or zero
	patience time.Duration // how long that may last until the tunnel is opened anew. Doubles, in case that does not help
}

// saw takes what the last look has shown and says when to look again, or that the tunnel has to be opened anew.
func (o *outside) saw(reached bool, now time.Time) (again time.Duration, anew bool) {
	if reached {
		*o = outside{}
		return lookSeldom, false
	}
	o.patience = max(o.patience, leastPatience)
	if o.lost.IsZero() {
		o.lost = now
	}
	if now.Sub(o.lost) < o.patience {
		return min(max(lookSoon, o.patience/4), lookSeldom), false
	}
	o.lost, o.patience = time.Time{}, min(2*o.patience, mostPatience)
	return 0, true
}

// step is what the app shows once the tunnel is open. After it was lost, only a look that finds the phone makes that good again.
func (o *outside) step() string {
	if o.patience > 0 {
		return "unreached"
	}
	return "open"
}

// sooner is when to look after the network has changed. It never puts off what is due, or a network that keeps changing would.
func sooner(due, now time.Time) time.Time {
	if soon := now.Add(lookSoon); soon.Before(due) {
		return soon
	}
	return due
}

var shared = netip.MustParsePrefix("100.64.0.0/10") // where Tailscale has its own addresses

// public leaves out what does not lead through the relays: in a network of Tailscale, and on a phone with its app, the name
// leads here directly.
func public(found []netip.Addr) (addresses []string) {
	for _, a := range found {
		if a = a.Unmap(); a.IsGlobalUnicast() && !a.IsPrivate() && !shared.Contains(a) {
			addresses = append(addresses, netip.AddrPortFrom(a, 443).String())
		}
	}
	return addresses
}

// relays asks the network, and somebody else only when that knows no more than the direct way.
func relays(ctx context.Context, domain string) []string {
	ctx, cancel := context.WithTimeout(ctx, 15*time.Second)
	defer cancel()
	other := &net.Resolver{PreferGo: true, Dial: func(ctx context.Context, network, _ string) (net.Conn, error) {
		return (&net.Dialer{Timeout: 4 * time.Second}).DialContext(ctx, network, "1.1.1.1:53")
	}}
	for _, resolver := range []*net.Resolver{net.DefaultResolver, other} {
		if found, err := resolver.LookupNetIP(ctx, "ip", domain); err == nil {
			if addresses := public(found); len(addresses) > 0 {
				return addresses
			}
		}
	}
	return nil
}

// look goes to all relays at once, like anybody else, and sees whether this phone answers there, with own, its certificate.
// One is enough. known is false when they say nothing: none can be reached from here, or somebody in between answers instead.
func look(ctx context.Context, addresses []string, domain string, own []byte) (reached, known bool) {
	seen := make(chan sight, len(addresses))
	for _, address := range addresses {
		go func() { seen <- through(ctx, address, domain, own) }()
	}
	for range addresses {
		switch <-seen {
		case phone:
			return true, true
		case nobody:
			known = true
		}
	}
	return false, known && ctx.Err() == nil
}

type sight int

const (
	nothing sight = iota // that says anything about the relay
	nobody               // it takes the connection and does not pass it on
	phone
)

func through(ctx context.Context, address, domain string, own []byte) sight {
	way, err := (&net.Dialer{Timeout: 5 * time.Second}).DialContext(ctx, "tcp", address)
	if err != nil {
		return nothing
	}
	defer way.Close()
	limit, cancel := context.WithTimeout(ctx, answeredWithin)
	defer cancel()
	// Nothing is sent and nobody is trusted. It only counts whose certificate it is.
	visitor := tls.Client(way, &tls.Config{ServerName: domain, InsecureSkipVerify: true})
	err = visitor.HandshakeContext(limit)
	switch {
	case err == nil && bytes.Equal(visitor.ConnectionState().PeerCertificates[0].Raw, own):
		return phone
	case errors.Is(err, context.DeadlineExceeded), errors.Is(err, io.EOF), errors.Is(err, syscall.ECONNRESET):
		return nobody
	}
	return nothing // somebody else has answered, like the login page of a Wi-Fi
}

// certificateOf takes the first one of what Tailscale keeps for this phone, which is the one that it shows to visitors.
func certificateOf(pair []byte) []byte {
	if block, _ := pem.Decode(pair); block != nil && block.Type == "CERTIFICATE" {
		return block.Bytes
	}
	return nil
}
