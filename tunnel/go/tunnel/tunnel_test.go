package tunnel

import (
	"context"
	"net"
	"net/http"
	"testing"
	"time"
)

func TestServesUntilToldOrBroken(t *testing.T) {
	for _, why := range []string{"told", "broken", "anew"} {
		breaks := why == "broken"
		listener, err := net.Listen("tcp", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		ctx, stop := context.WithCancel(context.Background())
		result := make(chan error, 1)
		go func() {
			result <- serve(ctx, listener, func(open context.Context, over func()) {
				answer, err := http.Get("http://" + listener.Addr().String() + "/x")
				if err != nil || answer.StatusCode != 404 {
					t.Error("does not answer", err)
				}
				switch why {
				case "told":
					stop()
				case "broken":
					listener.Close()
				case "anew":
					over()
				}
				<-open.Done()
			})
		}()
		select {
		case err := <-result:
			if (err != nil) != breaks {
				t.Errorf("%s: %v", why, err)
			}
		case <-time.After(5 * time.Second):
			t.Fatalf("%s: goes on for ever", why)
		}
		stop()
	}
}

func TestLoginRunsOutAndComesBack(t *testing.T) {
	for _, before := range []string{"open", "certificate"} {
		s := State{Step: before, Origin: "https://x", Error: "e"}
		afterLogin(&s, "Running", "", before)
		if s.Step != before || s.Error != "e" {
			t.Errorf("nothing has happened: %+v", s)
		}
		afterLogin(&s, "NeedsLogin", "", before)
		if s.Step != before {
			t.Errorf("there is no page yet: %+v", s)
		}
		afterLogin(&s, "NeedsLogin", "https://login", before)
		if s.Step != "login" || s.Login != "https://login" || s.Error != "" {
			t.Errorf("login: %+v", s)
		}
		afterLogin(&s, "Running", "", before)
		if s.Step != before || s.Login != "" || s.Origin != "https://x" {
			t.Errorf("back: %+v", s)
		}
	}
}
