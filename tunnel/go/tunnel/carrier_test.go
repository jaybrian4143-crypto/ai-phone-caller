package tunnel

import (
	"encoding/json"
	"net/http/httptest"
	"slices"
	"strings"
	"testing"
	"time"
)

func ask(c *carrier, verb, target, body string, headers ...string) *httptest.ResponseRecorder {
	r := httptest.NewRequest(verb, "http://host"+target, strings.NewReader(body))
	for i := 0; i < len(headers); i += 2 {
		r.Header.Set(headers[i], headers[i+1])
	}
	w := httptest.NewRecorder()
	c.ServeHTTP(w, r)
	return w
}

func TestCarriesRequestsAndAnswers(t *testing.T) {
	c := newCarrier()
	go func() {
		var got Request
		json.Unmarshal(c.next(time.Second), &got)
		seen := got.Method + " " + got.Target + " " + string(got.Body)
		slices.SortFunc(got.Headers, func(a, b [2]string) int { return strings.Compare(a[0], b[0]) })
		for _, h := range got.Headers {
			seen += " " + h[0] + "=" + h[1]
		}
		b, _ := json.Marshal(Answer{Status: 201, Headers: [][2]string{{"Location", "x"}}, Body: []byte(seen)})
		c.reply(got.Ticket+1, []byte(`{"status":500}`)) // somebody else's
		c.reply(got.Ticket, b)
		c.reply(got.Ticket, b) // twice does no harm
	}()
	w := ask(c, "POST", "/token?a=%2F", "b=1", "authorization", "Bearer t", "mcp-method", "m", "user-agent", "u", "cookie", "c")
	want := "POST /token?a=%2F b=1 Authorization=Bearer t Mcp-Method=m"
	if w.Code != 201 || w.Header().Get("Location") != "x" || w.Body.String() != want {
		t.Errorf("%d %s", w.Code, w.Body)
	}
	if len(c.open) != 0 || len(c.slots) != 0 {
		t.Error("something is left over")
	}
}

func TestKeepsStrangersAway(t *testing.T) {
	c := newCarrier() // nobody calls next, so whatever got through would wait
	for _, path := range []string{"/", "/wp-login.php", "/.well-known/security.txt", "/mcp/", "/tokens", "/authorize?x=" + strings.Repeat("y", longestTarget)} {
		if w := ask(c, "GET", path, ""); w.Code != 404 {
			t.Errorf("%.20s: %d", path, w.Code)
		}
	}
	if w := ask(c, "POST", "/mcp", strings.Repeat("x", longestBody+1)); w.Code != 413 {
		t.Errorf("too long: %d", w.Code)
	}
	for range atOnce {
		c.slots <- struct{}{}
	}
	if w := ask(c, "POST", "/mcp", ""); w.Code != 503 {
		t.Errorf("too many: %d", w.Code)
	}
}

func TestNonsenseFromTheAppIsAnError(t *testing.T) {
	for _, reply := range []string{"", "{}", `{"status":42,"body":"eA=="}`, "x"} {
		c := newCarrier()
		go func() {
			var got Request
			json.Unmarshal(c.next(time.Second), &got)
			c.reply(got.Ticket, []byte(reply))
		}()
		if w := ask(c, "GET", "/authorize", ""); w.Code != 500 || w.Body.Len() != 0 {
			t.Errorf("%q: %d", reply, w.Code)
		}
	}
}
