// Package tunnel makes the phone reachable for the assistants of the user: a public address through Tailscale Funnel.
// The encryption ends here, on the phone. What is asked and answered is decided by the app, see carrier.go.
package tunnel

import (
	"context"
	"encoding/json"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"sync"
	"time"

	"tailscale.com/client/local"
	"tailscale.com/envknob"
	"tailscale.com/tsnet"
)

// State is what the app shows. It holds no keys.
type State struct {
	Step   string `json:"step"`             // starting, login, approval, https, address, certificate, open, unreached, stopping, stopped
	Login  string `json:"login,omitempty"`  // the page of Tailscale on which the user adds this phone
	Origin string `json:"origin,omitempty"` // https:// and the public name
	Error  string `json:"error,omitempty"`
	Seen   bool   `json:"seen,omitempty"` // the last look from outside has found this phone
}

var (
	mu      sync.Mutex
	state   = State{Step: "stopped"}
	stop    context.CancelFunc
	ended   chan struct{}
	changed func() // tells Tailscale that the network is another one
	moved   = make(chan struct{}, 1)
	carry   = newCarrier()
)

// Logf takes what Tailscale reports. It stays silent in the app: the lines name addresses and the login page.
var Logf = func(string, ...any) {}

func quiet() *log.Logger { return log.New(io.Discard, "", 0) }

func change(f func(*State)) {
	mu.Lock()
	defer mu.Unlock()
	if state.Step != "stopping" && state.Step != "stopped" {
		f(&state)
	}
}

func step(name string) { change(func(s *State) { s.Step, s.Error, s.Seen = name, "", false }) }
func fail(err error)   { change(func(s *State) { s.Error = err.Error() }) }

// Status returns the state as JSON.
func Status() string {
	mu.Lock()
	defer mu.Unlock()
	b, _ := json.Marshal(state)
	return string(b)
}

// Next waits for a request from outside and returns it as JSON, or nil after a second.
func Next() []byte { return carry.next(time.Second) }

// Reply answers the request with this ticket.
func Reply(ticket int64, answer []byte) { carry.reply(ticket, answer) }

// NetworkChanged has to be called when the phone goes from one network to another. Android hides that from Tailscale,
// which would only look every ten minutes.
func NetworkChanged() {
	mu.Lock()
	tell := changed
	mu.Unlock()
	if tell != nil {
		tell()
	}
	select {
	case moved <- struct{}{}:
	default:
	}
}

// Start opens the Funnel in the background and returns false while an earlier one has not ended: two of them must never
// share dir, which is private to the app and keeps the identity of this phone and its certificate.
func Start(dir, hostname string) bool {
	mu.Lock()
	defer mu.Unlock()
	if stop != nil {
		return false
	}
	// Tailscale would otherwise send its logs to its maker.
	envknob.SetNoLogsNoSupport()
	log.SetOutput(io.Discard)
	os.Setenv("HOME", dir)
	os.Setenv("TMPDIR", dir)
	var ctx context.Context
	ctx, stop = context.WithCancel(context.Background())
	ended = make(chan struct{})
	state = State{Step: "starting"}
	go func(done chan struct{}) {
		view := &outside{}
		for run(ctx, done, dir, hostname, view) {
			step("starting")
		}
		mu.Lock()
		stop, changed, state = nil, nil, State{Step: "stopped", Error: state.Error}
		mu.Unlock()
		close(done)
	}(ended)
	return true
}

// Stop closes everything and waits for it, at most fifteen seconds. It returns false if something is still open then;
// Start stays refused until it has ended.
func Stop() bool {
	mu.Lock()
	cancel, done := stop, ended
	if cancel == nil {
		mu.Unlock()
		return true
	}
	state = State{Step: "stopping"}
	mu.Unlock()
	cancel()
	select {
	case <-done:
		return true
	case <-time.After(15 * time.Second):
		return false
	}
}

// run opens it and returns when ctx is over or it cannot be opened, or true when it has to be opened anew.
func run(ctx context.Context, done <-chan struct{}, dir, hostname string, view *outside) (anew bool) {
	server := &tsnet.Server{Dir: dir, Hostname: hostname, Logf: Logf, UserLogf: Logf}
	if err := server.Start(); err != nil {
		fail(err)
		return false
	}
	defer server.Close()
	// Tailscale waits for the login without regard to ctx in places. Closing it ends that, after a while for the
	// orderly way.
	defer context.AfterFunc(ctx, func() {
		select {
		case <-done:
		case <-time.After(5 * time.Second):
			server.Close()
		}
	})()
	if monitor, ok := server.Sys().NetMon.GetOK(); ok {
		mu.Lock()
		changed = monitor.InjectEvent
		mu.Unlock()
	}
	client, err := server.LocalClient()
	if err != nil {
		fail(err)
		return false
	}
	domain := untilRunning(ctx, client)
	if domain == "" {
		return false
	}
	step("address")
	for ctx.Err() == nil {
		// Not only for visitors from outside: a device of the user that is in the same network, even this very phone,
		// is sent here directly by the name. The page of the sign-in would be refused there.
		listener, err := server.ListenFunnel("tcp", ":443")
		if err == nil {
			err = serve(ctx, listener, func(open context.Context, over func()) {
				change(func(s *State) { s.Step, s.Error, s.Origin = "certificate", "", "https://"+domain })
				if certificate(open, client, domain) && watch(open, client, domain, view) {
					anew = true
					over()
				}
			})
		}
		if anew {
			return ctx.Err() == nil
		}
		if err != nil && ctx.Err() == nil { // for example because Funnel is not allowed for this phone yet
			step("address")
			fail(err)
			wait(ctx, 15*time.Second)
		}
	}
	return false
}

// serve answers on listener until ctx is over or meanwhile says so, which gives nil, or until that is not possible any more.
// meanwhile runs at the same time and is over when its context is.
func serve(ctx context.Context, listener net.Listener, meanwhile func(open context.Context, over func())) error {
	web := &http.Server{Handler: carry, ReadTimeout: 20 * time.Second, WriteTimeout: 40 * time.Second,
		IdleTimeout: 60 * time.Second, MaxHeaderBytes: 32 << 10, ErrorLog: quiet()}
	open, over := context.WithCancel(ctx)
	defer over()
	broken := make(chan error, 1)
	go func() {
		broken <- web.Serve(listener)
		over()
	}()
	meanwhile(open, over)
	<-open.Done()
	var err error
	if ctx.Err() == nil {
		select {
		case err = <-broken: // is there before open is over, if that is why
		default:
		}
	}
	closing, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	web.Shutdown(closing)
	listener.Close()
	return err
}

// untilRunning waits for the login and returns the public name of this phone.
func untilRunning(ctx context.Context, client *local.Client) string {
	for ctx.Err() == nil {
		st, err := client.StatusWithoutPeers(ctx)
		switch {
		case err != nil:
			fail(err)
		case st.BackendState == "Running" && len(st.CertDomains) > 0:
			change(func(s *State) { s.Login = "" })
			return st.CertDomains[0]
		case st.BackendState == "Running":
			change(func(s *State) { s.Step, s.Error, s.Login = "https", "", "" })
		case st.BackendState == "NeedsMachineAuth":
			change(func(s *State) { s.Step, s.Error, s.Login = "approval", "", "" })
		case st.AuthURL != "":
			change(func(s *State) { s.Step, s.Error, s.Login = "login", "", st.AuthURL })
		}
		wait(ctx, time.Second)
	}
	return ""
}

// certificate fetches the certificate before the first visitor needs it, and only returns false when ctx is over. It gets
// slower, because the issuer locks a name out after some failures.
func certificate(ctx context.Context, client *local.Client, domain string) bool {
	for pause := time.Minute; ctx.Err() == nil; pause = min(4*pause, time.Hour) {
		for needsLogin(ctx, client, "certificate") {
			wait(ctx, 5*time.Second)
		}
		limit, cancel := context.WithTimeout(ctx, 4*time.Minute)
		_, _, err := client.CertPair(limit, domain)
		cancel()
		if err == nil {
			return true
		}
		fail(err)
		for rest := pause; rest > 0 && ctx.Err() == nil && !needsLogin(ctx, client, "certificate"); rest -= time.Minute {
			wait(ctx, min(rest, time.Minute))
		}
	}
	return false
}

// watch goes on until ctx is over, or returns true when the tunnel has to be opened anew because nobody from outside reaches it.
func watch(ctx context.Context, client *local.Client, domain string, view *outside) (anew bool) {
	step(view.step())
	login := time.NewTicker(time.Minute)
	defer login.Stop()
	due := time.Now().Add(lookSoon)
	next := time.NewTimer(lookSoon)
	defer next.Stop()
	for {
		select {
		case <-ctx.Done():
			return false
		case <-login.C:
			needsLogin(ctx, client, view.step())
		case <-moved:
			due = sooner(due, time.Now())
			next.Reset(time.Until(due))
		case <-next.C:
			again := lookSoon
			if !needsLogin(ctx, client, view.step()) {
				if reached, known := visit(ctx, client, domain); known {
					change(func(s *State) { afterLook(s, reached) })
					if again, anew = view.saw(reached, time.Now()); anew {
						return true
					}
				} else {
					change(func(s *State) { s.Seen = false })
					again = time.Minute
				}
			}
			due = time.Now().Add(again)
			next.Reset(again)
		}
	}
}

func visit(ctx context.Context, client *local.Client, domain string) (reached, known bool) {
	limit, cancel := context.WithTimeout(ctx, time.Minute)
	defer cancel()
	pair, _, err := client.CertPair(limit, domain)
	if err != nil {
		return false, false
	}
	return look(ctx, relays(ctx, domain), domain, certificateOf(pair))
}

func afterLook(s *State, reached bool) {
	s.Seen = reached
	switch {
	case !reached && s.Step == "open":
		s.Step = "unreached"
	case reached && s.Step == "unreached":
		s.Step = "open"
	}
}

// needsLogin shows when the login has run out, which Tailscale lets happen after some months. When it is valid again, step
// is what the state goes back to.
func needsLogin(ctx context.Context, client *local.Client, step string) bool {
	st, err := client.StatusWithoutPeers(ctx)
	if err != nil {
		return false
	}
	change(func(s *State) { afterLogin(s, st.BackendState, st.AuthURL, step) })
	return st.BackendState == "NeedsLogin"
}

func afterLogin(s *State, backend, page, step string) {
	switch {
	case backend == "Running" && s.Step == "login":
		s.Step, s.Login = step, ""
	case backend == "NeedsLogin" && page != "":
		s.Step, s.Login, s.Error = "login", page, ""
	}
}

func wait(ctx context.Context, d time.Duration) {
	select {
	case <-ctx.Done():
	case <-time.After(d):
	}
}
