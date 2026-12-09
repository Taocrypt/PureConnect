package main

// Lightweight mode tray: while the core runs detached with no UI attached,
// a tray (menu bar) icon stays, so the user still sees the VPN is on and can
// open the window or disconnect.
//
// The icon is drawn by a helper: this same binary started with --tray (see
// tray_helper.go). A separate process because a tray needs a GUI event loop
// on the main thread (Cocoa), because removing it is then just ending that
// process, and because a root / elevated core can run the helper as the
// desktop user (Linux / macOS) so it reaches the user's session bus and
// menu bar and starts the app unprivileged.
//
//	core -> helper stdin : {"config":{...}} once, then {"tooltip":"..."} lines;
//	                       EOF = remove the icon and exit
//	helper -> core stdout: "show" (the helper started the app), "disconnect",
//	                       "quit" (both: stop the core cleanly)
//
// The tray appears once the UI that detached is gone and no re-attached UI
// is connected, and goes away as soon as a UI attaches.

import (
	"bufio"
	"encoding/json"
	"errors"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

// TrayPlan is the UI's part of the restore plan for the tray: what to show
// (localized by the UI) and what to start for 显示主窗口.
type TrayPlan struct {
	// The app executable (pureconnect / pureconnect.exe / the macOS bundle's
	// PureConnect binary).
	Exe string `json:"exe"`
	// Icon file: .ico on Windows, .png elsewhere (the chosen app icon).
	Icon       string            `json:"icon"`
	Title      string            `json:"title,omitempty"`
	Profile    string            `json:"profile,omitempty"`
	Show       string            `json:"show"`
	Disconnect string            `json:"disconnect"`
	Quit       string            `json:"quit"`
	// Labels for the core states shown in the tooltip (connected, ...).
	Status map[string]string `json:"status,omitempty"`
	// Linux / macOS: the desktop session's environment (DISPLAY, the
	// session bus, ...) for a helper started from a root core.
	Env map[string]string `json:"env,omitempty"`
}

var (
	allowedTrayExe = map[string]bool{"pureconnect": true, "pureconnect.exe": true, "PureConnect": true}
	allowedTrayEnv = map[string]bool{
		"DISPLAY": true, "WAYLAND_DISPLAY": true, "XDG_RUNTIME_DIR": true,
		"DBUS_SESSION_BUS_ADDRESS": true, "XDG_CURRENT_DESKTOP": true, "XDG_SESSION_TYPE": true,
		"XDG_DATA_DIRS": true, "HOME": true, "LANG": true, "LC_ALL": true, "XAUTHORITY": true, "USER": true,
	}
)

func (t *TrayPlan) validate() error {
	if !filepath.IsAbs(t.Exe) || !allowedTrayExe[filepath.Base(t.Exe)] {
		return errors.New("tray: bad exe")
	}
	ext := strings.ToLower(filepath.Ext(t.Icon))
	if !filepath.IsAbs(t.Icon) || (ext != ".ico" && ext != ".png") {
		return errors.New("tray: bad icon")
	}
	for k := range t.Env {
		if !allowedTrayEnv[k] {
			return errors.New("tray: env " + k + " not allowed")
		}
	}
	return nil
}

// tooltip is "PureConnect · <status> · <profile>".
func (t *TrayPlan) tooltip(state string) string {
	title := t.Title
	if title == "" {
		title = "PureConnect"
	}
	parts := []string{title}
	label := t.Status[state]
	if label == "" {
		label = t.Status["connected"]
	}
	if label == "" {
		label = state
	}
	if label != "" {
		parts = append(parts, label)
	}
	if t.Profile != "" {
		parts = append(parts, t.Profile)
	}
	return strings.Join(parts, " · ")
}

// trayHelperConfig is the first line the helper reads.
type trayHelperConfig struct {
	TrayPlan
	Tooltip string `json:"tooltip"`
}

type trayMessage struct {
	Config  *trayHelperConfig `json:"config,omitempty"`
	Tooltip string            `json:"tooltip,omitempty"`
}

// trayProc is a running helper.
type trayProc struct {
	cmd   *exec.Cmd
	in    io.WriteCloser
	mu    sync.Mutex
	done  chan struct{}
	ended bool
}

func (p *trayProc) send(m trayMessage) {
	b, _ := json.Marshal(m)
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.ended {
		return
	}
	if _, err := p.in.Write(append(b, '\n')); err != nil {
		p.ended = true
	}
}

// stop asks the helper to remove its icon and waits for it a little.
func (p *trayProc) stop() {
	p.mu.Lock()
	p.ended = true
	_ = p.in.Close()
	p.mu.Unlock()
	select {
	case <-p.done:
	case <-time.After(2 * time.Second):
		_ = p.cmd.Process.Kill()
		<-p.done
	}
}

// startTrayHelper runs `<self> --tray` with [plan]; onCommand gets the
// helper's "show" / "disconnect" / "quit".
func startTrayHelper(plan *TrayPlan, tooltip, ownerFile string, onCommand func(string)) (*trayProc, error) {
	self, err := os.Executable()
	if err != nil {
		return nil, err
	}
	cmd := exec.Command(self, "--tray")
	cmd.Env = os.Environ()
	configureTrayHelper(cmd, plan, ownerFile)
	in, err := cmd.StdinPipe()
	if err != nil {
		return nil, err
	}
	out, err := cmd.StdoutPipe()
	if err != nil {
		return nil, err
	}
	if err := cmd.Start(); err != nil {
		return nil, err
	}
	p := &trayProc{cmd: cmd, in: in, done: make(chan struct{})}
	go func() {
		sc := bufio.NewScanner(out)
		for sc.Scan() {
			if onCommand != nil {
				onCommand(strings.TrimSpace(sc.Text()))
			}
		}
		_ = cmd.Wait()
		close(p.done)
	}()
	p.send(trayMessage{Config: &trayHelperConfig{TrayPlan: *plan, Tooltip: tooltip}})
	return p, nil
}

// mergeEnv returns base with the entries of extra set (extra wins).
func mergeEnv(base []string, extra map[string]string) []string {
	if len(extra) == 0 {
		return base
	}
	out := make([]string, 0, len(base)+len(extra))
	for _, kv := range base {
		k, _, _ := strings.Cut(kv, "=")
		if _, ok := extra[k]; !ok {
			out = append(out, kv)
		}
	}
	for k, v := range extra {
		out = append(out, k+"="+v)
	}
	return out
}
