// Starts the tunnel without the app, to see whether it gets as far as the login: try DIR SECONDS [log]. Logs in nowhere.
package main

import (
	"encoding/json"
	"fmt"
	"os"
	"strconv"
	"strings"
	"time"

	"phonetunnel/tunnel"
)

func main() {
	seconds, _ := strconv.Atoi(os.Args[2])
	if len(os.Args) > 3 {
		tunnel.Logf = func(format string, a ...any) { fmt.Printf("  "+format+"\n", a...) }
	}
	tunnel.Start(os.Args[1], "try")
	last := ""
	for i := range seconds * 4 {
		var s tunnel.State
		json.Unmarshal([]byte(tunnel.Status()), &s)
		line := fmt.Sprintf("%s, login page: %t, error: %q", s.Step, strings.HasPrefix(s.Login, "https://login.tailscale.com/"), s.Error)
		if line != last {
			fmt.Printf("%.1fs %s\n", float64(i)/4, line)
			last = line
		}
		time.Sleep(250 * time.Millisecond)
	}
	tunnel.NetworkChanged()
	fmt.Println("second start while running:", tunnel.Start(os.Args[1], "try"))
	begin := time.Now()
	fmt.Printf("stopped: %t after %.1fs, %s\n", tunnel.Stop(), time.Since(begin).Seconds(), tunnel.Status())
	fmt.Println("start after stopping:", tunnel.Start(os.Args[1], "try"), tunnel.Stop())
}
