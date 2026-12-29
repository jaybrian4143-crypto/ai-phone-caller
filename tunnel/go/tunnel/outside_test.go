package tunnel

import (
	"context"
	"encoding/pem"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"slices"
	"testing"
	"time"
)

func TestOpensAnewOnlyWhenItStaysLostAndLessAndLess(t *testing.T) {
	var o outside
	now := time.Now()
	if again, anew := o.saw(true, now); anew || again != lookSeldom {
		t.Error("reached", again, anew)
	}
	if again, anew := o.saw(false, now); anew || again != lookSoon {
		t.Error("lost for the first time", again, anew)
	}
	if o.saw(true, now); !o.lost.IsZero() {
		t.Error("it was reached in between")
	}
	last := time.Duration(0)
	for range 9 {
		begun := now
		for anew := false; !anew; {
			var again time.Duration
			again, anew = o.saw(false, now)
			now = now.Add(again)
		}
		if took := now.Sub(begun); took < last || took < leastPatience || took > mostPatience+lookSeldom {
			t.Error("took", took, "after", last)
		} else {
			last = took
		}
	}
	if o.step() != "unreached" {
		t.Error("opening anew does not show yet that it helps")
	}
	if last < mostPatience {
		t.Error("does not get more patient", last)
	}
	if o.saw(true, now); o.step() != "open" {
		t.Error("it is reached")
	}
	if _, anew := o.saw(false, now); anew || o.patience != leastPatience {
		t.Error("begins again after it was reached", o.patience)
	}
}

func TestLooksWhoAnswers(t *testing.T) {
	defer func(before time.Duration) { answeredWithin = before }(answeredWithin)
	answeredWithin = 500 * time.Millisecond
	ours := httptest.NewTLSServer(http.NotFoundHandler())
	defer ours.Close()
	own := certificateOf(pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: ours.Certificate().Raw}))
	silent, err := net.Listen("tcp", "127.0.0.1:0") // takes connections and passes nothing on
	if err != nil {
		t.Fatal(err)
	}
	defer silent.Close()
	plain := httptest.NewServer(http.NotFoundHandler()) // like the login page of a Wi-Fi
	defer plain.Close()
	hangsUp, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer hangsUp.Close()
	go func() {
		for {
			visitor, err := hangsUp.Accept()
			if err != nil {
				return
			}
			visitor.Read(make([]byte, 4096)) // so that the end is an orderly one
			visitor.Close()
		}
	}()
	closed, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	closed.Close()
	for _, c := range []struct {
		name           string
		addresses      []string
		own            []byte
		reached, known bool
	}{
		{"this phone", []string{ours.Listener.Addr().String()}, own, true, true},
		{"this phone, through the second relay", []string{closed.Addr().String(), ours.Listener.Addr().String()}, own, true, true},
		{"this phone, while another relay is silent", []string{silent.Addr().String(), ours.Listener.Addr().String()}, own, true, true},
		{"somebody else with the same name", []string{ours.Listener.Addr().String()}, []byte("another"), false, false},
		{"nobody behind the relay", []string{silent.Addr().String()}, own, false, true},
		{"a relay that hangs up", []string{hangsUp.Addr().String()}, own, false, true},
		{"somebody without TLS", []string{plain.Listener.Addr().String()}, own, false, false},
		{"one silent, one without TLS", []string{plain.Listener.Addr().String(), silent.Addr().String()}, own, false, true},
		{"no relay", []string{closed.Addr().String()}, own, false, false},
		{"no address", nil, own, false, false},
	} {
		if reached, known := look(context.Background(), c.addresses, "example.com", c.own); reached != c.reached || known != c.known {
			t.Errorf("%s: reached %t, known %t", c.name, reached, known)
		}
	}
	ctx, cancel := context.WithCancel(context.Background())
	time.AfterFunc(100*time.Millisecond, cancel)
	if _, known := look(ctx, []string{silent.Addr().String()}, "example.com", own); known {
		t.Error("switched off in the middle says nothing")
	}
}

func TestTheDirectWayIsNotTheOneFromOutside(t *testing.T) {
	var found []netip.Addr
	for _, a := range []string{"100.101.102.103", "fd7a:115c:a1e0::1", "192.168.1.2", "127.0.0.1", "::ffff:10.0.0.1", "103.84.155.80", "2001:4860::1"} {
		found = append(found, netip.MustParseAddr(a))
	}
	if got := public(found); !slices.Equal(got, []string{"103.84.155.80:443", "[2001:4860::1]:443"}) {
		t.Error(got)
	}
}

func TestANetworkThatKeepsChangingDoesNotPutOffTheLook(t *testing.T) {
	now := time.Now()
	due := now.Add(lookSeldom)
	for range 10 {
		due = sooner(due, now)
		now = now.Add(5 * time.Second)
	}
	if wanted := now.Add(lookSoon - 50*time.Second); !due.Equal(wanted) {
		t.Error("due", due.Sub(wanted), "too late")
	}
}

func TestShowsWhetherItIsReached(t *testing.T) {
	for _, c := range []struct {
		step    string
		reached bool
		then    string
	}{{"open", true, "open"}, {"open", false, "unreached"}, {"unreached", false, "unreached"}, {"unreached", true, "open"}, {"login", false, "login"}, {"login", true, "login"}} {
		s := State{Step: c.step}
		if afterLook(&s, c.reached); s.Step != c.then || s.Seen != c.reached {
			t.Errorf("%+v: %+v", c, s)
		}
	}
}
