package tunnel

import (
	"encoding/json"
	"io"
	"net/http"
	"strings"
	"sync"
	"time"
)

const (
	longestBody   = 64 << 10
	longestTarget = 8 << 10
	patience      = 25 * time.Second
	atOnce        = 16
)

// Request is what goes to the app; body is base64 in JSON.
type Request struct {
	Ticket  int64       `json:"ticket"`
	Method  string      `json:"method"`
	Target  string      `json:"target"`
	Headers [][2]string `json:"headers"`
	Body    []byte      `json:"body"`
}

// Answer comes back from it.
type Answer struct {
	Status  int         `json:"status"`
	Headers [][2]string `json:"headers"`
	Body    []byte      `json:"body"`
}

// carrier hands requests from the internet to whoever calls next, and their answers back. It understands nothing of
// them, but keeps away what cannot be meant for the app: strangers look for a hundred other things every few minutes.
type carrier struct {
	waiting chan Request
	slots   chan struct{}
	mu      sync.Mutex
	ticket  int64
	open    map[int64]chan Answer
}

func newCarrier() *carrier {
	return &carrier{waiting: make(chan Request), slots: make(chan struct{}, atOnce), open: map[int64]chan Answer{}}
}

func isKnown(path string) bool {
	switch path {
	case "/mcp", "/token", "/register", "/authorize":
		return true
	}
	return strings.HasPrefix(path, "/sign-in/") || strings.HasPrefix(path, "/.well-known/oauth-")
}

func (c *carrier) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	target := r.URL.RequestURI()
	if !isKnown(r.URL.Path) || len(target) > longestTarget {
		w.WriteHeader(http.StatusNotFound)
		return
	}
	select {
	case c.slots <- struct{}{}:
		defer func() { <-c.slots }()
	default:
		w.WriteHeader(http.StatusServiceUnavailable)
		return
	}
	body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, longestBody))
	if err != nil {
		w.WriteHeader(http.StatusRequestEntityTooLarge)
		return
	}
	request := Request{Method: r.Method, Target: target, Headers: [][2]string{}, Body: body}
	for key, values := range r.Header {
		if key == "Authorization" || key == "Content-Type" || key == "Origin" || strings.HasPrefix(key, "Mcp-") {
			for _, value := range values {
				request.Headers = append(request.Headers, [2]string{key, value})
			}
		}
	}
	answers := make(chan Answer, 1)
	c.mu.Lock()
	c.ticket++
	request.Ticket = c.ticket
	c.open[request.Ticket] = answers
	c.mu.Unlock()
	defer func() {
		c.mu.Lock()
		delete(c.open, request.Ticket)
		c.mu.Unlock()
	}()
	limit := time.NewTimer(patience)
	defer limit.Stop()
	select {
	case c.waiting <- request:
	case <-limit.C:
		w.WriteHeader(http.StatusServiceUnavailable)
		return
	case <-r.Context().Done():
		return
	}
	select {
	case answer := <-answers:
		if answer.Status < 200 || answer.Status > 599 {
			answer = Answer{Status: http.StatusInternalServerError}
		}
		for _, header := range answer.Headers {
			w.Header().Add(header[0], header[1])
		}
		w.WriteHeader(answer.Status)
		w.Write(answer.Body)
	case <-limit.C:
		w.WriteHeader(http.StatusGatewayTimeout)
	case <-r.Context().Done():
	}
}

// next waits for a request, or returns nil after a while.
func (c *carrier) next(wait time.Duration) []byte {
	limit := time.NewTimer(wait)
	defer limit.Stop()
	select {
	case request := <-c.waiting:
		b, _ := json.Marshal(request)
		return b
	case <-limit.C:
		return nil
	}
}

// reply is for the request with this ticket. One that nobody waits for any more is dropped. Nonsense becomes an error.
func (c *carrier) reply(ticket int64, b []byte) {
	var answer Answer
	if json.Unmarshal(b, &answer) != nil {
		answer = Answer{}
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	if answers := c.open[ticket]; answers != nil {
		select {
		case answers <- answer:
		default:
		}
	}
}
