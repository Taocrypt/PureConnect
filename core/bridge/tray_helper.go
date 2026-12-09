package main

// The tray helper (`zjuconnect-core --tray`): shows the lightweight-mode
// tray icon for a detached core. See tray.go for the protocol.

import (
	"bufio"
	"encoding/json"
	"fmt"
	"os"
	"strings"
	"sync"
	"time"
)

// isTrayHelper reports whether the process was started as the tray helper.
func isTrayHelper(args []string) bool {
	return len(args) == 1 && args[0] == "--tray"
}

// trayHost is what tray_ui_*.go implement.
type trayHost interface {
	// run shows the icon and blocks until quit is called; ready runs once
	// the icon exists. Must be called on the main goroutine.
	run(cfg *trayHelperConfig, actions trayActions, ready func())
	setTooltip(s string)
	quit()
}

type trayActions struct {
	show, disconnect, quit func()
}

// runTrayHelper is main() for --tray. Exit codes: 0 done, 2 bad input,
// 3 no tray support in this build.
func runTrayHelper() int {
	host := newTrayHost()
	if host == nil {
		fmt.Fprintln(os.Stderr, "tray: not supported by this build")
		return 3
	}
	r := bufio.NewReaderSize(os.Stdin, 64*1024)
	line, err := r.ReadBytes('\n')
	var first trayMessage
	if err != nil || json.Unmarshal(line, &first) != nil || first.Config == nil || first.Config.validate() != nil {
		fmt.Fprintln(os.Stderr, "tray: bad config")
		return 2
	}
	cfg := first.Config
	var outMu sync.Mutex
	say := func(s string) {
		outMu.Lock()
		defer outMu.Unlock()
		_, _ = os.Stdout.WriteString(s + "\n")
	}
	var lastShow time.Time
	var showMu sync.Mutex
	actions := trayActions{
		show: func() {
			// One launch per click burst (a double click is two taps).
			showMu.Lock()
			if time.Since(lastShow) < 3*time.Second {
				showMu.Unlock()
				return
			}
			lastShow = time.Now()
			showMu.Unlock()
			if err := launchApp(cfg.Exe, cfg.Env); err != nil {
				fmt.Fprintln(os.Stderr, "tray: launch:", err)
			}
			say("show")
		},
		disconnect: func() { say("disconnect") },
		quit:       func() { say("quit") },
	}
	ready := func() {
		// Tooltip updates until the core closes stdin.
		go func() {
			sc := bufio.NewScanner(r)
			sc.Buffer(make([]byte, 64*1024), 64*1024)
			for sc.Scan() {
				var m trayMessage
				if json.Unmarshal(sc.Bytes(), &m) == nil && strings.TrimSpace(m.Tooltip) != "" {
					host.setTooltip(m.Tooltip)
				}
			}
			host.quit()
		}()
	}
	host.run(cfg, actions, ready)
	return 0
}
